package com.radioterapia.ai.sync.destino

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.radioterapia.ai.sync.DestinoSync
import com.radioterapia.ai.sync.LogConexao
import com.radioterapia.ai.sync.PerfilSync
import java.io.File
import java.util.Properties

/**
 * Destino SFTP — SSH, e não "FTP com S".
 *
 * A CHAVE DO SERVIDOR NÃO É VERIFICADA, e isto precisa estar escrito.
 * `StrictHostKeyChecking=no` aceita qualquer servidor que atenda no endereço
 * configurado. A alternativa honesta seria pedir ao técnico de radioterapia que
 * conferisse o fingerprint SSH do servidor na primeira conexão — uma pergunta
 * que ele não tem como responder, e que ele responderia "sim" sempre, o que é
 * pior que não perguntar porque cria aparência de verificação.
 *
 * O que sustenta a decisão: o destino é um endereço da rede interna da própria
 * instituição, digitado pela TI dela, e o SSH continua cifrando o transporte. O
 * que se perde é a proteção contra alguém que já esteja DENTRO da rede do
 * hospital se passando pelo servidor de arquivos. Está registrado aqui para que
 * a escolha seja reversível por quem souber o que está trocando — e não uma
 * linha de configuração que ninguém lembra de onde veio.
 *
 * A BIBLIOTECA É O FORK DO mwiede. O JSch original parou em 2018 e não negocia
 * os algoritmos de troca de chave que o OpenSSH atual exige; o erro é
 * "Algorithm negotiation fail", que não parece nem um pouco com "biblioteca
 * velha demais para este servidor".
 */
