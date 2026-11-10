package com.radioterapia.ai.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.radioterapia.ai.consent.ConsentActivity
import com.radioterapia.ai.csv.BasePacientesInstitucional
import java.util.concurrent.TimeUnit

/** A recepção periódica tem fila própria, independente dos gatilhos de captura. */
class ReceberSmbWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val contexto = applicationContext
        val cfg = SyncConfig(contexto)
        if (!cfg.ativo || !ConsentActivity.jaAceitou(contexto)) return Result.success()
        val perfis = PerfilStore(contexto).listar()
            .filter { it.ativo && it.utilizavel() && it.usaIntegracaoSpeech() }
        if (perfis.isEmpty()) return Result.success()

        try { setForegroundAsync(getForegroundInfo()).get() }
        catch (_: Exception) { /* O Android pode recusar serviço em primeiro plano. */ }

        fun continuar(): Boolean = !isStopped && cfg.ativo
        return try {
            val base = BasePacientesInstitucional.atualizar(contexto, ::continuar)
            val recepcao = ReceberSpeech(contexto)
            var pendente = base == BasePacientesInstitucional.Resultado.FALHA
            for (perfil in perfis) {
                if (!continuar()) return Result.success()
                val resumo = recepcao.sincronizar(perfil, continuar = ::continuar)
                pendente = pendente || (!resumo.semEspaco && (resumo.incompleto || resumo.falhas > 0))
            }
            if (pendente && continuar() && runAttemptCount < 3) Result.retry() else Result.success()
        } catch (_: Exception) {
            if (continuar() && runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    override fun getForegroundInfo() = SyncWorker.notificacao(applicationContext, ID_NOTIFICACAO)

    companion object {
        private const val TRABALHO = "photoid_receber_smb_periodico"
        private const val ID_NOTIFICACAO = 4208

        internal fun reprogramar(cfg: SyncConfig, wm: WorkManager) {
            if (!cfg.ativo) {
                wm.cancelUniqueWork(TRABALHO)
                return
            }
            val restricoes = Constraints.Builder()
                .setRequiredNetworkType(
                    if (cfg.somenteRedeNaoTarifada) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val pedido = PeriodicWorkRequestBuilder<ReceberSmbWorker>(
                cfg.intervaloMinutos.toLong(), TimeUnit.MINUTES
            ).setConstraints(restricoes)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(TRABALHO, ExistingPeriodicWorkPolicy.UPDATE, pedido)
        }
    }
}
