package com.radioterapia.ai.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import com.radioterapia.ai.BuildConfig
import com.radioterapia.ai.consent.ConsentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** Um ping por vez e resultado recente somente para a rede que respondeu. */
internal object ConsultaVozDisponibilidade {
    private data class Estado(val rede: Network, val ok: Boolean, val verificadoEm: Long)

    private val trava = Mutex()
    private val geracao = AtomicLong()
    @Volatile private var estado: Estado? = null

    fun disponivelRecentemente(context: Context): Boolean {
        if (!BuildConfig.CONSULTA_VOZ) return false
        val atual = estado ?: return false
        return atual.ok && atual.rede == redeAtiva(context) &&
            SystemClock.elapsedRealtime() - atual.verificadoEm < 75_000
    }

    suspend fun verificar(context: Context, forcar: Boolean = false): Boolean {
        if (!BuildConfig.CONSULTA_VOZ || !ConsentActivity.jaAceitou(context)) return false
        return trava.withLock {
            val rede = redeAtiva(context) ?: return@withLock false
            val atual = estado
            if (!forcar && atual != null && atual.rede == rede &&
                SystemClock.elapsedRealtime() - atual.verificadoEm < (if (atual.ok) 50_000 else 60_000)) {
                return@withLock atual.ok
            }
            val versao = geracao.get()
            val ok = withContext(Dispatchers.IO) { ConsultaVozRemota.pingar(context.applicationContext) }
            synchronized(geracao) {
                if (versao != geracao.get() || rede != redeAtiva(context)) return@synchronized false
                estado = Estado(rede, ok, SystemClock.elapsedRealtime())
                ok
            }
        }
    }

    fun invalidar() = synchronized(geracao) {
        geracao.incrementAndGet()
        estado = null
    }

    fun registrarFalha(context: Context) = synchronized(geracao) {
        geracao.incrementAndGet()
        estado = redeAtiva(context)?.let { Estado(it, false, SystemClock.elapsedRealtime()) }
    }

    private fun redeAtiva(context: Context): Network? =
        context.getSystemService(ConnectivityManager::class.java)?.activeNetwork
}
