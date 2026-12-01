package com.radioterapia.ai.sync

import android.content.Context
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Compatibilidade com trabalhos persistidos antes da retirada da integração.
 *
 * O WorkManager guarda o nome desta classe no banco. Mantê-la como tarefa
 * vazia permite encerrar uma fila legada mesmo se ela acordar antes da primeira
 * abertura da versão nova. Não lê arquivos, acessa rede nem publica notificação.
 */
class ReceberSmbWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        cancelarLegado(WorkManager.getInstance(applicationContext))
        return Result.success()
    }

    companion object {
        internal const val TRABALHO_LEGADO = "photoid_receber_smb_periodico"

        internal fun cancelarLegado(wm: WorkManager) {
            wm.cancelUniqueWork(TRABALHO_LEGADO)
        }
    }
}
