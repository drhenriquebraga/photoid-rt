package com.radioterapia.ai.camera

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Process
import android.os.SystemClock
import android.widget.EditText
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.R
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.sync.PerfilStore
import com.radioterapia.ai.sync.PerfilSync
import com.radioterapia.ai.sync.ReceberSmbWorker
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.sync.SyncWorker
import com.radioterapia.ai.ui.SyncPerfilActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Upgrade regression with a legacy profile and persisted jobs, in an empty test user only. */
internal class RetiradaMicrofoneInstrumentation(private val runner: Instrumentation) {
    private val context get() = runner.targetContext
    private var screen: Activity? = null

    fun run(): String {
        check(Process.myUid() / 100000 >= 10) { "Requires an isolated secondary Android user" }
        val config = AppConfig(context)
        val store = PerfilStore(context)
        check(!SyncConfig(context).ativo && store.listar().isEmpty()) { "Refuses existing sync configuration" }
        check(config.obterDestinosAtivos().none { it.valido() } && config.pastaFotosUri.isBlank())
        check(PatientCache(context).totalPacientes() == 0) { "Refuses existing patients" }
        val file = File(context.filesDir, "sync/perfis.json")
        val backup = File(context.filesDir, "sync/perfis.bak.json")
        val before = file.takeIf { it.exists() }?.readBytes()
        val backupBefore = backup.takeIf { it.exists() }?.readBytes()
        val updatesBefore = config.procurarAtualizacao
        val legacyName = "photoid_receber_smb_periodico"
        val wm = WorkManager.getInstance(context)
        check(wm.getWorkInfosForUniqueWork(legacyName).get(10, TimeUnit.SECONDS).none { !it.state.isFinished })
        val pending = PeriodicWorkRequestBuilder<ReceberSmbWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(1, TimeUnit.DAYS).build()
        val oldProfile = PerfilSync(id = "retirement-test", nome = "Destino de teste", ativo = false,
            host = "192.0.2.1", share = "TESTE", protocolo = "SMB3", caminhoRemoto = "FOTOS")
        var orphanId: java.util.UUID? = null
        try {
            config.procurarAtualizacao = false
            val removedStrings = listOf("sync_f_speech", "sync_speech_note", "speech_open",
                "patient_new_voice_consultation", "voice_settings_title", "voice_settings_open")
            for (name in removedStrings) check(context.resources.getIdentifier(name, "string", context.packageName) == 0) {
                "Retired UI string still packaged: $name"
            }
            val removedClasses = listOf("voice.ConsultaVozRemota", "voice.ConsultaVozDisponibilidade",
                "sync.ReceberSpeech", "sync.PublicarConsultaVoz", "treatment.ConsultaSpeech",
                "csv.BasePacientesInstitucional")
            for (name in removedClasses) {
                val present = try { Class.forName("com.radioterapia.ai.$name", false, context.classLoader); true }
                    catch (_: ClassNotFoundException) { false }
                check(!present) { "Retired implementation still packaged: $name" }
            }
            @Suppress("DEPRECATION")
            val permissions = context.packageManager.getPackageInfo(context.packageName,
                PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
            check("android.permission.RECORD_AUDIO" !in permissions)

            // This is the JSON an installed older version could already have saved.
            file.parentFile!!.mkdirs()
            file.writeText(JSONObject().put("versao", 1).put("perfis", JSONArray().put(
                oldProfile.paraJson().put("integracaoSpeech", true))).toString())
            check(store.obter(oldProfile.id) == oldProfile) { "Legacy flag changed ordinary SMB settings" }
            wm.enqueueUniquePeriodicWork(legacyName, ExistingPeriodicWorkPolicy.REPLACE, pending)
                .result.get(10, TimeUnit.SECONDS)
            check(wm.getWorkInfoById(pending.id).get(10, TimeUnit.SECONDS)?.state == WorkInfo.State.ENQUEUED)

            val activity = runner.startActivitySync(Intent(context, SyncPerfilActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(SyncPerfilActivity.EXTRA_ID, oldProfile.id))
            screen = activity
            await("Destination editor did not become visible") { onMain { activity.hasWindowFocus() } }
            onMain {
                check(activity.findViewById<EditText>(R.id.edtSyncHost).text.toString() == oldProfile.host)
                check(activity.findViewById<EditText>(R.id.edtSyncShare).text.toString() == oldProfile.share)
            }
            screenshot("sync-profile-without-microphone.png")
            onMain { activity.findViewById<android.view.View>(R.id.btnSyncSalvar).performClick() }
            runner.waitForIdleSync()
            check(store.obter(oldProfile.id) == oldProfile) { "Saving changed ordinary destination settings" }
            check(!JSONObject(file.readText()).getJSONArray("perfis").getJSONObject(0).has("integracaoSpeech"))
            await("Legacy periodic job was not cancelled on saving") {
                wm.getWorkInfoById(pending.id).get(10, TimeUnit.SECONDS)?.state == WorkInfo.State.CANCELLED
            }
            check(!SyncConfig(context).ativo) { "Saving enabled synchronization" }

            // The old class name can also be awakened before the app is opened.
            val orphan = OneTimeWorkRequestBuilder<ReceberSmbWorker>().build()
            orphanId = orphan.id
            wm.enqueue(orphan).result.get(10, TimeUnit.SECONDS)
            await("Retired worker did not finish successfully") {
                wm.getWorkInfoById(orphan.id).get(10, TimeUnit.SECONDS)?.state == WorkInfo.State.SUCCEEDED
            }
            SyncWorker.reprogramar(context)
            check(!store.jsonParaTransferencia().orEmpty().contains("integracaoSpeech"))
            return "Legacy profile preserved without integration flag; destination editor saves; " +
                "legacy periodic job cancelled; orphan worker finishes without network; retired UI/classes/audio permission absent."
        } finally {
            try {
                onMain { screen?.takeIf { !it.isDestroyed }?.finish() }
                runner.waitForIdleSync()
                try { wm.cancelUniqueWork(legacyName).result.get(10, TimeUnit.SECONDS) }
                finally { orphanId?.let { wm.cancelWorkById(it).result.get(10, TimeUnit.SECONDS) } }
            } finally {
                try {
                    if (before == null) file.delete() else file.writeBytes(before)
                    if (backupBefore == null) backup.delete() else backup.writeBytes(backupBefore)
                    com.radioterapia.ai.security.CredentialStore(context).limparSenhaPerfil(oldProfile.id)
                } finally { config.procurarAtualizacao = updatesBefore }
            }
        }
    }

    private fun screenshot(name: String) {
        val bitmap = runner.uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        val folder = File(context.filesDir, "retired-microphone-evidence").apply { mkdirs() }
        try { File(folder, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }

    private fun <T> onMain(block: () -> T): T {
        var value: T? = null
        var error: Throwable? = null
        runner.runOnMainSync { try { value = block() } catch (e: Throwable) { error = e } }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun await(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(50)
        }
        error(message)
    }
}
