package com.radioterapia.ai.sync.destino

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.Directory
import com.hierynomus.smbj.share.DiskShare
import com.radioterapia.ai.sync.AcervoSpeech
import com.radioterapia.ai.sync.DestinoSync
import com.radioterapia.ai.sync.LogConexao
import com.radioterapia.ai.sync.PastaPacienteSmb
import com.radioterapia.ai.sync.PastaPacienteSmb.Resultado as PastaEncontrada
import com.radioterapia.ai.sync.PerfilSync
import com.radioterapia.ai.sync.PublicarConsultaVoz
import com.radioterapia.ai.treatment.ProtocoloSpeech
import com.radioterapia.ai.util.StorageLocal
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Destino SMB — o caso do servidor de arquivos do hospital.
 *
 * INJEÇÃO DIRETA é a decisão que manda neste arquivo. A implementação óbvia
 * seria: listar a pasta, ver se existe, criar se não existir, então gravar. Em
 * hospital isso falha por um motivo que não aparece na mensagem de erro — é
 * comum a conta do tablet ter permissão de ESCRITA na pasta final e NENHUMA
 * LEITURA nas pastas acima dela. A verificação falha com acesso negado numa
 * pasta que nem é o destino, e o técnico lê "acesso negado a \\servidor\rt" sem
 * saber que a pasta que ele quer usar está logo abaixo e é gravável.
 *
 * Então grava-se direto no caminho final, sem perguntar nada. Só quando o
 * servidor responde `STATUS_OBJECT_PATH_NOT_FOUND` — que é ele dizendo que o
 * caminho realmente não existe, e não que não podemos olhar — é que as pastas
 * intermediárias são criadas, uma a uma, ignorando "já existe".
 *
 * O DOMÍNIO TEM CAMPO PRÓPRIO. Quem digita `DOMINIO\usuario` no campo de
 * usuário está montando o pacote NTLM à mão, e erra a barra metade das vezes.
 * Aqui o domínio entra separado e o [AuthenticationContext] monta o pacote.
 */
