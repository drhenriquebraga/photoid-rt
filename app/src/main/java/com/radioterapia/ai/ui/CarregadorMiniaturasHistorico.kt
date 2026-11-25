package com.radioterapia.ai.ui

import android.graphics.Bitmap
import android.util.LruCache
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.util.ImagemUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** Miniaturas descartáveis em memória; nenhum original ou cadastro é regravado. */
internal class CarregadorMiniaturasHistorico(private val fonte: FonteCartoesHistorico) {
    data class Resultado(val detalhes: DetalhesCartaoHistorico, val bitmap: Bitmap?)

    private data class Chave(val caminho: String, val modificado: Long, val bytes: Long)
    private val cache = object : LruCache<Chave, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Chave, value: Bitmap): Int = value.allocationByteCount
        // Um bitmap expulso ainda pode estar visível em outro holder: não reciclar.
    }
    private val limite = Semaphore(2)
    private val solicitacoes = AtomicInteger()
    private val decodificacoes = AtomicInteger()
    private val acertosCache = AtomicInteger()
    private val emAndamento = AtomicInteger()
    private val maxSimultaneas = AtomicInteger()

    suspend fun carregar(paciente: PatientCache.DadosPaciente): Resultado = withContext(Dispatchers.IO) {
        limite.withPermit {
            solicitacoes.incrementAndGet()
            val atuais = emAndamento.incrementAndGet()
            maxSimultaneas.updateAndGet { maxOf(it, atuais) }
            try {
                currentCoroutineContext().ensureActive()
                val detalhes = fonte.carregar(paciente)
                currentCoroutineContext().ensureActive()
                val foto = detalhes.foto?.takeIf { it.isFile }
                    ?: return@withPermit Resultado(detalhes, null)
                val chave = Chave(foto.absolutePath, foto.lastModified(), foto.length())
                val guardada = cache.get(chave)?.takeUnless { it.isRecycled }
                if (guardada != null) {
                    acertosCache.incrementAndGet()
                    return@withPermit Resultado(detalhes, guardada)
                }
                currentCoroutineContext().ensureActive()
                decodificacoes.incrementAndGet()
                val bitmap = ImagemUtils.decodificarComExif(foto, 320)
                currentCoroutineContext().ensureActive()
                if (bitmap != null) cache.put(chave, bitmap)
                Resultado(detalhes, bitmap)
            } finally { emAndamento.decrementAndGet() }
        }
    }

    fun limpar() = cache.evictAll()

    /** Contadores agregados para diagnóstico, sem caminhos ou identificação. */
    fun diagnostico(): Map<String, Int> = mapOf(
        "solicitacoes" to solicitacoes.get(),
        "decodificacoes" to decodificacoes.get(),
        "acertosCache" to acertosCache.get(),
        "emAndamento" to emAndamento.get(),
        "maxSimultaneas" to maxSimultaneas.get()
    )
}
