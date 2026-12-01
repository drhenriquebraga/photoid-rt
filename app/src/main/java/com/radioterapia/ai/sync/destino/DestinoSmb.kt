package com.radioterapia.ai.sync.destino

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.radioterapia.ai.sync.DestinoSync
import com.radioterapia.ai.sync.LogConexao
import com.radioterapia.ai.sync.PerfilSync
import java.io.File
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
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
    private val continuar: () -> Boolean = { true },
) : DestinoSync {

    private var cliente: SMBClient? = null
    private var conexao: Connection? = null
    private var sessao: Session? = null
    private var share: DiskShare? = null
    private var etapa = "início"
    private var bytesConfirmados = 0L
    private var tamanhoEsperado = 0L
    private var tentativaAtual = 1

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

    override fun testar(log: LogConexao): Boolean = resultadoEnvio(log) {
        val d = abrir(log)
        val pastaAlvo = caminho(perfil.caminhoRemoto)
        // Um arquivo vazio testa CREATE, mas não testa WRITE nem READ. A prova
        // usa o mesmo envio em blocos das fotos e confere os bytes relidos.
        val dados = ByteArray(BLOCO_TRANSFERENCIA * 3 + 17) { (it * 31 + 7).toByte() }
        val nomeProva = ".photoid_teste_${UUID.randomUUID()}.tmp"
        val alvo = caminho(pastaAlvo, nomeProva)
        var criada = false
        fun abrirProva() = d.openFile(alvo, EnumSet.of(AccessMask.GENERIC_WRITE), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_CREATE, null)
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
                SMB2CreateDisposition.FILE_OPEN, null).use { f ->
                f.inputStream.use { entrada -> conferirProva(entrada, dados) }
            }
            log.ok("SMB: releitura conferida, ${dados.size} bytes idênticos")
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

    private fun resultadoEnvio(log: LogConexao?,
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
                log?.passo(dica(e))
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
        share = null; sessao = null; conexao = null; cliente = null
        // Socket inválido não recebe TREE_DISCONNECT/LOGOFF: force fecha o
        // transporte e impede que cada limpeza espere outro timeout de rede.
        try { conn?.close(true) } catch (_: Exception) { }
        try { cli?.close() } catch (_: Exception) { }
    }

    private fun escrever(d: DiskShare, alvo: String, local: File) {
        conferirContinuidade()
        etapa = "abertura do arquivo"
        tamanhoEsperado = local.length()
        val acesso = EnumSet.of(AccessMask.GENERIC_WRITE)
        d.openFile(
            alvo,
            acesso,
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null,
        ).use { f ->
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
    }
}
