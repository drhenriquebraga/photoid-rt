package com.radioterapia.ai.sync

import android.content.Context
import android.util.AtomicFile
import com.radioterapia.ai.BuildConfig
import com.radioterapia.ai.consent.ConsentActivity
import com.radioterapia.ai.csv.BasePacientesInstitucional
import com.radioterapia.ai.sync.destino.DestinoSmb
import com.radioterapia.ai.treatment.ProtocoloSpeech
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock

/** Só a confirmação da consulta chama esta operação. Ela não participa do backup geral. */
internal class PublicarConsultaVoz(private val context: Context) {
    data class Sessao(val nome: String, val prontuario: String, val dia: String, val id: String)

    enum class Resultado { PUBLICADA, CONFLITO, SEM_DESTINO, SEM_TEXTO, FALHA, CANCELADA }

    fun perfis(sessao: Sessao): List<PerfilSync> {
        if (!sessaoValida(sessao) || !permitida()) return emptyList()
        return try {
            val vinculo = lerVinculo(sessao)
            val chave = chaveSessao(sessao)
            if (vinculo != null && vinculo.sessao != chave) return emptyList()
            val cadastroComum = BasePacientesInstitucional.paraConsulta(context)
                ?.buscarParaRoteamento(sessao.prontuario) != null
            perfisAtivos(PerfilStore(context)).filter { perfil ->
                (vinculo == null || vinculo.destino == chaveDestino(perfil)) &&
                    (!cadastroComum || BasePacientesInstitucional.paraPerfil(context, perfil) != null)
            }
        } catch (_: IOException) {
            emptyList()
        }
    }

    fun publicar(sessao: Sessao, perfil: PerfilSync, textoConfirmado: String,
                 continuar: () -> Boolean = { true }): Resultado {
        if (!sessaoValida(sessao)) return Resultado.CONFLITO
        if (textoConfirmado.isBlank() || textoConfirmado.length > MAX_TEXTO) return Resultado.SEM_TEXTO
        val bytes = textoConfirmado.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXTO) return Resultado.SEM_TEXTO
        if (!TRAVA.tryLock()) return Resultado.FALHA
        try {
            if (!continuar()) return Resultado.CANCELADA
            if (!permitida()) return Resultado.SEM_DESTINO
            val store = PerfilStore(context)
            val atual = perfisAtivos(store).firstOrNull { it.semEstado() == perfil.semEstado() }
                ?: return Resultado.SEM_DESTINO
            val base = BasePacientesInstitucional.paraPerfil(context, atual)
            val institucional = base?.buscarParaRoteamento(sessao.prontuario)
            if (base == null && BasePacientesInstitucional.paraConsulta(context)
                    ?.buscarParaRoteamento(sessao.prontuario) != null) return Resultado.SEM_DESTINO
            if (institucional != null && (institucional.prontuario != sessao.prontuario ||
                    !PastaPacienteSmb.nomesEquivalentes(institucional.nome, sessao.nome))) {
                return Resultado.CONFLITO
            }

            val escolha = Vinculo(chaveSessao(sessao), chaveDestino(atual), null)
            val vinculo = lerVinculo(sessao) ?: escolha.also { gravarVinculo(sessao, it) }
            if (vinculo.sessao != escolha.sessao || vinculo.destino != escolha.destino) return Resultado.CONFLITO

            val hash = hash(bytes)
            val destino = DestinoSmb(atual, store.senha(atual.id))
            try {
                val publicado = destino.publicarTranscricao(sessao.nome, sessao.prontuario, sessao.dia, sessao.id,
                    bytes, hash, vinculo.ultimoHash, institucional?.pasta) {
                    continuar() && permitida() && store.obter(atual.id)?.semEstado() == atual.semEstado()
                }
                if (!publicado) return Resultado.CONFLITO
                if (vinculo.ultimoHash != hash) gravarVinculo(sessao, vinculo.copy(ultimoHash = hash))
                return Resultado.PUBLICADA
            } finally {
                destino.fechar()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: InterruptedIOException) {
            return Resultado.CANCELADA
        } catch (_: Exception) {
            return Resultado.FALHA
        } finally {
            TRAVA.unlock()
        }
    }

