package com.radioterapia.ai.camera

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.sync.PerfilStore
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.treatment.PatientViewerActivity
import com.radioterapia.ai.ui.HistoricoActivity
import com.radioterapia.ai.ui.HistoricoAdapter
import com.radioterapia.ai.util.NomeArquivo
import com.radioterapia.ai.util.StorageLocal
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Opt-in, device-level regression, restricted to an empty secondary Android user.
 * All 600 patients and images are invented. No server, gallery or real patient is used.
 * Resource IDs and new diagnostic APIs are resolved at runtime, allowing the same
 * test APK to benchmark the previous app before failing the new pagination contract.
 */
internal class HistoricoPerformanceInstrumentation(private val runner: Instrumentation) {
    private val context = runner.targetContext
    private val config = AppConfig(context)
    private val activities = mutableListOf<Activity>()
    private val evidence = File(context.filesDir, "history-performance-evidence")
    private val report = JSONObject()
    private val total = 600
    private val inTreatment = 40

    fun run(): String {
        check(Process.myUid() / 100000 >= 10) { "Requires isolated Android test user >= 10" }
        check(!SyncConfig(context).ativo && config.obterDestinosAtivos().none { it.valido() }) {
            "Refuses active synchronization or configured SMB destinations"
        }
        check(config.pastaFotosUri.isBlank()) { "Refuses SAF configuration" }
        check(PerfilStore(context).listar().isEmpty()) { "Refuses configured sync profiles" }
        check(PatientCache(context).totalPacientes() == 0) { "Refuses existing patients" }
        val root = File(context.filesDir, "history-performance-synthetic")
        check(!root.exists()) { "Refuses existing fixture" }
        val cache = File(context.filesDir, "pacientes_cache.json")
        val cacheBefore = cache.takeIf { it.exists() }?.readBytes()
        val migrationBackup = File(context.filesDir, "pacientes_cache.v2.bak")
        check(!migrationBackup.exists()) { "Refuses existing migration backup" }
        val configPrefs = context.getSharedPreferences("config_radioterapia", Context.MODE_PRIVATE)
        val treatmentPrefs = context.getSharedPreferences("treatment_list", Context.MODE_PRIVATE)
        val configBefore = snapshot(configPrefs)
        val treatmentBefore = snapshot(treatmentPrefs)
        try {
            config.pastaBaseCustom = root.absolutePath
            config.procurarAtualizacao = false
            config.allFilesSolicitado = true
            config.ordemHistorico = "recente"
            config.ordemHistoricoAsc = false
            createFixture(cache, treatmentPrefs)
            check(PatientCache(context).totalPacientes() == total)
            report.put("patients", total).put("treatment_patients", inTreatment)
                .put("source_photo_width", 1600).put("source_photo_height", 1200)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)

            // Both modes are measured before any new-feature assertion, including
            // on the old APK where 600/40 rows prove the negative control.
            val history = measureOpening("history", "modo_historico_trat")
            close(history)
            val treatment = measureOpening("treatment", "modo_tratamento")
            close(treatment)
            saveReport("opening_measured")
            check(report.getJSONObject("history").getInt("initial_item_count") == 20) {
                "History must expose 20 initial cards; baseline metrics saved at ${evidence.absolutePath}"
            }
            check(report.getJSONObject("treatment").getInt("initial_item_count") == 20) {
                "Treatment must expose 20 initial cards"
            }

            val historyChecks = open("modo_historico_trat")
            verifyHistory(historyChecks)
            val recreatedHistory = verifyRecreationAndReturn(historyChecks)
            close(recreatedHistory)
            val treatmentChecks = open("modo_tratamento")
            verifyTreatment(treatmentChecks)
            close(treatmentChecks)
            check(PatientCache(context).totalPacientes() == total)
            check(root.walkTopDown().count { it.isFile && it.extension == "jpg" } == total)
            saveReport("passed")
            return "600 synthetic patients / 40 in treatment: 20-card paging, full-history search and selection, " +
                "three metadata lines, latest simulation, distinct homonym photos, placeholder and thumbnail cache verified. " +
                "Metrics: ${evidence.absolutePath}/metrics.json"
        } catch (error: Throwable) {
            report.put("failure", error.message.orEmpty())
            saveReport("failed")
            throw error
        } finally {
            val pending = mutableListOf<Job>()
            onMain {
                activities.forEach { activity ->
                    activity.javaClass.declaredFields.filter {
                        it.name == "cargaLista" || it.name == "leituraFotos"
                    }.forEach { field ->
                        field.isAccessible = true
                        (field.get(activity) as? Job)?.let { pending += it }
                    }
                    if (!activity.isDestroyed) activity.finish()
                }
            }
            runner.waitForIdleSync()
            // Cancellation can finish a blocking local scan after onDestroy.
            // Join it before restoring cache bytes or removing fixture files.
            runBlocking { withTimeout(20_000) { pending.forEach { it.join() } } }
            restore(configPrefs, configBefore)
            restore(treatmentPrefs, treatmentBefore)
            if (cacheBefore == null) cache.delete() else cache.writeBytes(cacheBefore)
            // Only this synthetic fixture is recursively deleted. Evidence stays
            // in private app storage for adb run-as retrieval by the coordinator.
            if (root.canonicalFile.parentFile == context.filesDir.canonicalFile &&
                root.name == "history-performance-synthetic") root.deleteRecursively()
        }
    }

    private fun createFixture(cache: File, treatmentPrefs: SharedPreferences) {
        val colors = listOf(Color.rgb(55, 125, 210), Color.CYAN, Color.MAGENTA)
        val images = colors.map { color ->
            val bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            val bytes = ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it))
                it.toByteArray()
            }
            bitmap.recycle()
            bytes
        }
        val json = JSONObject().put("__schema__", JSONObject().put("versao", 3))
        val treatmentNames = linkedSetOf<String>()
        val photos = StorageLocal.photos(context)
        repeat(total) { index ->
            val name = name(index)
            val record = record(index)
            val number = if (index == total - 1) 2 else 1
            val time = 1795510800000L + index * 60_000L
            val folder = File(photos, StorageLocal.nomePastaPaciente(name, record)).apply { check(mkdirs()) }
            val noFace = index % 13 == 0 && index < total - 2
            val photo = File(folder, NomeArquivo.montar(name,
                if (noFace) NomeArquivo.Tipo.POSICIONAMENTO else NomeArquivo.Tipo.ROSTO,
                number, time, 1, "jpg"))
            val colorIndex = when (index) { total - 2 -> 1; total - 1 -> 2; else -> 0 }
            photo.writeBytes(images[colorIndex])
            photo.setLastModified(time)
            fun timeout(sim: Int, equipment: String, site: String) {
                File(folder, ".timeout_sim$sim.json").writeText(JSONObject()
                    .put("ativo", true).put("medico", "Profissional fictício")
                    .put("sitio", site).put("equipamento", equipment)
                    .put("risco", false).put("precaucao", false).put("alergia", "")
                    .put("fracoes_max", 10).toString())
            }
            if (number == 2) timeout(1, "Trilogy anterior", "Abdome")
            timeout(number, equipment(index), site(index))
            val patient = JSONObject().put("prontuario", record).put("nascimento", "14/03/1980")
                .put("simulacoes", number).put("ultima_simulacao", time)
                .put("equipamento", "Trilogy anterior")
            // Homonyms deliberately have no cached path: folder resolution must
            // use the record, not just the shared name.
            if (!noFace && index < total - 2) patient.put("foto_rosto_path", photo.absolutePath)
            json.put("${StorageLocal.chaveNome(name)} | ${record.replace("-", "")}", patient)
            if (index < inTreatment) treatmentNames += StorageLocal.chaveNome(name)
        }
        cache.writeText(json.toString())
        check(treatmentPrefs.edit().putStringSet("em_tratamento", treatmentNames).commit())
    }

    private fun measureOpening(label: String, mode: String): HistoricoActivity {
        val pulse = MainThreadPulse()
        onMain { pulse.start() }
        val begin = SystemClock.elapsedRealtime()
        val activity = try { open(mode) } finally { onMain { pulse.stop() } }
        val firstRowMs = SystemClock.elapsedRealtime() - begin
        val metric = JSONObject().put("time_to_first_row_ms", firstRowMs)
            .put("max_main_thread_delay_ms", pulse.maxDelay)
            .put("main_thread_pulses", pulse.count)
        onMain {
            val list = recycler(activity)
            val adapter = list.adapter as HistoricoAdapter
            metric.put("initial_item_count", adapter.itemCount)
                .put("all_filtered_count", adapter.itensVisiveis().size)
                .put("visible_view_count", list.childCount)
        }
        awaitReconciliation(activity)
        metric.put("time_to_reconciliation_complete_ms", SystemClock.elapsedRealtime() - begin)
        metric.put("disk_io_in_four_rebinds", measureDiskInRebind(activity))
        report.put(label, metric)
        screenshot("$label-initial.png")
        saveReport("measured_$label")
        return activity
    }

    private fun open(mode: String): HistoricoActivity {
        val activity = runner.startActivitySync(Intent(context, HistoricoActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(mode, true)) as HistoricoActivity
        activities += activity
        await("History window did not become visible; inspect system dialogs") {
            activity.hasWindowFocus() && recycler(activity).childCount > 0 &&
                (recycler(activity).adapter?.itemCount ?: 0) > 0
        }
        return activity
    }

    private fun verifyHistory(activity: HistoricoActivity) {
        val list = recycler(activity)
        onMain {
            val adapter = list.adapter as HistoricoAdapter
            check(adapter.itemCount == 20)
            check(adapter.itensVisiveis().size == total)
            list.smoothScrollToPosition(19)
        }
        await("Scrolling did not reveal the next 20 patients") {
            (list.adapter?.itemCount ?: 0) >= 40
        }
        onMain { check(list.adapter!!.itemCount == 40) { "One page must add exactly 20 cards" } }
        screenshot("history-second-page.png")

        search(activity, record(0), 1)
        await("Latest equipment/site did not load for the patient without a face") {
            rowText(list, 0, "txtEquipSitio") == "${equipment(0)} • ${site(0)}"
        }
        onMain {
            val row = row(list, 0)
            val recordText = row.findViewById<TextView>(id("txtRecord")).text.toString()
            check(recordText.contains(record(0)) && recordText.contains("1980") && recordText.contains(" • "))
            check(row.findViewById<TextView>(id("txtLast")).text.isNotBlank())
            check(row.findViewById<TextView>(id("txtLast")).currentTextColor ==
                row.findViewById<TextView>(id("txtEquipSitio")).currentTextColor)
            val actual = row.findViewById<ImageView>(id("imgPacienteThumb")).drawable
            val expected = activity.getDrawable(id("icon_circle", "drawable"))!!
            check(drawablePixels(actual).contentEquals(drawablePixels(expected))) {
                "Patient without face must show the placeholder, never a recycled patient photo"
            }
        }
        screenshot("history-old-patient-search.png")

        search(activity, "Pessoa Exemplo Homonima", 2)
        await("Homonym thumbnails or latest-simulation metadata are incorrect") {
            val patients = (list.adapter as HistoricoAdapter).itensVisiveis()
            patients.indices.all { position ->
                val index = patients[position].prontuario.takeLast(4).toInt()
                rowText(list, position, "txtEquipSitio") == "${equipment(index)} • ${site(index)}" &&
                    thumbnailHasColor(list, position, if (index == 599) Color.MAGENTA else Color.CYAN)
            }
        }
        // Rapidly reuse holders while jobs are in flight; the final identity must win.
        onMain {
            val edit = activity.findViewById<EditText>(id("edtBuscaPaciente"))
            repeat(6) { edit.setText(if (it % 2 == 0) record(0) else "Pessoa Exemplo Homonima") }
        }
        await("Rapid rebinding displayed another patient's photo") {
            val adapter = list.adapter as HistoricoAdapter
            adapter.itemCount == 2 && adapter.itensVisiveis().indices.all { position ->
                val patient = adapter.itensVisiveis()[position]
                thumbnailHasColor(list, position,
                    if (patient.prontuario == record(599)) Color.MAGENTA else Color.CYAN)
            }
        }
        verifyThumbnailCache(activity)
        screenshot("history-homonyms.png")

        search(activity, "", total)
        onMain {
            val adapter = list.adapter as HistoricoAdapter
            check(adapter.itemCount == 20) { "Clearing search must start at the first page" }
            adapter.entrarModoLote()
            adapter.alternarTodos()
            check(adapter.selecionados().size == total) { "Select all truncated patients after the first page" }
            adapter.sairModoLote()
        }
        report.put("history_functional", "paging/search/metadata/placeholder/homonyms/cache/select_all_passed")
        saveReport("history_verified")
    }

    private fun verifyRecreationAndReturn(activity: HistoricoActivity): HistoricoActivity {
        search(activity, "PESSOA", total)
        val list = recycler(activity)
        onMain { list.smoothScrollToPosition(19) }
        await("Second page unavailable before recreation") { list.adapter!!.itemCount >= 40 }
        onMain {
            list.stopScroll()
            (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(24, 0)
        }
        await("Requested scroll position unavailable") {
            list.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 24
        }
        report.put("before_recreate", onMainValue { historySnapshot(activity) })
        saveReport("before_recreation")
        val monitor = runner.addMonitor(HistoricoActivity::class.java.name, null, false)
        val recreated = try {
            onMain { activity.recreate() }
            runner.waitForMonitorWithTimeout(monitor, 15_000) as? HistoricoActivity
                ?: error("History did not recreate")
        } finally { runner.removeMonitor(monitor) }
        activities += recreated
        await("Recreation lost the filter, loaded page or scroll position",
            details = { report.optJSONObject("after_recreate").toString() }) {
            val newList = recycler(recreated)
            report.put("after_recreate", historySnapshot(recreated))
            recreated.hasWindowFocus() && newList.adapter != null && newList.adapter!!.itemCount >= 40 &&
                recreated.findViewById<EditText>(id("edtBuscaPaciente")).text.toString() == "PESSOA" &&
                (newList.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 24
        }
        screenshot("history-recreated-page.png")
        val viewerMonitor = runner.addMonitor(PatientViewerActivity::class.java.name, null, false)
        val viewer = try {
            onMain { check(row(recycler(recreated), 24).performClick()) }
            runner.waitForMonitorWithTimeout(viewerMonitor, 15_000) as? PatientViewerActivity
                ?: error("Synthetic patient viewer did not open")
        } finally { runner.removeMonitor(viewerMonitor) }
        activities += viewer
        await("Synthetic patient viewer did not become visible") { viewer.hasWindowFocus() }
        close(viewer)
        await("Returning from the patient viewer lost the loaded page or scroll position",
            details = { report.optJSONObject("after_viewer_return").toString() }) {
            val returnedList = recycler(recreated)
            report.put("after_viewer_return", historySnapshot(recreated))
            recreated.hasWindowFocus() && (returnedList.adapter?.itemCount ?: 0) >= 40 &&
                (returnedList.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 24 &&
                recreated.findViewById<EditText>(id("edtBuscaPaciente")).text.toString() == "PESSOA"
        }
        awaitReconciliation(recreated)
        onMain {
            check((recycler(recreated).layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 24)
            check(recycler(recreated).adapter!!.itemCount >= 40)
        }
        screenshot("history-returned-page.png")
        report.put("history_recreation_and_return", "query/page/scroll_preserved")
        return recreated
    }

    private fun verifyTreatment(activity: HistoricoActivity) {
        val list = recycler(activity)
        onMain {
            val adapter = list.adapter as HistoricoAdapter
            check(adapter.itemCount == 20 && adapter.itensVisiveis().size == inTreatment)
            list.smoothScrollToPosition(19)
        }
        await("Treatment scroll did not reveal the second page") { list.adapter!!.itemCount == inTreatment }
        search(activity, record(0), 1)
        await("Treatment card is missing simulation metadata") {
            rowText(list, 0, "txtEquipSitio") == "${equipment(0)} • ${site(0)}"
        }
        search(activity, record(599), 0)
        search(activity, "", inTreatment)
        onMain {
            val adapter = list.adapter as HistoricoAdapter
            adapter.entrarModoLote()
            adapter.alternarTodos()
            check(adapter.selecionados().size == inTreatment)
            adapter.sairModoLote()
        }
        report.put("treatment_functional", "paging/search/isolation/select_all_passed")
    }

    private fun verifyThumbnailCache(activity: HistoricoActivity) {
        val list = recycler(activity)
        await("Thumbnail jobs did not finish") { diagnostics(list.adapter!!)["emAndamento"] == 0 }
        val before = onMainValue { diagnostics(list.adapter!!) }
        onMain {
            val adapter = list.adapter as HistoricoAdapter
            val holder = list.findViewHolderForAdapterPosition(0) as HistoricoAdapter.PacienteVH
            repeat(4) { adapter.onBindViewHolder(holder, 0) }
        }
        await("Cached thumbnail did not return") {
            diagnostics(list.adapter!!)["emAndamento"] == 0 &&
                thumbnailHasColor(list, 0, Color.MAGENTA)
        }
        val after = onMainValue { diagnostics(list.adapter!!) }
        check(after.getValue("maxSimultaneas") <= 2)
        check(after.getValue("decodificacoes") == before.getValue("decodificacoes")) {
            "Rebinding cached photos decoded them again"
        }
        check(after.getValue("acertosCache") > before.getValue("acertosCache"))
        report.put("thumbnail_before_rebind", JSONObject(before))
        report.put("thumbnail_after_rebind", JSONObject(after))
        val disk = measureDiskInRebind(activity)
        report.put("optimized_disk_io_in_four_rebinds", disk)
        if (Build.VERSION.SDK_INT >= 28) check(disk == 0) { "Patient file I/O still occurs on the main thread during bind" }
    }

    private fun measureDiskInRebind(activity: HistoricoActivity): Int {
        if (Build.VERSION.SDK_INT < 28) return -1
        val violations = AtomicInteger()
        onMain {
            val previous = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder(previous)
                .detectDiskReads().detectDiskWrites()
                .penaltyListener(Executor { it.run() }) { violation ->
                    // Framework resource/font loading is excluded. Count only
                    // patient cache / metadata / thumbnail loading stack frames.
                    if (violation.stackTrace.any { frame ->
                        frame.className.startsWith("com.radioterapia.ai.patient.PatientCache") ||
                            (frame.className == "com.radioterapia.ai.ui.HistoricoAdapter" &&
                                frame.methodName == "carregarThumbnail") ||
                            frame.className.contains("FonteCartoesHistorico") ||
                            frame.className.contains("CarregadorMiniaturasHistorico")
                    }) violations.incrementAndGet()
                }.build())
            try {
                val list = recycler(activity)
                val adapter = list.adapter as HistoricoAdapter
                val holder = list.findViewHolderForAdapterPosition(0)
                    ?: list.getChildViewHolder(list.getChildAt(0))
                val position = holder.bindingAdapterPosition
                if (position >= 0) repeat(4) { adapter.onBindViewHolder(holder as HistoricoAdapter.PacienteVH, position) }
            } finally { StrictMode.setThreadPolicy(previous) }
        }
        runner.waitForIdleSync()
        return violations.get()
    }

    private fun search(activity: HistoricoActivity, query: String, expected: Int) {
        onMain { activity.findViewById<EditText>(id("edtBuscaPaciente")).setText(query) }
        await("Search '$query' did not find $expected synthetic patients") {
            val list = recycler(activity)
            val adapter = list.adapter as HistoricoAdapter
            adapter.itensVisiveis().size == expected &&
                (expected == 0 || list.findViewHolderForAdapterPosition(0) != null)
        }
    }

    private fun thumbnailHasColor(list: RecyclerView, position: Int, expected: Int): Boolean {
        val image = list.findViewHolderForAdapterPosition(position)?.itemView
            ?.findViewById<ImageView>(id("imgPacienteThumb")) ?: return false
        val bitmap = (image.drawable as? BitmapDrawable)?.bitmap ?: return false
        if (bitmap.isRecycled || maxOf(bitmap.width, bitmap.height) > 320) return false
        val color = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        return abs(Color.red(color) - Color.red(expected)) < 10 &&
            abs(Color.green(color) - Color.green(expected)) < 10 &&
            abs(Color.blue(color) - Color.blue(expected)) < 10
    }

    @Suppress("UNCHECKED_CAST")
    private fun diagnostics(adapter: RecyclerView.Adapter<*>): Map<String, Int> =
        adapter.javaClass.methods.firstOrNull { it.name == "diagnosticoMiniaturas" && it.parameterCount == 0 }
            ?.invoke(adapter) as? Map<String, Int> ?: emptyMap()

    private fun drawablePixels(drawable: Drawable): IntArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
        copy.setBounds(0, 0, 32, 32)
        copy.draw(Canvas(bitmap))
        return IntArray(32 * 32).also { bitmap.getPixels(it, 0, 32, 0, 0, 32, 32); bitmap.recycle() }
    }

    private fun row(list: RecyclerView, position: Int): View =
        list.findViewHolderForAdapterPosition(position)?.itemView ?: error("Card $position not visible")

    private fun rowText(list: RecyclerView, position: Int, name: String): String =
        list.findViewHolderForAdapterPosition(position)?.itemView
            ?.findViewById<TextView>(id(name))?.text?.toString().orEmpty()

    private fun recycler(activity: Activity): RecyclerView = activity.findViewById(id("recyclerHistorico"))
    /** Synthetic state only; called on the main thread for precise failure evidence. */
    private fun historySnapshot(activity: HistoricoActivity): JSONObject {
        val list = recycler(activity)
        val adapter = list.adapter as? HistoricoAdapter
        val layout = list.layoutManager as LinearLayoutManager
        val first = layout.findFirstVisibleItemPosition()
        val child = layout.findViewByPosition(first)
        return JSONObject()
            .put("query", activity.findViewById<EditText>(id("edtBuscaPaciente")).text.toString())
            .put("item_count", adapter?.itemCount ?: 0)
            .put("total_filtered", adapter?.itensVisiveis()?.size ?: 0)
            .put("first_visible", first)
            .put("first_top", child?.top ?: JSONObject.NULL)
            .put("scroll_state", list.scrollState)
            .put("window_focus", activity.hasWindowFocus())
    }
    private fun id(name: String, type: String = "id"): Int =
        context.resources.getIdentifier(name, type, context.packageName).also { check(it != 0) { "Missing $type/$name" } }
    private fun record(index: Int) = String.format(Locale.ROOT, "DEMO-%04d", index)
    private fun name(index: Int) = if (index >= total - 2) "PESSOA EXEMPLO HOMONIMA"
        else String.format(Locale.ROOT, "PESSOA EXEMPLO %04d", index)
    private fun equipment(index: Int) = "Trilogy ${index + 1}"
    private fun site(index: Int) = listOf("Tórax", "Cabeça e pescoço", "Pelve")[index % 3]

    private fun close(activity: Activity) {
        if (activity is HistoricoActivity && !activity.isDestroyed) awaitReconciliation(activity)
        onMain { activity.finish() }
        runner.waitForIdleSync()
    }
    private fun awaitReconciliation(activity: HistoricoActivity) {
        val field = activity.javaClass.declaredFields.firstOrNull { it.name == "cargaLista" } ?: return
        field.isAccessible = true
        await("Background reconciliation did not finish") { (field.get(activity) as? Job)?.isCompleted != false }
    }
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    private fun <T> onMainValue(action: () -> T): T {
        var result: T? = null
        onMain { result = action() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
    private fun await(message: String, details: (() -> String)? = null, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMainValue(condition)) return
            SystemClock.sleep(50)
        }
        screenshot("failure.png")
        error(message + (details?.invoke()?.let { ": $it" } ?: ""))
    }
    private fun screenshot(name: String) {
        evidence.mkdirs()
        runner.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(evidence, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    private fun saveReport(status: String) {
        evidence.mkdirs()
        report.put("status", status)
        File(evidence, "metrics.json").writeText(report.toString(2))
        Log.i("HistoryPerformance", report.toString())
    }
    private fun snapshot(prefs: SharedPreferences): Map<String, *> = prefs.all.mapValues {
        if (it.value is Set<*>) (it.value as Set<*>).toSet() else it.value
    }
    private fun restore(prefs: SharedPreferences, saved: Map<String, *>) {
        val edit = prefs.edit().clear()
        for ((key, value) in saved) when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
        check(edit.commit())
    }

    private class MainThreadPulse : Runnable {
        private val handler = Handler(Looper.getMainLooper())
        private var expected = 0L
        var maxDelay = 0L
            private set
        var count = 0
            private set
        fun start() { expected = SystemClock.uptimeMillis() + 16; handler.postDelayed(this, 16) }
        override fun run() {
            maxDelay = maxOf(maxDelay, SystemClock.uptimeMillis() - expected)
            count++
            expected = SystemClock.uptimeMillis() + 16
            handler.postDelayed(this, 16)
        }
        fun stop() { handler.removeCallbacks(this) }
    }
}
