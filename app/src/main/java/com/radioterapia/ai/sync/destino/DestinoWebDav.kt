package com.radioterapia.ai.sync.destino

import com.radioterapia.ai.sync.DestinoSync
import com.radioterapia.ai.sync.LogConexao
import com.radioterapia.ai.sync.PerfilSync
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Destino WebDAV — NAS de prateleira, Nextcloud, IIS com WebDAV ligado.
 *
 * SEM BIBLIOTECA, de propósito. WebDAV aqui é HTTP com um verbo a mais: `PUT`
 * grava o arquivo, `HEAD` mede, `DELETE` tira o arquivo de prova do teste e
 * `MKCOL` cria a pasta. Os três primeiros saem pelo `HttpURLConnection` da
 * plataforma; o `MKCOL` não pode (ver [mkcol]) e sai num socket próprio, pelo
 * mesmo TLS da plataforma.
 *
 * A MESMA INJEÇÃO DIRETA do SMB, pela mesma razão: tenta o `PUT` no caminho
 * final e só cria a cadeia de pastas se o servidor responder 404 ou 409. O 409
 * é o WebDAV dizendo, especificamente, "a coleção pai não existe" — é o código
 * que a RFC 4918 reserva para isso.
 */
class DestinoWebDav(
    private val perfil: PerfilSync,
    private val senha: String,
    private val continuar: () -> Boolean = { true },
) : DestinoSync {

    // GUARDA: kotlin.io.encoding, e não android.util.Base64 nem java.util.Base64.
    // O java.util só existe a partir da API 26 (o app roda desde a 24), e o
    // android.util devolve nulo no teste de unidade, o que mandava "Basic null"
    // ao servidor de teste e escondia todo o resto atrás de um 401.
    @OptIn(ExperimentalEncodingApi::class)
    private val autorizacao: String? by lazy {
        if (perfil.usuario.isBlank()) null
        else "Basic " + Base64.Default.encode(
            "${perfil.usuario.trim()}:$senha".toByteArray(Charsets.UTF_8))
    }

    /** Junta a URL base ao caminho, sem barra dupla e sem barra faltando. */
    private fun url(vararg partes: String): String {
        val base = perfil.urlBase.trim().trimEnd('/')
        val resto = partes.filter { it.isNotBlank() }
            .joinToString("/") { it.trim('/').replace('\\', '/') }
        // Espaço e acento em nome de pasta de paciente são a regra, não a
        // exceção. Sem codificar, o servidor devolve 400 e a mensagem fala de
        // sintaxe de requisição, não do nome do paciente.
        val codificado = resto.split("/").joinToString("/") { seg ->
            java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (codificado.isEmpty()) base else "$base/$codificado"
    }

    private fun abrir(endereco: String, metodo: String): HttpURLConnection {
        val c = URL(endereco).openConnection() as HttpURLConnection
        c.requestMethod = metodo
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = false
        autorizacao?.let { c.setRequestProperty("Authorization", it) }
        return c
    }

    override fun testar(log: LogConexao): Boolean = try {
        testarInterno(log)
    } catch (e: Exception) {
        log.excecao("WebDAV", e)
        false
    }

    private fun testarInterno(log: LogConexao): Boolean {
        log.passo("WebDAV: base '${perfil.urlBase}'")
        if (autorizacao == null) log.passo("WebDAV: sem usuário — acesso anônimo")
        else { log.passo("WebDAV: usuário '${perfil.usuario}' (Basic)"); log.senha(senha) }
        val nomeProva = ".photoid_teste_${System.currentTimeMillis()}.tmp"
        val alvo = url(perfil.caminhoRemoto, nomeProva)
        log.passo("WebDAV: PUT em '$alvo'")
        var cod = put(alvo, null)
        if (cod == 404 || cod == 409) {
            log.passo("WebDAV: respondeu $cod — a coleção pai não existe. Criando.")
            criarColecoes(perfil.caminhoRemoto, log)
            cod = put(alvo, null)
        }
        if (cod !in 200..299) {
            log.falha("WebDAV: PUT devolveu $cod")
            log.passo(dica(cod))
            return false
        }
        log.ok("WebDAV: gravação confirmada ($cod)")
        val delCod = try { abrir(alvo, "DELETE").let { it.connect(); it.responseCode } }
                     catch (_: Exception) { -1 }
        if (delCod in 200..299) log.ok("WebDAV: arquivo de prova removido")
        else log.passo("WebDAV: não foi possível remover o arquivo de prova ($delCod). " +
                "Ele fica lá, com 0 byte.")
        return true
    }

    private fun put(endereco: String, local: File?): Int {
        val c = abrir(endereco, "PUT")
        c.doOutput = true
        // ENVIO EM FLUXO, e não pelo buffer interno do HttpURLConnection. Sem
        // isto, a foto inteira é acumulada em memória antes de sair — e uma
        // série de fotos numa varredura derrubaria o app por falta de heap no
        // tablet, num erro que aponta a alocação e não a causa.
        if (local != null) {
            c.setFixedLengthStreamingMode(local.length())
            c.setRequestProperty("Content-Type", "application/octet-stream")
        } else {
            c.setFixedLengthStreamingMode(0L)
        }
        return try {
            c.outputStream.use { saida ->
                local?.inputStream()?.use { entrada -> entrada.copyTo(saida, 64 * 1024) }
            }
            c.responseCode
        } finally {
            try { c.disconnect() } catch (_: Exception) { }
        }
    }

    /**
     * `MKCOL` em cada nível. 405 significa "já existe", e aqui isso é sucesso.
     * Erro de transporte sobe: com a rede caída, seguir criando o resto só
     * repetiria a mesma espera.
     */
    private fun criarColecoes(caminho: String, log: LogConexao?) {
        var acumulado = ""
        for (parte in caminho.split('/', '\\').filter { it.isNotBlank() }) {
            acumulado = if (acumulado.isEmpty()) parte else "$acumulado/$parte"
            val cod = mkcol(url(acumulado))
            if (cod in 200..299) log?.ok("WebDAV: criada '$acumulado'")
            else if (cod != 405) log?.passo("WebDAV: MKCOL '$acumulado' devolveu $cod")
        }
    }

    /**
     * MKCOL por fora do HttpURLConnection.
     *
     * GUARDA: o HttpURLConnection, no Android e no Java, só aceita os verbos
     * do HTTP básico (GET, POST, HEAD, OPTIONS, PUT, DELETE, TRACE e, no
     * Android, PATCH). `requestMethod = "MKCOL"` lança ProtocolException antes
     * de qualquer byte sair, e nenhuma pasta de paciente nova era criada: o
     * teste de conexão passava numa pasta que já existia, e cada paciente novo
     * ficava pendente para sempre. A requisição é uma linha e da resposta só
     * interessa o código, então ela vai direto no socket.
     *
     * GUARDA: no HTTPS, a identificação do servidor ("HTTPS") é ligada antes do
     * handshake. Sem ela o socket TLS aceita qualquer certificado válido,
     * emitido para qualquer nome.
     */
    private fun mkcol(endereco: String): Int {
        val u = URL(endereco)
        val tls = u.protocol.equals("https", ignoreCase = true)
        val porta = if (u.port > 0) u.port else u.defaultPort
        val bruto = Socket()
        try {
            bruto.connect(InetSocketAddress(u.host, porta), 20_000)
            bruto.soTimeout = 60_000
            val canal: Socket = if (tls) {
                (HttpsURLConnection.getDefaultSSLSocketFactory()
                    .createSocket(bruto, u.host, porta, true) as SSLSocket).apply {
                    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    startHandshake()
                }
            } else bruto
            val hospedeiro = if (u.port > 0) "${u.host}:${u.port}" else u.host
            val pedido = buildString {
                append("MKCOL ").append(u.file.ifEmpty { "/" }).append(" HTTP/1.1\r\n")
                append("Host: ").append(hospedeiro).append("\r\n")
                autorizacao?.let { append("Authorization: ").append(it).append("\r\n") }
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            canal.getOutputStream().apply {
                write(pedido.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val status = lerLinha(canal.getInputStream())
            return status.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("resposta HTTP inválida ao MKCOL")
        } finally {
            try { bruto.close() } catch (_: Exception) { }
        }
    }

    private fun lerLinha(entrada: InputStream): String {
        val linha = StringBuilder()
        while (linha.length < 8_192) {
            val b = entrada.read()
            if (b < 0) {
                if (linha.isEmpty()) throw EOFException("servidor fechou sem responder ao MKCOL")
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) linha.append(b.toChar())
        }
        return linha.toString()
    }

    override fun enviar(local: File, caminhoRelativo: String, nomeRemoto: String,
                        log: LogConexao?): DestinoSync.Resultado {
        for (tentativa in 1..2) {
            try {
                val alvo = url(perfil.caminhoRemoto, caminhoRelativo, nomeRemoto)
                var cod = put(alvo, local)
                if (cod == 404 || cod == 409) {
                    criarColecoes(listOf(perfil.caminhoRemoto, caminhoRelativo)
                        .filter { it.isNotBlank() }.joinToString("/"), log)
                    cod = put(alvo, local)
                }
                return when {
                    cod in 200..299 -> DestinoSync.Resultado.OK
                    cod == 401 || cod == 403 -> DestinoSync.Resultado.recusado("HTTP $cod — ${dica(cod)}")
                    cod == 507 -> DestinoSync.Resultado.recusado("HTTP 507 — sem espaço no servidor")
                    else -> DestinoSync.Resultado.falha("HTTP $cod")
                }
            } catch (e: Exception) {
                log?.excecao("WebDAV", e)
                val erro = "${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
                // Certificado recusado não melhora sozinho: é configuração.
                if (ehCertificado(e)) return DestinoSync.Resultado.recusado(
                    "$erro — o certificado do servidor não confere com o endereço ou não é confiável")
                val transporte = ehTransporte(e)
                if (transporte && tentativa == 1 && continuar()) {
                    log?.passo("WebDAV: reconexão única; arquivo reiniciado desde o byte zero")
                    continue
                }
                return if (transporte) DestinoSync.Resultado(false, erro, conexaoInterrompida = true)
                else DestinoSync.Resultado.falha(erro)
            }
        }
        error("Tentativas WebDAV esgotadas")
    }

    override fun tamanhoRemoto(caminhoRelativo: String, nomeRemoto: String): Long = try {
        val c = abrir(url(perfil.caminhoRemoto, caminhoRelativo, nomeRemoto), "HEAD")
        c.connect()
        val tam = if (c.responseCode in 200..299) c.getHeaderFieldLong("Content-Length", -1L) else -1L
        try { c.disconnect() } catch (_: Exception) { }
        tam
    } catch (_: Exception) { -1L }

    override fun fechar() {
        // Sem sessão para encerrar: cada requisição HTTP abre e fecha a sua.
    }

    private fun causas(e: Throwable): List<Throwable> {
        val lista = mutableListOf<Throwable>()
        var atual: Throwable? = e
        while (atual != null && lista.size < 16 && lista.none { it === atual }) {
            lista.add(atual)
            atual = atual.cause
        }
        return lista
    }

    private fun ehTransporte(e: Throwable): Boolean = causas(e).any {
        it is SocketException || it is SocketTimeoutException || it is EOFException ||
            it is UnknownHostException
    }

    private fun ehCertificado(e: Throwable): Boolean = !ehTransporte(e) && causas(e).any {
        it is SSLPeerUnverifiedException || it is SSLHandshakeException || it is CertificateException
    }

    private fun dica(cod: Int): String = when (cod) {
        401 -> "Usuário ou senha recusados. Em Nextcloud e afins, a senha do app " +
               "costuma ser uma senha de aplicativo, e não a de login."
        403 -> "Autenticou, mas a conta não pode escrever aí. É permissão no servidor."
        404, 409 -> "A pasta de destino não existe e não foi possível criá-la."
        405 -> "O servidor não aceita PUT nesse endereço. Confira se o WebDAV está " +
               "ligado e se a URL aponta a pasta, e não a página de login."
        507 -> "Sem espaço no servidor."
        else -> "Resposta HTTP $cod — copie o log inteiro."
    }
}