    private data class Vinculo(val sessao: String, val destino: String, val ultimoHash: String?)

    private fun permitida(): Boolean =
        BuildConfig.CONSULTA_VOZ && SyncConfig(context).ativo && ConsentActivity.jaAceitou(context)

    private fun perfisAtivos(store: PerfilStore): List<PerfilSync> =
        store.listar().filter { it.ativo && it.utilizavel() && it.usaIntegracaoSpeech() }

    private fun arquivo(sessao: Sessao): AtomicFile =
        AtomicFile(File(File(context.noBackupFilesDir, "voz-publicacoes"), "${sessao.id}.txt"))

    private fun lerVinculo(sessao: Sessao): Vinculo? = synchronized(TRAVA_VINCULO) {
        val arquivo = arquivo(sessao)
        val campos = try {
            arquivo.openRead().use { entrada ->
                val dados = ByteArray(195)
                var total = 0
                while (total < dados.size) {
                    val lidos = entrada.read(dados, total, dados.size - total)
                    if (lidos < 0) break
                    total += lidos
                }
                if (entrada.read() != -1) throw IOException()
                String(dados, 0, total, Charsets.US_ASCII).split('\n')
            }
        } catch (e: FileNotFoundException) {
            if (arquivo.baseFile.exists()) throw e
            return@synchronized null
        }
        if (campos.size != 3 || !HASH.matches(campos[0]) || !HASH.matches(campos[1]) ||
            campos[2].isNotEmpty() && !HASH.matches(campos[2])) throw IOException()
        Vinculo(campos[0], campos[1], campos[2].takeIf(String::isNotEmpty))
    }

    private fun gravarVinculo(sessao: Sessao, vinculo: Vinculo) = synchronized(TRAVA_VINCULO) {
        val arquivo = arquivo(sessao)
        val saida = arquivo.startWrite()
        try {
            saida.write(listOf(vinculo.sessao, vinculo.destino, vinculo.ultimoHash.orEmpty())
                .joinToString("\n").toByteArray(Charsets.US_ASCII))
            arquivo.finishWrite(saida)
        } catch (e: Exception) {
            arquivo.failWrite(saida)
            throw e
        }
    }

    private fun chaveSessao(sessao: Sessao): String = hash(listOf(sessao.id, sessao.dia,
        PastaPacienteSmb.chaveNome(sessao.nome), sessao.prontuario).joinToString("\u0000").toByteArray())

    private fun chaveDestino(perfil: PerfilSync): String = hash(listOf(perfil.id, perfil.host, perfil.share,
        perfil.caminhoRemoto, perfil.protocolo, perfil.portaEfetiva().toString(), perfil.usuario, perfil.dominio)
        .joinToString("\u0000").toByteArray())

    companion object {
        internal const val MAX_TEXTO = 4 * 1024 * 1024
        private val HASH = Regex("[0-9a-f]{64}")
        private val TRAVA = ReentrantLock()
        private val TRAVA_VINCULO = Any()

        internal fun sessaoValida(sessao: Sessao): Boolean =
            sessao.id == sessao.id.lowercase(Locale.ROOT) && sessao.prontuario == sessao.prontuario.trim() &&
                ProtocoloSpeech.pastasDaPublicacao(sessao.dia, sessao.id) != null &&
                PastaPacienteSmb.resolver(sessao.nome, sessao.prontuario, emptyList()) == PastaPacienteSmb.Resultado.Ausente

        internal fun hash(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        internal fun decidirEnvio(remoto: String?, ultimoConfirmado: String?, confirmado: String): Decisao = when {
            remoto == confirmado -> Decisao.JA_PUBLICADA
            remoto == null || remoto == ultimoConfirmado -> Decisao.ESCREVER
            else -> Decisao.CONFLITO
        }
    }

    internal enum class Decisao { JA_PUBLICADA, ESCREVER, CONFLITO }
}
