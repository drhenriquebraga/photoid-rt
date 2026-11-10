package com.radioterapia.ai.voice

import android.content.Context
import com.radioterapia.ai.BuildConfig
import com.radioterapia.ai.consent.ConsentActivity
import com.radioterapia.ai.i18n.LocaleManager
import com.radioterapia.ai.security.CredentialStore
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** Única fronteira de rede da consulta por voz. A chave pertence à clínica. */
internal object ConsultaVozRemota {
    enum class ResultadoChave { SALVA, INVALIDA, SERVICO }

    const val PREFS = "consulta_voz_groq"
    const val OPT_IN = "ativa"
    internal const val MODELO = "whisper-large-v3"
    private const val BASE = "https://api.groq.com/openai/v1"
    private const val LIMITE_JSON = 256 * 1024
    private val formatoChave = Regex("[a-zA-Z0-9_-]{16,512}")

    fun temChave(context: Context): Boolean = chave(context).isNotEmpty()

    fun salvarChave(context: Context, entrada: String): ResultadoChave {
        if (!habilitada(context)) return ResultadoChave.SERVICO
        val chave = entrada.trim()
        if (!formatoChave.matches(chave)) return ResultadoChave.INVALIDA
        return try {
            consultar(chave, "/models/$MODELO") { conexao ->
                val status = conexao.responseCode
                when {
                    status == 401 || status == 403 -> ResultadoChave.INVALIDA
                    status != 200 || !modeloDisponivel(status, lerJson(conexao)) -> ResultadoChave.SERVICO
                    CredentialStore(context).salvarChaveGroq(chave) -> {
                        ConsultaVozDisponibilidade.invalidar()
                        ResultadoChave.SALVA
                    }
                    else -> ResultadoChave.SERVICO
                }
            }
        } catch (_: Exception) { ResultadoChave.SERVICO }
    }

    fun removerChave(context: Context) {
        if (!BuildConfig.CONSULTA_VOZ) return
        check(CredentialStore(context).limparChaveGroq())
        ConsultaVozDisponibilidade.invalidar()
    }

    fun pingar(context: Context): Boolean {
        val chave = chave(context)
        if (chave.isEmpty()) return false
        return try {
            consultar(chave, "/models/$MODELO") { conexao ->
                val status = conexao.responseCode
                status == 200 && modeloDisponivel(status, lerJson(conexao))
            }
        } catch (_: Exception) { false }
    }

    @Throws(IOException::class)
    fun transcrever(context: Context, amostras: ShortArray): String {
        val chave = chave(context)
        if (chave.isEmpty() || !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(OPT_IN, false)) throw IOException()
        try {
            val idioma = LocaleManager.obterIdiomaAtual(context)
            return consultar(chave, "/audio/transcriptions", leituraMs = 30_000) { conexao ->
                conexao.requestMethod = "POST"
                conexao.doOutput = true
                val limite = "photoid-${UUID.randomUUID()}"
                val campos = mapOf("model" to MODELO, "temperature" to "0", "response_format" to "verbose_json",
                    "language" to idioma)
                val inicio = buildString {
                    for ((nome, valor) in campos) {
                        append("--$limite\r\nContent-Disposition: form-data; name=\"$nome\"\r\n\r\n$valor\r\n")
                    }
                    append("--$limite\r\nContent-Disposition: form-data; name=\"file\"; filename=\"bloco.wav\"\r\n")
                    append("Content-Type: audio/wav\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                val fim = "\r\n--$limite--\r\n".toByteArray(Charsets.US_ASCII)
                val wav = AudioConsultaPcm.wav(amostras)
                try {
                    conexao.setRequestProperty("Content-Type", "multipart/form-data; boundary=$limite")
                    conexao.setFixedLengthStreamingMode(inicio.size + wav.size + fim.size)
                    conexao.outputStream.use { saida ->
                        saida.write(inicio)
                        saida.write(wav)
                        saida.write(fim)
                    }
                } finally { wav.fill(0) }
                if (conexao.responseCode != 200) throw IOException()
                extrairTranscricao(lerJson(conexao))
            }
        } catch (_: Exception) {
            ConsultaVozDisponibilidade.registrarFalha(context)
            throw IOException()
        }
    }

    private fun habilitada(context: Context): Boolean =
        BuildConfig.CONSULTA_VOZ && ConsentActivity.jaAceitou(context)

    private fun chave(context: Context): String = if (habilitada(context)) {
        runCatching { CredentialStore(context).obterChaveGroq() }.getOrDefault("")
            .takeIf(formatoChave::matches).orEmpty()
    } else ""

    private inline fun <T> consultar(chave: String, rota: String, leituraMs: Int = 7_000,
                                     executar: (HttpsURLConnection) -> T): T {
        val conexao = URL(BASE + rota).openConnection() as HttpsURLConnection
        return try {
            conexao.instanceFollowRedirects = false
            conexao.connectTimeout = 5_000
            conexao.readTimeout = leituraMs
            conexao.useCaches = false
            conexao.setRequestProperty("Authorization", "Bearer $chave")
            conexao.setRequestProperty("Accept", "application/json")
            executar(conexao)
        } finally { conexao.disconnect() }
    }

    private fun lerJson(conexao: HttpsURLConnection): JSONObject {
        val saida = ByteArrayOutputStream()
        conexao.inputStream.use { entrada ->
            val bloco = ByteArray(4096)
            while (true) {
                val tamanho = entrada.read(bloco)
                if (tamanho < 0) break
                if (saida.size() + tamanho > LIMITE_JSON) throw IOException()
                saida.write(bloco, 0, tamanho)
            }
        }
        return try { JSONObject(saida.toString("UTF-8")) } catch (_: JSONException) { throw IOException() }
    }

    internal fun modeloDisponivel(status: Int, resposta: JSONObject): Boolean =
        status == 200 && resposta.opt("id") == MODELO && !resposta.has("error")

    /** Mesmos limiares de silêncio da transcrição do site. */
    internal fun extrairTranscricao(resposta: JSONObject): String {
        val texto = resposta.opt("text") as? String ?: throw IOException()
        val segmentos = resposta.optJSONArray("segments") ?: return texto.trim()
        if (segmentos.length() == 0) return texto.trim()
        return buildString {
            for (i in 0 until segmentos.length()) {
                val segmento = segmentos.optJSONObject(i) ?: throw IOException()
                val silencio = segmento.optDouble("no_speech_prob", 0.0)
                val confianca = segmento.optDouble("avg_logprob", 0.0)
                if (silencio >= 0.8 || (silencio > 0.5 && confianca < -1)) continue
                append(segmento.opt("text") as? String ?: throw IOException())
            }
        }.trim()
    }
}
