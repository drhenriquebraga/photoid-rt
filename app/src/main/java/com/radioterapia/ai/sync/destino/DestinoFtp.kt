package com.radioterapia.ai.sync.destino

import com.radioterapia.ai.sync.DestinoSync
import com.radioterapia.ai.sync.LogConexao
import com.radioterapia.ai.sync.PerfilSync
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPReply
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Destino FTP.
 *
 * Existe porque serviço antigo tem FTP e não tem mais nada — e trocar o
 * servidor de arquivos do hospital não é decisão do setor de radioterapia.
 * FTP simples, sem TLS: o FTPS não está implementado.
 *
 * MODO PASSIVO SEMPRE. No ativo é o servidor que abre a conexão de dados de
 * volta para o tablet, e nenhuma rede de hospital deixa isso passar. O sintoma
 * é característico e engana: o login funciona, a listagem funciona, e a
 * transferência trava até o timeout — parece problema de arquivo grande.
 *
 * MODO BINÁRIO SEMPRE. O padrão do protocolo é ASCII, que "conserta" fim de
 * linha no meio do fluxo. Num JPEG isso é corrupção silenciosa: o arquivo chega,
 * tem tamanho parecido, e não abre.
 *
 * AS PASTAS SÃO CRIADAS ANTES DO ENVIO, e não depois de um envio recusado.
 * Há servidor que aceita o STOR, abre a conexão de dados e só então descobre
 * que a pasta não existe e derruba a conexão. O cliente vê uma exceção no meio
 * da cópia, e não a recusa que mandaria criar a pasta; com foto pequena o
 * envio "passa" por acaso, porque cabe no buffer antes da queda. Criar antes,
 * uma vez por pasta e por conexão, funciona igual em qualquer servidor.
 */
