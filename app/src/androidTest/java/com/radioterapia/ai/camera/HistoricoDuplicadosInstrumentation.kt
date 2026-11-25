package com.radioterapia.ai.camera

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.os.SystemClock
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.R
import com.radioterapia.ai.SimulationHomeActivity
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.treatment.TreatmentActivity
import com.radioterapia.ai.ui.HistoricoActivity
import com.radioterapia.ai.ui.HistoricoAdapter
import com.radioterapia.ai.util.StorageLocal
import java.io.File

/** Opens both real history entry points with a duplicated synthetic v2 cache. */
object HistoricoDuplicadosInstrumentation {
    fun verificar(runner: Instrumentation): String {
        check(Process.myUid() / 100000 >= 10) { "Requires isolated Android test user" }
        val context = runner.targetContext
        val config = AppConfig(context)
        check(!SyncConfig(context).ativo && config.obterDestinosAtivos().none { it.valido() })
        check(PatientCache(context).totalPacientes() == 0) { "Refuses existing patients" }
        val cache = File(context.filesDir, "pacientes_cache.json")
        val cacheBefore = cache.takeIf { it.exists() }?.readBytes()
        val backup = File(context.filesDir, "pacientes_cache.v2.bak")
        check(!backup.exists()) { "Refuses existing migration backup" }
        val root = File(context.filesDir, "history-synthetic-fixture")
        check(!root.exists())
        val previousRoot = config.pastaBaseCustom
        val previousUpdates = config.procurarAtualizacao
        val previousAllFiles = config.allFilesSolicitado
        val activities = mutableListOf<Activity>()
        try {
            config.pastaBaseCustom = root.absolutePath
            config.procurarAtualizacao = false
            config.allFilesSolicitado = true
            val original = """{
              "__schema__":{"versao":2},
              "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":2,"ultima_simulacao":1794470400000},
              "PESSOA EXEMPLO":{"prontuario":"DEMO-100","nascimento":"","simulacoes":1},
              "PESSOA EXEMPLO | DEMO200":{"prontuario":"DEMO-200","nascimento":"03/04/1990","simulacoes":1}
            }"""
            cache.writeText(original)
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            for ((folder, photo) in listOf(
                "PESSOA EXEMPLO - DEMO-100" to "P_E_ROST_12_NOV_2026_10_00_00_1.jpg",
                "PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1" to "P_E_ROST_NS1_12_NOV_2026_11_00_00_1.jpg",
                "PESSOA EXEMPLO - DEMO-200" to "P_E_ROST_12_NOV_2026_12_00_00_1.jpg"
            )) {
                val directory = File(StorageLocal.photos(context), folder).apply { check(mkdirs()) }
                File(directory, photo).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            }
            bitmap.recycle()
            val photoBytes = root.walkTopDown().filter { it.isFile && it.extension == "jpg" }
                .associateWith { it.readBytes() }
            var screens = 0
            repeat(2) { round ->
                for ((homeClass, button) in listOf(
                    SimulationHomeActivity::class.java to R.id.btnHistory,
                    TreatmentActivity::class.java to R.id.btnHistoricoTreat
                )) {
                    val home = runner.startActivitySync(Intent(context, homeClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    activities += home
                    val monitor = runner.addMonitor(HistoricoActivity::class.java.name, null, false)
                    val history = try {
                        runner.runOnMainSync { home.findViewById<android.view.View>(button).performClick() }
                        runner.waitForMonitorWithTimeout(monitor, 10000) as? HistoricoActivity
                            ?: error("History did not open from ${homeClass.simpleName}")
                    } finally { runner.removeMonitor(monitor) }
                    activities += history
                    runner.waitForIdleSync()
                    // Idle callbacks can run while a system dialog covers the
                    // activity or before its first frame reaches the display.
                    val deadline = SystemClock.uptimeMillis() + 15000
                    var visible = false
                    while (!visible && SystemClock.uptimeMillis() < deadline) {
                        runner.runOnMainSync {
                            visible = history.hasWindowFocus() &&
                                history.findViewById<RecyclerView>(R.id.recyclerHistorico).childCount == 2
                        }
                        if (!visible) SystemClock.sleep(100)
                    }
                    check(visible) { "History window did not become visible; check emulator/system dialogs" }
                    runner.uiAutomation.waitForIdle(250, 5000)
                    runner.runOnMainSync {
                        val recycler = history.findViewById<RecyclerView>(R.id.recyclerHistorico)
                        val adapter = recycler.adapter as HistoricoAdapter
                        val patients = adapter.itensVisiveis()
                        check(patients.size == 2) { "History duplicates after opening ${homeClass.simpleName}: ${patients.size}" }
                        check(patients.associate { it.prontuario to it.nascimento } == mapOf(
                            "DEMO-100" to "01/02/1980", "DEMO-200" to "03/04/1990"))
                        check(patients.single { it.prontuario == "DEMO-100" }.simulacoes == 2)
                        for (position in patients.indices) {
                            val row = recycler.findViewHolderForAdapterPosition(position)?.itemView
                                ?: error("History card $position not visible")
                            check(row.findViewById<TextView>(R.id.txtRecord).text.contains(
                                if (patients[position].prontuario == "DEMO-100") "1980" else "1990"))
                        }
                    }
                    val evidence = File(context.filesDir, "history-evidence").apply { mkdirs() }
                    runner.uiAutomation.takeScreenshot()?.let { screenshot ->
                        File(evidence, "${round}-${homeClass.simpleName}.png").outputStream().use {
                            check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                        screenshot.recycle()
                    }
                    runner.runOnMainSync { history.finish(); home.finish() }
                    runner.waitForIdleSync()
                    screens++
                }
            }
            check(backup.readText() == original) { "Pre-repair backup does not match original cache" }
            check(PatientCache(context).totalPacientes() == 2)
            check(root.walkTopDown().count { it.isFile && it.extension == "jpg" } == 3)
            check(photoBytes.all { (file, bytes) -> file.readBytes().contentEquals(bytes) })
            return "$screens real history openings: duplicate repaired, birth dates visible, homonyms separate, reirradiation count preserved, original backup and all photos intact."
        } finally {
            runner.runOnMainSync { activities.forEach { if (!it.isDestroyed) it.finish() } }
            runner.waitForIdleSync()
            config.pastaBaseCustom = previousRoot
            config.procurarAtualizacao = previousUpdates
            config.allFilesSolicitado = previousAllFiles
            if (cacheBefore != null) cache.writeBytes(cacheBefore) else cache.delete()
            backup.delete()
            if (root.parentFile == context.filesDir && root.name == "history-synthetic-fixture") root.deleteRecursively()
        }
    }
}