class DestinoSftp(
    private val perfil: PerfilSync,
    private val senha: String,
    private val continuar: () -> Boolean = { true },
) : DestinoSync {

    private var sessao: Session? = null
    private var canal: ChannelSftp? = null

    private fun abrir(log: LogConexao?): ChannelSftp {
        canal?.let { if (it.isConnected) return it }
        fechar()
        val jsch = JSch()
        log?.passo("SFTP: conectando em ${perfil.host}:${perfil.portaEfetiva()}")
        val s = jsch.getSession(perfil.usuario.trim(), perfil.host.trim(), perfil.portaEfetiva())
        s.setPassword(senha)
        log?.passo("SFTP: usuário '${perfil.usuario}'")
        log?.senha(senha)
        s.setConfig(Properties().apply {
            // Ver o cabeçalho desta classe: a decisão está documentada lá.
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", "password,keyboard-interactive")
        })
        s.timeout = 20_000
        s.connect()
        sessao = s
        log?.ok("SFTP: sessão SSH aberta — servidor ${s.serverVersion}")
        val c = s.openChannel("sftp") as ChannelSftp
        c.connect(20_000)
        canal = c
        log?.ok("SFTP: canal aberto")
        return c
    }

    /** `mkdir` em cada nível; "já existe" é sucesso. */
    private fun criarPastas(c: ChannelSftp, caminhoPasta: String, log: LogConexao?) {
        for (nivel in CaminhoRemoto.niveis(caminhoPasta)) {
            try {
                c.mkdir(nivel)
                log?.ok("SFTP: criada '$nivel'")
            } catch (e: SftpException) {
                // GUARDA: "já existe" se confere pela própria pasta, e não pelo
                // código do erro. O OpenSSH devolve SSH_FX_FAILURE (4), porque a
                // versão 3 do protocolo não tem código para isso; outros
                // servidores devolvem 11, o "já existe" das versões seguintes.
                // Aceitar só o 4 fazia todo paciente novo falhar nesses
                // servidores, logo depois de o teste de conexão passar.
                if (!ehPasta(c, nivel)) throw e
            }
        }
    }

    private fun ehPasta(c: ChannelSftp, caminho: String): Boolean =
        try { c.stat(caminho).isDir } catch (_: SftpException) { false }

    /** Grava; se a pasta não existe, cria a cadeia e grava de novo. */
    private fun gravar(c: ChannelSftp, pasta: String, alvo: String, log: LogConexao?,
                       abrirConteudo: () -> java.io.InputStream) {
        try {
            abrirConteudo().use { c.put(it, alvo) }
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
            log?.passo("SFTP: caminho não existe, criando '$pasta'")
            criarPastas(c, pasta, log)
            abrirConteudo().use { c.put(it, alvo) }
        }
    }

    override fun testar(log: LogConexao): Boolean = try {
        val c = abrir(log)
        val pasta = CaminhoRemoto.juntar(perfil.caminhoRemoto)
        val alvo = CaminhoRemoto.juntar(pasta, ".photoid_teste_${System.currentTimeMillis()}.tmp")
        log.passo("SFTP: gravando arquivo de prova em '$alvo'")
        gravar(c, pasta, alvo, log) { java.io.ByteArrayInputStream(ByteArray(0)) }
        log.ok("SFTP: gravação confirmada")
        try { c.rm(alvo); log.ok("SFTP: arquivo de prova removido") }
        catch (_: Exception) {
            log.passo("SFTP: não foi possível remover o arquivo de prova. Ele fica lá, com 0 byte.")
        }
        true
    } catch (e: Exception) {
        log.excecao("SFTP", e)
        log.passo(dica(e))
        fechar()
        false
    }

    override fun enviar(local: File, caminhoRelativo: String, nomeRemoto: String,
                        log: LogConexao?): DestinoSync.Resultado {
        for (tentativa in 1..2) {
            try {
                val c = abrir(log)
                val pasta = CaminhoRemoto.juntar(perfil.caminhoRemoto, caminhoRelativo)
                gravar(c, pasta, CaminhoRemoto.juntar(pasta, nomeRemoto), log) { local.inputStream() }
                return DestinoSync.Resultado.OK
            } catch (e: Exception) {
                log?.excecao("SFTP", e)
                // "Auth fail" e "Algorithm negotiation fail" não melhoram
                // sozinhos; permissão negada no servidor também não.
                val permanente = when (e) {
                    is JSchException -> e.message?.let {
                        it.contains("Auth", ignoreCase = true) || it.contains("negotiation", ignoreCase = true)
                    } == true
                    is SftpException -> e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED &&
                        sessao?.isConnected == true
                    else -> false
                }
                if (permanente) {
                    fechar()
                    return DestinoSync.Resultado.recusado("SFTP: ${e.message}")
                }
                // Qualquer outro erro de JSch é de sessão ou de conexão; um erro
                // de SFTP com a sessão já caída também. Os dois pedem sessão nova.
                val transporte = e is JSchException || sessao?.isConnected != true
                if (transporte) fechar()
                if (transporte && tentativa == 1 && continuar()) {
                    log?.passo("SFTP: reconexão única; arquivo reiniciado desde o byte zero")
                    continue
                }
                val erro = if (e is SftpException) "SFTP ${e.id}: ${e.message}" else
                    "SFTP: ${e.message ?: e.javaClass.simpleName}"
                return if (transporte) DestinoSync.Resultado(false, erro, conexaoInterrompida = true)
                else DestinoSync.Resultado.falha(erro)
            }
        }
        error("Tentativas SFTP esgotadas")
    }

    override fun tamanhoRemoto(caminhoRelativo: String, nomeRemoto: String): Long = try {
        abrir(null).lstat(CaminhoRemoto.juntar(perfil.caminhoRemoto, caminhoRelativo, nomeRemoto)).size
    } catch (_: Exception) { -1L }

    override fun fechar() {
        try { canal?.disconnect() } catch (_: Exception) { }
        try { sessao?.disconnect() } catch (_: Exception) { }
        canal = null; sessao = null
    }

    private fun dica(e: Exception): String = when {
        e.message?.contains("Auth fail", ignoreCase = true) == true ->
            "Usuário ou senha recusados. Se o servidor só aceita chave, senha não passa."
        e.message?.contains("negotiation", ignoreCase = true) == true ->
            "Servidor e app não têm algoritmo em comum. Copie o log e mostre à TI: " +
            "a lista negociada está nele."
        e.cause is java.net.ConnectException || e.cause is java.net.SocketTimeoutException ||
            e is java.net.ConnectException || e is java.net.SocketTimeoutException ->
            "Não houve resposta em ${perfil.host}:${perfil.portaEfetiva()}. SFTP costuma " +
            "ser a porta 22, e não a 21 do FTP."
        else -> "Sem tradução conhecida para este erro — copie o log inteiro."
    }
}