class DestinoSmb(
    private val perfil: PerfilSync,
    private val senha: String,
    private val mensagemConflito: String = "",
    private val continuar: () -> Boolean = { true },
) : DestinoSync {

    private var cliente: SMBClient? = null
    private var conexao: Connection? = null
    private var sessao: Session? = null
    private var share: DiskShare? = null
    private var cacheRaiz: RaizListada? = null
    private var etapa = "início"
    private var bytesConfirmados = 0L
    private var tamanhoEsperado = 0L
    private var tentativaAtual = 1

    private data class RaizListada(val vistoEmNs: Long, val candidatas: List<PastaPacienteSmb.Candidata>)

    private fun configurar(): SmbConfig {
        val b = SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            // copyTo(64 KiB) não limita o buffer interno de 1 MiB do SMBJ.
            // Cada READ/WRITE fica em um único crédito SMB, inclusive em Wi-Fi.
            .withReadBufferSize(BLOCO_TRANSFERENCIA)
            .withWriteBufferSize(BLOCO_TRANSFERENCIA)
            // DFS DESLIGADO de propósito: resolver referral exige consultar o
            // controlador de domínio, e a conta do tablet costuma não poder.
            // Quem usa DFS configura o caminho já resolvido.
            .withDfsEnabled(false)
            .withSigningRequired(true)
        // CIFRAGEM SÓ NO SMB3, e não por padrão: o que sobe é foto de paciente,
        // então cifrar é o certo onde existe — mas exigir cifragem de um
        // servidor SMB2 derruba a conexão com um erro que não explica a causa.
        if (perfil.protocolo.uppercase() == "SMB3") b.withEncryptData(true)
        return b.build()
    }

    private fun autenticacao(): AuthenticationContext =
        if (perfil.usuario.isBlank()) AuthenticationContext.anonymous()
        else AuthenticationContext(
            perfil.usuario.trim(),
            senha.toCharArray(),
            perfil.dominio.trim().ifBlank { null }
        )

    private fun abrir(log: LogConexao?): DiskShare {
        conferirContinuidade()
        // Share.isConnected só informa se close() foi chamado; o socket pode
        // ter caído enquanto essa flag continua true (SMBJ 0.13).
        share?.let { if (it.isConnected && conexao?.isConnected == true) return it }
        fechar()
        etapa = "conexão"
        val porta = perfil.portaEfetiva()
        log?.passo("SMB: protocolo declarado ${perfil.protocolo}, " +
                "cifragem ${if (perfil.protocolo.uppercase() == "SMB3") "ligada" else "desligada"}")
        log?.passo("SMB: conectando em ${perfil.host}:$porta")
        val c = SMBClient(configurar())
        cliente = c
        val conn = c.connect(perfil.host.trim(), porta)
        conexao = conn
        log?.ok("SMB: socket aberto, dialeto negociado " +
                (conn.connectionContext.negotiatedProtocol?.dialect?.name ?: "(não informado)"))
        log?.passo("SMB: autenticando usuário '${perfil.usuario}'" +
                (if (perfil.dominio.isNotBlank()) " no domínio '${perfil.dominio}'" else " sem domínio"))
        senha.let { log?.senha(it) }
        conferirContinuidade()
        etapa = "autenticação"
        val s = conn.authenticate(autenticacao())
        sessao = s
        log?.ok("SMB: autenticado")
        log?.passo("SMB: abrindo share '${perfil.share}'")
        conferirContinuidade()
        etapa = "share"
        val d = s.connectShare(perfil.share.trim()) as DiskShare
        share = d
        log?.ok("SMB: share aberto")
        log?.passo("SMB: blocos de $BLOCO_TRANSFERENCIA bytes, assinatura obrigatória")
        return d
    }

    /** Caminho remoto no formato do SMB: separador `\`, sem barra inicial. */
    private fun caminho(vararg partes: String): String =
        partes.filter { it.isNotBlank() }
            .joinToString("\\") { it.trim('/', '\\').replace('/', '\\') }

    override fun testar(log: LogConexao): Boolean = resultadoEnvio(log, perfil.integracaoSpeech) {
        val d = if (perfil.integracaoSpeech) abrirProtegido(log) else abrir(log)
        val pastaAlvo = if (perfil.integracaoSpeech) raizProtegida() else caminho(perfil.caminhoRemoto)
        // Um arquivo vazio testa CREATE, mas não testa WRITE nem READ. A prova
        // usa o mesmo envio em blocos das fotos e confere os bytes relidos.
        val dados = ByteArray(BLOCO_TRANSFERENCIA * 3 + 17) { (it * 31 + 7).toByte() }
        val nomeProva = ".photoid_teste_${UUID.randomUUID()}.tmp"
        val alvo = caminho(pastaAlvo, nomeProva)
        var criada = false
        fun abrirProva() = d.openFile(alvo, EnumSet.of(AccessMask.GENERIC_WRITE), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_CREATE,
            if (perfil.integracaoSpeech) opcoesSeguras() else null)
        log.passo("SMB: transferindo ${dados.size} bytes sintéticos em múltiplos blocos")
        try {
            etapa = "criação da prova"
            val prova = try { abrirProva() } catch (e: SMBApiException) {
                if (e.status != NtStatus.STATUS_OBJECT_PATH_NOT_FOUND) throw e
                criarPastas(d, pastaAlvo, log)
                abrirProva()
            }
            criada = true // FILE_CREATE confirmou que este temporário é nosso.
            prova.use { f ->
                dados.inputStream().use { entrada ->
                    copiarBlocos(entrada, dados.size.toLong(),
                        { bloco, offset, quantidade -> f.write(bloco, offset, 0, quantidade) },
                        { f.flush() })
                }
            }
            log.ok("SMB: ${dados.size} bytes gravados e confirmados")
            etapa = "releitura da prova"
            conferirContinuidade()
            d.openFile(alvo, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                if (perfil.integracaoSpeech) opcoesSeguras() else null).use { f ->
                if (perfil.integracaoSpeech) exigirRegular(f.fileInformation.basicInformation.fileAttributes)
                f.inputStream.use { entrada -> conferirProva(entrada, dados) }
            }
            log.ok("SMB: releitura conferida, ${dados.size} bytes idênticos")
            if (perfil.integracaoSpeech) {
                d.list(pastaAlvo)
                log.ok("SMB: listagem da raiz SPEECH confirmada")
            }
            DestinoSync.Resultado.OK
        } finally {
            // Só remove o temporário que esta chamada conseguiu criar. Nenhum
            // arquivo de backup/paciente participa da limpeza ou é apagado.
            if (criada) try {
                d.rm(alvo)
                log.ok("SMB: arquivo de prova removido")
            } catch (e: Exception) {
                log.passo("SMB: temporário sintético mantido (${e.javaClass.simpleName})")
            }
        }
    }.sucesso

    override fun enviar(local: File, caminhoRelativo: String, nomeRemoto: String,
                        log: LogConexao?): DestinoSync.Resultado = resultadoEnvio(log) {
        val d = abrir(log)
        val pasta = caminho(perfil.caminhoRemoto, caminhoRelativo)
        val alvo = caminho(pasta, nomeRemoto)
        try {
            escrever(d, alvo, local)
        } catch (e: SMBApiException) {
            if (e.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND) {
                criarPastas(d, pasta, log)
                escrever(d, alvo, local)
            } else throw e
        }
        DestinoSync.Resultado.OK
    }

    internal data class Entrada(
        val nome: String,
        val diretorio: Boolean,
        val tamanho: Long,
        val criadoEm: Long = 0L,
        val modificadoEm: Long = 0L,
    )

    internal fun localizarPastasSpeech(nome: String, prontuario: String): PastaPacienteSmb.Resultado =
        PastaPacienteSmb.resolver(nome, prontuario, candidatas(abrirProtegido()), incluirVariantes = true)

    internal fun listarCandidatasSpeech(): List<PastaPacienteSmb.Candidata> = candidatas(abrirProtegido())

    internal fun listarPastaSpeech(vararg segmentos: String): List<Entrada> {
        val pai = segmentos.asList()
        require(AcervoSpeech.pastaValida(pai))
        return listarPastaProtegida(*segmentos).filter { entrada ->
            val relativo = pai + entrada.nome
            if (entrada.diretorio) AcervoSpeech.pastaValida(relativo) else AcervoSpeech.limiteArquivo(relativo) > 0
        }
    }

    private fun listarPastaProtegida(vararg segmentos: String): List<Entrada> {
        if (segmentos.isNotEmpty()) validarSegmentos(segmentos.asList())
        val d = abrirProtegido()
        if (segmentos.isEmpty()) return entradas(d.list(raizProtegida()))
        return try {
            val pai = verificarPastas(d, segmentos.dropLast(1))
            usarPasta(d, caminho(pai, segmentos.last()), listar = true) { pasta ->
                entradas(pasta.list())
            }
        } catch (e: SMBApiException) {
            if (ausente(e)) emptyList() else throw e
        }
    }

    private fun entradas(lista: List<FileIdBothDirectoryInformation>): List<Entrada> = lista.mapNotNull { entrada ->
        if (!PastaPacienteSmb.segmentoSeguro(entrada.fileName) || reparse(entrada.fileAttributes)) {
            return@mapNotNull null
        }
        Entrada(entrada.fileName, diretorio(entrada.fileAttributes), entrada.endOfFile,
            entrada.creationTime.toEpochMillis(), entrada.lastWriteTime.toEpochMillis())
    }

    /** O chamador resolve a pasta por identidade antes de consultar os documentos dela. */
    internal fun listarDocumentosPaciente(pasta: String): List<Entrada> {
        require(PastaPacienteSmb.identificar(pasta) != null)
        return listarPastaProtegida(pasta).filter(::documentoPaciente)
    }

    internal fun copiarDocumentoPaciente(pasta: String, entrada: Entrada, saida: OutputStream): Long {
        require(PastaPacienteSmb.identificar(pasta) != null && documentoPaciente(entrada))
        return copiarArquivoProtegido(listOf(pasta, entrada.nome), entrada, LIMITE_DOCUMENTO, saida)
    }

    private fun documentoPaciente(entrada: Entrada): Boolean = !entrada.diretorio &&
        entrada.tamanho in 1..LIMITE_DOCUMENTO && PastaPacienteSmb.segmentoSeguro(entrada.nome) &&
        listOf(".jpg", ".jpeg", ".pdf").any { entrada.nome.endsWith(it, ignoreCase = true) }

    internal fun lerArquivoSpeech(segmentos: List<String>, limite: Int): ByteArray {
        val maximo = AcervoSpeech.limiteArquivo(segmentos)
        require(maximo > 0)
        return lerBytesProtegidos(segmentos, minOf(limite, maximo.toInt()))
    }

    private fun lerBytesProtegidos(segmentos: List<String>, limite: Int): ByteArray {
        require(limite > 0)
        return ByteArrayOutputStream(minOf(limite, 8 * 1024)).use { saida ->
            copiarArquivoProtegido(segmentos, null, limite.toLong(), saida)
            saida.toByteArray()
        }
    }

    internal fun lerBasePacientes(limite: Int): ByteArray? = try {
        lerBytesProtegidos(listOf("DATABASE", "base_pacientes.csv"), limite)
    } catch (e: SMBApiException) {
        if (ausente(e)) null else throw e
    }

    internal fun copiarArquivoSpeech(segmentos: List<String>, esperado: Entrada, limite: Long,
                                     saida: OutputStream, continuar: () -> Boolean): Long {
        val maximo = AcervoSpeech.limiteArquivo(segmentos)
        require(maximo > 0)
        return copiarArquivoProtegido(segmentos, esperado, minOf(limite, maximo), saida, continuar)
    }

    /** Lê um único handle. O chamador só publica a saída depois que a leitura for confirmada. */
    private fun copiarArquivoProtegido(
        segmentos: List<String>,
        esperado: Entrada?,
        limite: Long,
        saida: OutputStream,
        continuar: () -> Boolean = { true },
    ): Long {
        validarSegmentos(segmentos)
        require(limite > 0)
        if (!continuar()) throw InterruptedIOException()
        val d = abrirProtegido()
        val pai = verificarPastas(d, segmentos.dropLast(1))
        return d.openFile(caminho(pai, segmentos.last()), EnumSet.of(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, opcoesSeguras()).use { arquivo ->
            val antes = arquivo.fileInformation
            exigirRegular(antes.basicInformation.fileAttributes)
            val tamanho = antes.standardInformation.endOfFile
            val modificado = antes.basicInformation.lastWriteTime
            if (tamanho !in 0..limite) throw IOException("Arquivo acima do limite")
            if (esperado != null && (esperado.diretorio || esperado.nome != segmentos.last() ||
                    esperado.tamanho != tamanho || esperado.modificadoEm > 0 &&
                    esperado.modificadoEm != modificado.toEpochMillis())) throw IOException("Arquivo mudou")

            val bloco = ByteArray(64 * 1024)
            var copiados = 0L
            arquivo.inputStream.use { entrada ->
                while (true) {
                    if (!continuar()) throw InterruptedIOException()
                    val lidos = entrada.read(bloco)
                    if (lidos < 0) break
                    if (lidos > tamanho - copiados) throw IOException("Arquivo mudou")
                    saida.write(bloco, 0, lidos)
                    copiados += lidos
                }
                val depois = arquivo.fileInformation
                if (copiados != tamanho || depois.standardInformation.endOfFile != tamanho ||
                    depois.basicInformation.lastWriteTime != modificado) throw IOException("Arquivo mudou")
            }
            if (!continuar()) throw InterruptedIOException()
            copiados
        }
    }

    /** Um envio autorizado, com nome de arquivo fixo e sem passar pelo MotorSync. */
    internal fun publicarTranscricao(nome: String, prontuario: String, dia: String, id: String,
                                     texto: ByteArray, hash: String, ultimoHash: String?,
                                     pastaInstitucional: String?, continuar: () -> Boolean): Boolean {
        val (pastaDia, sessaoVoz) = ProtocoloSpeech.pastasDaPublicacao(dia, id) ?: return false
        require(texto.isNotEmpty() && texto.size <= PublicarConsultaVoz.MAX_TEXTO &&
            PublicarConsultaVoz.hash(texto) == hash)
        fun conferir() {
            if (!continuar()) throw InterruptedIOException()
        }
        conferir()
        val d = abrirProtegido()
        fun resolver(): PastaPacienteSmb.Resultado = PastaPacienteSmb.resolver(nome, prontuario, candidatas(d))

        val pastaBase = when (val antes = resolver()) {
            PastaEncontrada.Conflito -> return false
            is PastaEncontrada.Encontrada -> antes.pasta
            PastaEncontrada.Ausente -> {
                if (pastaInstitucional == "") return false
                val proposta = pastaInstitucional ?: StorageLocal.nomePastaPaciente(nome, prontuario)
                val candidata = PastaPacienteSmb.resolver(nome, prontuario, listOf(PastaPacienteSmb.Candidata(proposta)))
                if (candidata !is PastaEncontrada.Encontrada) return false
                conferir()
                garantirFilha(d, caminho(raizProtegida(), candidata.pasta))
                (resolver() as? PastaEncontrada.Encontrada)?.pasta ?: return false
            }
        }
        if (!pastaInstitucional.isNullOrEmpty() && !pastaBase.equals(pastaInstitucional, ignoreCase = true)) return false
        var pasta = verificarPastas(d, listOf(pastaBase))
        for (parte in listOf(pastaDia, sessaoVoz)) {
            conferir()
            pasta = caminho(pasta, parte)
            garantirFilha(d, pasta)
        }

        val segmentos = listOf(pastaBase, pastaDia, sessaoVoz, "transcricao.txt")
        val anterior = hashTranscricao(segmentos, continuar)
        when (PublicarConsultaVoz.decidirEnvio(anterior, ultimoHash, hash)) {
            PublicarConsultaVoz.Decisao.JA_PUBLICADA -> return true
            PublicarConsultaVoz.Decisao.CONFLITO -> return false
            PublicarConsultaVoz.Decisao.ESCREVER -> Unit
        }

        val temporario = caminho(pasta, ".speech-${UUID.randomUUID()}.tmp")
        val alvo = caminho(pasta, segmentos.last())
        conferir()
        return d.openFile(temporario, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_CREATE, opcoesSeguras()).use { arquivo ->
            var renomeado = false
            try {
                arquivo.outputStream.use { saida ->
                    var posicao = 0
                    while (posicao < texto.size) {
                        conferir()
                        val tamanho = minOf(64 * 1024, texto.size - posicao)
                        saida.write(texto, posicao, tamanho)
                        posicao += tamanho
                    }
                }
                conferir()
                val confirmada = resolver() as? PastaEncontrada.Encontrada
                if (confirmada?.pasta != pastaBase) return@use false
                val atual = hashTranscricao(segmentos, continuar)
                if (atual == hash) return@use true
                if (atual != anterior) return@use false
                conferir()
                try {
                    arquivo.rename(alvo, atual != null)
                    renomeado = true
                    true
                } catch (e: SMBApiException) {
                    if (e.status != NtStatus.STATUS_OBJECT_NAME_COLLISION) throw e
                    hashTranscricao(segmentos, continuar) == hash
                }
            } finally {
                // Só descarta o temporário que esta própria tentativa criou.
                if (!renomeado) runCatching { arquivo.deleteOnClose() }
            }
        }
    }

    private fun hashTranscricao(segmentos: List<String>, continuar: () -> Boolean): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val saida = object : OutputStream() {
            override fun write(valor: Int) { digest.update(valor.toByte()) }
            override fun write(bytes: ByteArray, offset: Int, tamanho: Int) { digest.update(bytes, offset, tamanho) }
        }
        return try {
            copiarArquivoProtegido(segmentos, null, PublicarConsultaVoz.MAX_TEXTO.toLong(), saida, continuar)
            PublicarConsultaVoz.hex(digest.digest())
        } catch (e: SMBApiException) {
            if (ausente(e)) null else throw e
        }
    }

    internal fun enviarPaciente(local: File, caminhoRelativo: String, nomeRemoto: String,
                                log: LogConexao? = null, pastaInstitucional: String? = null): DestinoSync.Resultado {
        val segmentos = caminhoRelativo.split('/')
        if (!(segmentos + nomeRemoto).all(PastaPacienteSmb::segmentoSeguro) ||
            segmentos.drop(1).any { it.startsWith("SPEECH ", ignoreCase = true) } ||
            nomeRemoto.startsWith("SPEECH ", ignoreCase = true)) return conflito()

        val pastaLocal = segmentos.first()
        val id = PastaPacienteSmb.identificar(pastaLocal)
        if (id == null && (" - " in pastaLocal || pastaInstitucional != null)) return conflito()
        if (id != null && !pastaInstitucional.isNullOrEmpty()) {
            val binding = PastaPacienteSmb.resolver(id.nome, id.prontuario,
                listOf(PastaPacienteSmb.Candidata(pastaInstitucional)))
            if (binding !is PastaEncontrada.Encontrada) return conflito()
        }

        return resultadoEnvio(log, protegido = true) {
            val d = abrirProtegido(log)
            var pasta = if (id == null) {
                // Pastas antigas sem prontuário continuam na sua própria rota.
                caminho(raizProtegida(), pastaLocal).also { garantirFilha(d, it) }
            } else {
                val pastaPaciente = resolverDestino(d, pastaLocal, id, pastaInstitucional)
                    ?: return@resultadoEnvio conflito()
                verificarPastas(d, listOf(pastaPaciente))
            }
            for (segmento in segmentos.drop(1)) {
                pasta = caminho(pasta, segmento)
                garantirFilha(d, pasta)
            }
            escrever(d, caminho(pasta, nomeRemoto), local, protegido = true)
            DestinoSync.Resultado.OK
        }
    }

    private fun resolverDestino(d: DiskShare, pastaLocal: String, id: PastaPacienteSmb.Identidade,
                                pastaInstitucional: String?): String? {
        fun resolver(pastas: List<PastaPacienteSmb.Candidata>) =
            PastaPacienteSmb.resolver(id.nome, id.prontuario, pastas, id.novaSimulacao)

        when (val antes = resolver(candidatasEnvio(d))) {
            is PastaEncontrada.Encontrada -> return antes.pasta
            PastaEncontrada.Conflito -> return null
            PastaEncontrada.Ausente -> Unit
        }
        val existentes = candidatasEnvio(d, atualizar = true)
        when (val conferida = resolver(existentes)) {
            is PastaEncontrada.Encontrada -> return conferida.pasta
            PastaEncontrada.Conflito -> return null
            PastaEncontrada.Ausente -> Unit
        }

        if (pastaInstitucional == "") return null
        val base = PastaPacienteSmb.resolver(id.nome, id.prontuario, existentes) as? PastaEncontrada.Encontrada
        val baseNova = base?.pasta ?: pastaInstitucional
        val nova = when {
            id.novaSimulacao == null -> pastaInstitucional ?: pastaLocal
            baseNova != null -> "$baseNova NOVA SIMULACAO ${id.novaSimulacao}"
            else -> pastaLocal
        }
        garantirFilha(d, caminho(raizProtegida(), nova))
        // Outro tablet pode ter criado a sua pasta entre a primeira listagem
        // e o mkdir. Confere antes de enviar qualquer arquivo.
        return (resolver(candidatasEnvio(d, atualizar = true)) as? PastaEncontrada.Encontrada)?.pasta
    }

    private fun conflito() = DestinoSync.Resultado.falha(mensagemConflito.ifBlank { "SMB: conflito de identidade" })

    private fun abrirProtegido(log: LogConexao? = null): DiskShare {
        if (!perfil.integracaoSpeech || !perfil.protocolo.equals("SMB3", ignoreCase = true)) {
            throw IOException("SPEECH requer SMB3 cifrado")
        }
        val d = abrir(log)
        if (sessao?.shouldEncryptData() != true) throw IOException("SPEECH requer SMB3 cifrado")
        return d
    }

    private fun raizProtegida(): String {
        val raiz = caminho(perfil.caminhoRemoto)
        if (raiz.isNotEmpty()) validarSegmentos(raiz.split('\\'))
        return raiz
    }

    private fun candidatas(d: DiskShare): List<PastaPacienteSmb.Candidata> =
        d.list(raizProtegida()).map { entrada ->
            PastaPacienteSmb.Candidata(entrada.fileName,
                diretorio(entrada.fileAttributes) && !reparse(entrada.fileAttributes))
        }

    /** Aproveita a mesma listagem entre fotos consecutivas. Ausência sempre é reconferida. */
    private fun candidatasEnvio(d: DiskShare, atualizar: Boolean = false): List<PastaPacienteSmb.Candidata> {
        val agora = System.nanoTime()
        val cache = cacheRaiz
        if (!atualizar && cache != null && agora - cache.vistoEmNs < TimeUnit.SECONDS.toNanos(5)) {
            return cache.candidatas
        }
        cacheRaiz = null
        return candidatas(d).also { cacheRaiz = RaizListada(agora, it) }
    }

    private fun validarSegmentos(segmentos: List<String>) {
        require(segmentos.isNotEmpty() && segmentos.all(PastaPacienteSmb::segmentoSeguro)) {
            "Caminho SPEECH inválido"
        }
    }

    private fun verificarPastas(d: DiskShare, segmentos: List<String>): String {
        var pasta = raizProtegida()
        for (segmento in segmentos) {
            pasta = caminho(pasta, segmento)
            usarPasta(d, pasta) { }
        }
        return pasta
    }

    private fun garantirFilha(d: DiskShare, pasta: String) {
        try {
            usarPasta(d, pasta) { }
            return
        } catch (e: SMBApiException) {
            if (!ausente(e)) throw e
        }
        try {
            d.mkdir(pasta)
        } catch (e: SMBApiException) {
            if (e.status != NtStatus.STATUS_OBJECT_NAME_COLLISION) throw e
        }
        usarPasta(d, pasta) { }
    }

    private fun <T> usarPasta(d: DiskShare, pasta: String, listar: Boolean = false,
                              usar: (Directory) -> T): T {
        val acesso = EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES)
        if (listar) acesso.add(AccessMask.FILE_LIST_DIRECTORY)
        return d.openDirectory(pasta, acesso, null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, opcoesSeguras()).use { dir ->
            exigirRegular(dir.getFileInformation(FileBasicInformation::class.java).fileAttributes)
            usar(dir)
        }
    }

    private fun diretorio(atributos: Long): Boolean = atributos and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L

    private fun reparse(atributos: Long): Boolean = atributos and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L

    private fun exigirRegular(atributos: Long) {
        if (reparse(atributos)) throw IOException("O destino SPEECH é um link")
    }

    private fun opcoesSeguras(): EnumSet<SMB2CreateOptions> = EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)

    private fun ausente(e: SMBApiException): Boolean = when (e.status) {
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        NtStatus.STATUS_NO_SUCH_FILE -> true
        else -> false
    }

    private fun resultadoEnvio(log: LogConexao?, protegido: Boolean = false,
                               enviar: () -> DestinoSync.Resultado): DestinoSync.Resultado {
        for (tentativa in 1..2) {
            tentativaAtual = tentativa
            bytesConfirmados = 0L
            tamanhoEsperado = 0L
            etapa = "início"
            try {
                conferirContinuidade()
                return enviar()
            } catch (e: Exception) {
                val causas = causas(e)
                val cancelado = Thread.currentThread().isInterrupted || causas.any {
                    it is InterruptedException || it is CancellationException ||
                        it is InterruptedIOException && it !is SocketTimeoutException
                }
                if (causas.any { it is InterruptedException }) Thread.currentThread().interrupt()
                val api = causas.filterIsInstance<SMBApiException>().firstOrNull()
                val permanente = api?.status in setOf(NtStatus.STATUS_LOGON_FAILURE,
                    NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_ACCOUNT_DISABLED,
                    NtStatus.STATUS_BAD_NETWORK_NAME)
                val transporte = !permanente && causas.any {
                    it is TransportException || it is SocketException || it is SocketTimeoutException ||
                        it is EOFException || it is TimeoutException ||
                        it is SMBApiException && it.status.name in ESTADOS_CONEXAO_PERDIDA
                }
                if (transporte || cancelado) invalidarConexao()
                // A mesma guarda do motor é relida antes de qualquer nova
                // conexão. Desligamento, prazo e cancelamento só deixam fila.
                if (cancelado || !continuar()) return DestinoSync.Resultado(false)
                val erro = diagnostico(causas)
                log?.falha(erro)
                if (!protegido) log?.passo(dica(e))
                if (transporte && tentativa == 1) {
                    log?.passo("SMB: reconexão única; arquivo reiniciado desde o byte zero")
                    continue
                }
                return when {
                    permanente -> DestinoSync.Resultado.recusado(erro)
                    transporte -> DestinoSync.Resultado(false, erro, conexaoInterrompida = true)
                    else -> DestinoSync.Resultado.falha(erro)
                }
            }
        }
        error("Tentativas SMB esgotadas")
    }

    private fun conferirContinuidade() {
        if (Thread.currentThread().isInterrupted || !continuar()) throw InterruptedIOException()
    }

    private fun causas(erro: Throwable): List<Throwable> {
        val lista = mutableListOf<Throwable>()
        var atual: Throwable? = erro
        while (atual != null && lista.size < 16 && lista.none { it === atual }) {
            lista.add(atual)
            atual = atual.cause
        }
        return lista
    }

    /** Sem caminho, nome de arquivo, paciente, credencial ou mensagem arbitrária. */
    private fun diagnostico(causas: List<Throwable>): String {
        val tipos = causas.joinToString(" > ") {
            if (it is SMBApiException) "${it.javaClass.simpleName}(${it.status})" else it.javaClass.simpleName
        }
        return "SMB: etapa=$etapa; bytes=$bytesConfirmados/$tamanhoEsperado; " +
            "tentativa=$tentativaAtual/2; causa=$tipos"
    }

    private fun invalidarConexao() {
        val conn = conexao
        val cli = cliente
        share = null; sessao = null; conexao = null; cliente = null; cacheRaiz = null
        // Socket inválido não recebe TREE_DISCONNECT/LOGOFF: force fecha o
        // transporte e impede que cada limpeza espere outro timeout de rede.
        try { conn?.close(true) } catch (_: Exception) { }
        try { cli?.close() } catch (_: Exception) { }
    }

    private fun escrever(d: DiskShare, alvo: String, local: File, protegido: Boolean = false) {
        conferirContinuidade()
        etapa = "abertura do arquivo"
        tamanhoEsperado = local.length()
        val acesso = EnumSet.of(AccessMask.GENERIC_WRITE)
        if (protegido) acesso.add(AccessMask.FILE_READ_ATTRIBUTES)
        d.openFile(
            alvo,
            acesso,
            null,
            SMB2ShareAccess.ALL,
            if (protegido) SMB2CreateDisposition.FILE_OPEN_IF else SMB2CreateDisposition.FILE_OVERWRITE_IF,
            if (protegido) opcoesSeguras() else null,
        ).use { f ->
            if (protegido) {
                exigirRegular(f.fileInformation.basicInformation.fileAttributes)
                f.setLength(0)
            }
            local.inputStream().use { entrada ->
                copiarBlocos(entrada, tamanhoEsperado,
                    { bloco, offset, quantidade -> f.write(bloco, offset, 0, quantidade) },
                    { f.flush() })
            }
            etapa = "fechamento do arquivo"
        }
    }

    /** Cada ACK é conferido antes de avançar o offset; flush também precisa responder. */
    internal fun copiarBlocos(entrada: InputStream, esperado: Long,
                              gravar: (ByteArray, Long, Int) -> Long, confirmar: () -> Unit): Long {
        tamanhoEsperado = esperado
        bytesConfirmados = 0L
        etapa = "gravação"
        val bloco = ByteArray(BLOCO_TRANSFERENCIA)
        while (true) {
            conferirContinuidade()
            val lidos = entrada.read(bloco)
            if (lidos < 0) break
            if (lidos == 0) continue
            if (lidos > esperado - bytesConfirmados) throw IOException("Arquivo local mudou")
            val escritos = gravar(bloco, bytesConfirmados, lidos)
            if (escritos != lidos.toLong()) throw IOException("Gravação incompleta no servidor")
            bytesConfirmados += escritos
        }
        if (bytesConfirmados != esperado) throw IOException("Arquivo local mudou")
        conferirContinuidade()
        etapa = "confirmação da gravação"
        confirmar()
        return bytesConfirmados
    }

    internal fun conferirProva(entrada: InputStream, esperado: ByteArray) {
        val bloco = ByteArray(BLOCO_TRANSFERENCIA)
        var offset = 0
        while (true) {
            conferirContinuidade()
            val lidos = entrada.read(bloco)
            if (lidos < 0) break
            if (lidos > esperado.size - offset) throw IOException("Prova de leitura divergente")
            for (i in 0 until lidos) {
                if (bloco[i] != esperado[offset + i]) throw IOException("Prova de leitura divergente")
            }
            offset += lidos
        }
        if (offset != esperado.size) throw IOException("Prova de leitura incompleta")
    }

    /**
     * Cria a cadeia de pastas, ignorando as que já existem.
     *
     * `mkdir` numa pasta existente devolve `STATUS_OBJECT_NAME_COLLISION`, que
     * aqui é sucesso — a pasta existe, que é o que se queria. Tratar como erro
     * faria a criação parar no primeiro nível já existente, que é o caso comum.
     */
    private fun criarPastas(d: DiskShare, caminhoPasta: String, log: LogConexao?) {
        if (caminhoPasta.isBlank()) return
        var acumulado = ""
        for (parte in caminhoPasta.split("\\").filter { it.isNotBlank() }) {
            acumulado = if (acumulado.isEmpty()) parte else "$acumulado\\$parte"
            try {
                d.mkdir(acumulado)
                log?.ok("SMB: criada '$acumulado'")
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_OBJECT_NAME_COLLISION) continue
                throw e
            }
        }
    }

    override fun tamanhoRemoto(caminhoRelativo: String, nomeRemoto: String): Long = try {
        val d = abrir(null)
        val alvo = caminho(perfil.caminhoRemoto, caminhoRelativo, nomeRemoto)
        d.getFileInformation(alvo).standardInformation.endOfFile
    } catch (_: Exception) { -1L }

    override fun fechar() {
        if (conexao?.isConnected != true) {
            invalidarConexao()
            return
        }
        try { share?.close() } catch (_: Exception) { }
        try { sessao?.close() } catch (_: Exception) { }
        try { conexao?.close() } catch (_: Exception) { }
        try { cliente?.close() } catch (_: Exception) { }
        share = null; sessao = null; conexao = null; cliente = null
        cacheRaiz = null
    }

    /**
     * A tradução do erro para o que se faz a respeito.
     *
     * Complementa o diagnóstico por etapa, bytes e cadeia de tipos. Mensagens
     * arbitrárias do servidor não entram no resumo, pois podem citar a pasta
     * de um paciente. Esta linha orienta quem está na sala sobre a configuração.
     */
    private fun dica(e: Exception): String = when {
        e is SMBApiException && e.status == NtStatus.STATUS_LOGON_FAILURE ->
            "Usuário ou senha recusados pelo servidor. Se a conta é de domínio, " +
            "confira se o domínio está no campo próprio e não junto do usuário."
        e is SMBApiException && e.status == NtStatus.STATUS_BAD_NETWORK_NAME ->
            "O share '${perfil.share}' não existe nesse servidor. O share é a " +
            "primeira pasta do caminho de rede; o resto vai no caminho remoto."
        e is SMBApiException && e.status == NtStatus.STATUS_ACCESS_DENIED ->
            "Autenticou, mas a conta não pode escrever aí. É permissão no servidor."
        e is java.net.SocketTimeoutException || e is java.net.ConnectException ->
            "Não houve resposta em ${perfil.host}:${perfil.portaEfetiva()}. " +
            "Confira o endereço, se o tablet está na rede certa e se a porta " +
            "está liberada no firewall."
        e is java.net.UnknownHostException ->
            "O nome '${perfil.host}' não foi resolvido. Tente o IP."
        else -> "Sem tradução conhecida para este erro — copie o log inteiro."
    }

    private companion object {
        const val BLOCO_TRANSFERENCIA = 64 * 1024
        val ESTADOS_CONEXAO_PERDIDA = setOf("STATUS_NETWORK_SESSION_EXPIRED", "STATUS_USER_SESSION_DELETED",
            "STATUS_NETWORK_NAME_DELETED", "STATUS_CONNECTION_DISCONNECTED", "STATUS_CONNECTION_RESET",
            "STATUS_IO_TIMEOUT")
        const val LIMITE_DOCUMENTO = 64L * 1024 * 1024
    }
}