class DestinoFtp(
    private val perfil: PerfilSync,
    private val senha: String,
    private val continuar: () -> Boolean = { true },
) : DestinoSync {

    private var ftp: FTPClient? = null

    /** Pastas já garantidas nesta conexão: o MKD sai uma vez por pasta, não por arquivo. */
    private val pastasProntas = mutableSetOf<String>()

    /** Credencial recusada pelo servidor: não melhora com repetição. */
    private class LoginRecusado(mensagem: String) : IOException(mensagem)

    /** O servidor atendeu e recusou a sessão (cheio, em manutenção). */
    private class SessaoRecusada(mensagem: String) : IOException(mensagem)

    private fun abrir(log: LogConexao?): FTPClient {
        ftp?.let { if (it.isConnected) return it }
        fechar()
        val c = FTPClient()
        // GUARDA: a codificação vai ANTES do connect. O commons-net monta o
        // leitor e o escritor do canal de controle na conexão; trocar depois
        // não tem efeito, e nome com acento sai em Latin-1. O servidor
        // responde "501 Invalid character", que não parece problema de acento.
        c.controlEncoding = "UTF-8"
        c.connectTimeout = 20_000
        c.defaultTimeout = 20_000
        log?.passo("FTP: conectando em ${perfil.host}:${perfil.portaEfetiva()}")
        c.connect(perfil.host.trim(), perfil.portaEfetiva())
        c.setSoTimeout(60_000)
        if (!FTPReply.isPositiveCompletion(c.replyCode)) {
            val r = c.replyString
            try { c.disconnect() } catch (_: Exception) { }
            throw SessaoRecusada("servidor recusou a conexão: $r")
        }
        log?.ok("FTP: conectado — ${c.replyString.trim()}")

        val usuario = perfil.usuario.trim().ifBlank { "anonymous" }
        log?.passo("FTP: autenticando como '$usuario'")
        if (perfil.usuario.isNotBlank()) log?.senha(senha)
        if (!c.login(usuario, if (perfil.usuario.isBlank()) "photoid@rt" else senha)) {
            val r = c.replyString
            try { c.disconnect() } catch (_: Exception) { }
            throw LoginRecusado("login recusado: $r")
        }
        log?.ok("FTP: autenticado")
        // Servidor que só fala UTF-8 depois de pedido. A resposta não importa:
        // quem não conhece o comando segue no padrão dele.
        try { c.sendCommand("OPTS UTF8 ON") } catch (_: IOException) { }
        c.enterLocalPassiveMode()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        log?.passo("FTP: modo passivo e transferência binária")
        ftp = c
        return c
    }

    /**
     * Cria a cadeia de pastas sem perguntar se existe.
     *
     * `MKD` numa pasta existente devolve 550, que aqui é sucesso — a pasta
     * existe, que é o que se queria. Perguntar antes com `CWD` custaria uma ida
     * ao servidor por nível e falharia igual onde não há permissão de leitura
     * acima do destino. Se a pasta não puder ser criada, quem diz é o STOR.
     */
    private fun garantirPastas(c: FTPClient, pasta: String, log: LogConexao?) {
        if (pasta.isBlank() || pasta == "/" || pasta in pastasProntas) return
        for (nivel in CaminhoRemoto.niveis(pasta)) {
            if (nivel in pastasProntas) continue
            if (c.makeDirectory(nivel)) log?.ok("FTP: criada '$nivel'")
            pastasProntas.add(nivel)
        }
    }

    override fun testar(log: LogConexao): Boolean = try {
        testarInterno(log)
    } catch (e: Exception) {
        log.excecao("FTP", e)
        fechar()
        false
    }

    private fun testarInterno(log: LogConexao): Boolean {
        val c = abrir(log)
        val pasta = CaminhoRemoto.juntar(perfil.caminhoRemoto)
        val alvo = CaminhoRemoto.juntar(pasta, ".photoid_teste_${System.currentTimeMillis()}.tmp")
        garantirPastas(c, pasta, log)
        log.passo("FTP: gravando arquivo de prova em '$alvo'")
        if (!c.storeFile(alvo, java.io.ByteArrayInputStream(ByteArray(0)))) {
            log.falha("FTP: gravação recusada — ${c.replyString.trim()}")
            log.passo("Confira o caminho remoto e a permissão de escrita da conta.")
            return false
        }
        log.ok("FTP: gravação confirmada")
        if (c.deleteFile(alvo)) log.ok("FTP: arquivo de prova removido")
        else log.passo("FTP: não foi possível remover o arquivo de prova. Ele fica lá, com 0 byte.")
        return true
    }

    override fun enviar(local: File, caminhoRelativo: String, nomeRemoto: String,
                        log: LogConexao?): DestinoSync.Resultado {
        for (tentativa in 1..2) {
            try {
                val c = abrir(log)
                val pasta = CaminhoRemoto.juntar(perfil.caminhoRemoto, caminhoRelativo)
                garantirPastas(c, pasta, log)
                val alvo = CaminhoRemoto.juntar(pasta, nomeRemoto)
                if (local.inputStream().use { c.storeFile(alvo, it) }) return DestinoSync.Resultado.OK
                val r = c.replyString.trim()
                // 530 é "não autenticado"; 550 e 553 no store são permissão ou
                // caminho. Nenhum melhora sozinho, e repetir a noite inteira só
                // enche o log do servidor.
                return if (c.replyCode == 530 || c.replyCode == 550 || c.replyCode == 553)
                    DestinoSync.Resultado.recusado("FTP ${c.replyCode}: $r")
                else DestinoSync.Resultado.falha("FTP ${c.replyCode}: $r")
            } catch (e: LoginRecusado) {
                log?.excecao("FTP", e)
                fechar()
                return DestinoSync.Resultado.recusado(e.message ?: "login recusado")
            } catch (e: Exception) {
                log?.excecao("FTP", e)
                // Conexão em estado desconhecido não é reaproveitada: o
                // isConnected do commons-net continua verdadeiro depois que o
                // servidor fecha a sessão, e todo envio seguinte falharia igual.
                fechar()
                val transporte = ehTransporte(e)
                if (transporte && tentativa == 1 && continuar()) {
                    log?.passo("FTP: reconexão única; arquivo reiniciado desde o byte zero")
                    continue
                }
                val erro = "${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
                return if (transporte) DestinoSync.Resultado(false, erro, conexaoInterrompida = true)
                else DestinoSync.Resultado.falha(erro)
            }
        }
        error("Tentativas FTP esgotadas")
    }

    override fun tamanhoRemoto(caminhoRelativo: String, nomeRemoto: String): Long = try {
        val c = abrir(null)
        val alvo = CaminhoRemoto.juntar(perfil.caminhoRemoto, caminhoRelativo, nomeRemoto)
        c.mlistFile(alvo)?.size ?: c.listFiles(alvo).firstOrNull()?.size ?: -1L
    } catch (_: Exception) { -1L }

    override fun fechar() {
        try { ftp?.logout() } catch (_: Exception) { }
        try { ftp?.disconnect() } catch (_: Exception) { }
        ftp = null
        pastasProntas.clear()
    }

    private fun ehTransporte(e: Throwable): Boolean {
        var atual: Throwable? = e
        var passos = 0
        while (atual != null && passos++ < 16) {
            if (atual is SocketException || atual is SocketTimeoutException || atual is EOFException ||
                atual is UnknownHostException || atual is FTPConnectionClosedException ||
                atual is SessaoRecusada) return true
            atual = atual.cause
        }
        return false
    }
}
