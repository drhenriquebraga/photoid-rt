package com.radioterapia.ai.camera

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.R
import com.radioterapia.ai.crop.CropActivity
import com.radioterapia.ai.session.SessionManager.Category
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.treatment.AddPhotoInTreatmentActivity
import com.radioterapia.ai.treatment.PatientViewerActivity
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher
import com.radioterapia.ai.util.NomeArquivo
import com.radioterapia.ai.util.ObsStore
import com.radioterapia.ai.util.StorageLocal
import com.radioterapia.ai.util.TimeOutStore
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Actual completed-simulation editor, using only drawings created here.
 * Opt-in: -e editFlow true. Refuses the primary user and an existing fixture.
 * Uses platform Instrumentation/Accessibility APIs; no added APK dependencies.
 */
internal class EdicaoFotosConcluidasRegression(private val runner: Instrumentation, private val useSaf: Boolean = false) {
    private val context get() = runner.targetContext
    private val name = "Pessoa Exemplo Edicao"
    private val record = "DEMO-EDIT-472"
    private val observations = "Observacao sintetica preservada apos editar fotos."
    private val config by lazy { AppConfig(context) }
    private lateinit var root: File
    private lateinit var patient: File
    private lateinit var metadataPatient: File
    private var safRoot: File? = null
    private var safPermission: Uri? = null
    private lateinit var firstPdf: File
    private lateinit var otherSimulationPdf: File
    private val timestamp = 1794470400000L
    private var activity: Activity? = null
    private var viewer: Activity? = null

    fun run(): String {
        check(Process.myUid() / 100000 >= 10) { "editFlow requires a dedicated secondary Android user" }
        check(!SyncConfig(context).ativo) { "editFlow requires synchronization disabled" }
        check(config.obterDestinosAtivos().none { it.valido() }) { "editFlow refuses configured destinations" }
        check(config.pastaFotosUri.isBlank()) { "editFlow refuses a configured SAF destination" }
        root = File(context.filesDir, if (useSaf) "completed-editor-saf-fixture" else "completed-editor-synthetic-fixture")
        check(!root.exists()) { "editFlow refuses to overwrite an existing fixture" }
        val previousRoot = config.pastaBaseCustom
        val serviceInfo = runner.uiAutomation.serviceInfo
        val previousFlags = serviceInfo.flags
        serviceInfo.flags = previousFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        runner.uiAutomation.serviceInfo = serviceInfo
        try {
            config.pastaBaseCustom = root.absolutePath
            config.allFilesSolicitado = true
            createFixture()
            if (useSaf) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) prepareSafFixture()
                else error("SAF regression requires Android 8 or later")
            }
            val initialPhotos = photos()
            check(initialPhotos.size == 4) { "Original/cropped pairs leaked into initial photo listing: ${initialPhotos.size}" }
            check(initialPhotos.map { it.arquivoLocal.canonicalPath }.distinct().size == 4)
            val otherPdfBytes = otherSimulationPdf.readBytes()

            var screen = openEditor()
            checkInitialGeometry(screen)
            screenshot("01-edit-existing")
            val strip = screen.findViewById<ViewGroup>(R.id.faixaApExistentes)
            val deleted = File(patient, initialPhotos.sortedBy { it.arquivoLocal.name }.first().arquivoLocal.name)
            tap(strip.getChildAt(0))
            tap(screen.findViewById(R.id.btnApExcluirExistente))
            tap(awaitPositiveDialog())
            await("existing photo removed and sheet saved") {
                !deleted.exists() && screen.findViewById<ViewGroup>(R.id.faixaApExistentes).childCount == 3 &&
                    screen.findViewById<View>(R.id.btnApSalvarRolo).isEnabled &&
                    screen.findViewById<TextView>(R.id.txtApProgresso).text == context.getString(R.string.photo_edit_saved)
            }
            check(NomeArquivo.candidatosOriginal(deleted.name).none { File(patient, it).exists() }) {
                "Deleting a photo left its original behind"
            }
            check(photos().size == 3) { "Deleting a photo did not update the simulation listing" }
            val afterDelete = verifyUpdatedPdf()
            check(!firstPdf.exists()) { "The original PDF survived replacement" }
            screenshot("02-deleted-can-finish")
            tap(screen.findViewById(R.id.btnApSalvarRolo))
            await("finish after deletion without any new photo") { screen.isFinishing || screen.isDestroyed }
            activity = null
            await("patient viewer after deletion") { viewer?.hasWindowFocus() == true }

            screen = openEditor()
            val edited = File(patient, photos().sortedBy { it.arquivoLocal.name }.first().arquivoLocal.name)
            val beforeCrop = edited.readBytes()
            val original = NomeArquivo.candidatosOriginal(edited.name).map { File(patient, it) }.first { it.exists() }
            val originalBytes = original.readBytes()
            val cropMonitor = runner.addMonitor(CropActivity::class.java.name, null, false)
            try {
                tap(screen.findViewById(R.id.btnApRecortarExistente))
                val crop = runner.waitForMonitorWithTimeout(cropMonitor, 15000)
                    ?: error("Existing photo did not open the crop screen")
                await("crop screen ready") { crop.hasWindowFocus() && crop.findViewById<View>(R.id.btnCropConfirmar).isShown }
                tap(crop.findViewById(R.id.btnCropGirar))
                screenshot("03-crop-existing")
                tap(crop.findViewById(R.id.btnCropConfirmar))
                await("cropped photo and regenerated sheet") {
                    screen.hasWindowFocus() && screen.findViewById<View>(R.id.btnApSalvarRolo).isEnabled &&
                        screen.findViewById<TextView>(R.id.txtApProgresso).text == context.getString(R.string.photo_edit_saved) &&
                        edited.exists() && !beforeCrop.contentEquals(edited.readBytes())
                }
            } finally {
                runner.removeMonitor(cropMonitor)
            }
            check(originalBytes.contentEquals(original.readBytes())) { "Re-cropping overwrote the full original" }
            BitmapFactory.decodeFile(edited.absolutePath)?.let { it.recycle() }
                ?: error("The edited photo is not decodable")
            check(photos().size == 3) { "Re-cropping added a duplicate photo" }
            val afterCrop = verifyUpdatedPdf()
            check(!afterDelete.contentEquals(afterCrop)) { "The PDF did not change after re-cropping" }
            screenshot("04-cropped-can-finish")
            tap(screen.findViewById(R.id.btnApSalvarRolo))
            await("finish after crop without any new photo") { screen.isFinishing || screen.isDestroyed }
            activity = null
            await("patient viewer after crop") { viewer?.hasWindowFocus() == true }
            screenshot("05-returned-to-patient")

            screen = openEditor()
            var lastPdf = afterCrop
            if (useSaf) {
                val toArchive = File(patient, photos().sortedBy { it.arquivoLocal.name }.first().arquivoLocal.name)
                val archivedBytes = toArchive.readBytes()
                val fullFrame = NomeArquivo.candidatosOriginal(toArchive.name).map { File(patient, it) }.first { it.exists() }
                val fullFrameBytes = fullFrame.readBytes()
                tap(screen.findViewById(R.id.btnApArquivarExistente))
                await("SAF archive saved and sheet regenerated") {
                    !toArchive.exists() && !fullFrame.exists() &&
                        screen.findViewById<ViewGroup>(R.id.faixaApExistentes).childCount == 2 &&
                        screen.findViewById<View>(R.id.btnApSalvarRolo).isEnabled &&
                        screen.findViewById<TextView>(R.id.txtApProgresso).text == context.getString(R.string.photo_edit_saved)
                }
                val archived = patient.walkTopDown().filter { it.isFile && it.parentFile != patient && it.extension.equals("jpg", true) }.toList()
                check(archived.any { it.readBytes().contentEquals(archivedBytes) }) { "SAF archive lost the selected photo" }
                check(archived.any { it.readBytes().contentEquals(fullFrameBytes) }) { "SAF archive lost the full original" }
                lastPdf = verifyUpdatedPdf()
                screenshot("06-saf-archived")
            }
            for (remaining in (photos().size - 1) downTo 0) {
                tap(screen.findViewById(R.id.btnApExcluirExistente))
                tap(awaitPositiveDialog())
                await("deletion with $remaining photos remaining and current PDF") {
                    screen.findViewById<ViewGroup>(R.id.faixaApExistentes).childCount == remaining &&
                        screen.findViewById<View>(R.id.btnApSalvarRolo).isEnabled &&
                        screen.findViewById<TextView>(R.id.txtApProgresso).text == context.getString(R.string.photo_edit_saved)
                }
                val currentPdf = verifyUpdatedPdf()
                check(!lastPdf.contentEquals(currentPdf)) { "Deleting a remaining photo did not update the PDF" }
                lastPdf = currentPdf
            }
            check(photos().isEmpty()) { "Deleted photos reappeared after the last deletion" }
            check(patient.listFiles().orEmpty().none { it.extension.equals("jpg", true) }) {
                "Deleting all synthetic photos left a photo/original pair behind"
            }
            screenshot("06-last-photo-removed")
            tap(screen.findViewById(R.id.btnApSalvarRolo))
            await("finish after deletion of the last photo") { screen.isFinishing || screen.isDestroyed }
            activity = null
            await("patient viewer preserves empty simulation and editing action") {
                viewer?.let { patientScreen ->
                    patientScreen.hasWindowFocus() && patientScreen.findViewById<View>(R.id.btnEditarFotosPaciente).isShown &&
                        !patientScreen.findViewById<View>(R.id.layoutPvVazio).isShown &&
                        patientScreen.findViewById<View>(R.id.btnAbrirPdf).isEnabled
                } == true
            }
            screenshot("07-empty-simulation-retained")

            screen = openEditor(allowEmpty = true)
            val newPhotos = (1..2).map { number ->
                File.createTempFile("synthetic-roll-$number-", ".jpg", context.cacheDir).also { file ->
                    val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(if (number == 1) Color.LTGRAY else Color.DKGRAY)
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    bitmap.recycle()
                }
            }
            try {
                // Replace only camera capture with generated pixels. Saving and its dialogs are production UI.
                val rollField = AddPhotoInTreatmentActivity::class.java.getDeclaredField("roloFotos").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val roll = rollField.get(screen) as MutableList<Pair<File, Category>>
                val refresh = AddPhotoInTreatmentActivity::class.java.getDeclaredMethod("atualizarBotaoRolo").apply { isAccessible = true }
                runner.runOnMainSync {
                    check(roll.isEmpty())
                    roll.addAll(newPhotos.map { it to Category.POSITIONING })
                    refresh.invoke(screen)
                }
                tap(screen.findViewById(R.id.btnApSalvarRolo))
                val confirmObservations = awaitPositiveDialog()
                check(runner.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(observations)
                    ?.any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == observations } == true) {
                    "Add-photo observation dialog lost the existing note"
                }
                tap(confirmObservations)
                val done = awaitDialogButton("android:id/button2", context.getString(R.string.finish_close))
                await("new photo roll saved once and current sheet ready") {
                    roll.isEmpty() && screen.findViewById<ViewGroup>(R.id.faixaApExistentes).childCount == 2 &&
                        screen.findViewById<View>(R.id.btnApSalvarRolo).isEnabled
                }
                check(photos().size == 2 && photos().map { it.nomeOriginal }.distinct().size == 2) {
                    "Saving two new photos duplicated or lost a photo"
                }
                check(newPhotos.none { it.exists() }) { "Saved temporary roll was not consumed" }
                check(!lastPdf.contentEquals(verifyUpdatedPdf())) { "Adding photos did not regenerate the PDF" }
                screenshot("08-new-photos-saved")
                tap(done)
                await("finish after saving the new roll") { screen.isFinishing || screen.isDestroyed }
                activity = null
                await("patient viewer after adding new photos") { viewer?.hasWindowFocus() == true }
                screenshot("09-added-photos-in-patient")
            } finally { newPhotos.forEach { it.delete() } }

            check(otherPdfBytes.contentEquals(otherSimulationPdf.readBytes())) { "Editing changed another simulation PDF" }
            check(ObsStore.ler(metadataPatient, 1) == observations) { "Editing lost observations" }
            check(TimeOutStore.ler(metadataPatient, 1)?.sitio == "Sitio sintetico") { "Editing lost Time-Out fields" }
            return "${if (useSaf) "Real DocumentsUI SAF grant; source archive verified; " else ""}Visible action -> delete/crop -> finish without new photos; last photo -> current PDF and accessible empty simulation; add two photos -> one saved roll and current PDF; no duplicates; metadata and other simulation preserved"
        } catch (error: Throwable) {
            try { screenshot("99-failure") } catch (_: Throwable) { }
            throw error
        } finally {
            activity?.let { screen -> runner.runOnMainSync { screen.finish() } }
            viewer?.let { screen -> runner.runOnMainSync { screen.finish() } }
            config.pastaFotosUri = ""
            config.pastaBaseCustom = previousRoot
            safPermission?.let { uri ->
                context.contentResolver.releasePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            safRoot?.let { folder ->
                check(folder.parentFile?.canonicalFile == Environment.getExternalStorageDirectory().canonicalFile)
                check(folder.name.startsWith("PhotoID_SafRegression_"))
                check(folder.deleteRecursively()) { "Synthetic SAF fixture cleanup failed" }
            }
            serviceInfo.flags = previousFlags
            runner.uiAutomation.serviceInfo = serviceInfo
            check(root.canonicalFile.parentFile == context.filesDir.canonicalFile)
            check(root.deleteRecursively()) { "Synthetic editor fixture cleanup failed" }
        }
    }

    private fun createFixture() {
        patient = File(StorageLocal.photos(context), StorageLocal.nomePastaPaciente(name, record)).apply { mkdirs() }
        metadataPatient = patient
        val kinds = listOf(NomeArquivo.Tipo.ROSTO, NomeArquivo.Tipo.ETIQUETA, NomeArquivo.Tipo.POSICIONAMENTO, NomeArquivo.Tipo.POSICIONAMENTO)
        kinds.forEachIndexed { index, kind ->
            val photo = File(patient, NomeArquivo.montar(name, kind, 1, timestamp + index * 1000, index + 1, "jpg"))
            val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(210 - index * 25, 220 - index * 15, 230))
            val paint = Paint().apply { color = Color.DKGRAY; textSize = 44f }
            canvas.drawRect(30f, 70f, 220f + index * 30, 200f, paint)
            canvas.drawText("TEST ${index + 1}", 260f, 310f, paint)
            photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bitmap.recycle()
            photo.copyTo(File(patient, NomeArquivo.candidatosOriginal(photo.name).first()))
        }
        firstPdf = File(patient, NomeArquivo.montar(name, NomeArquivo.Tipo.FICHA, 1, timestamp, 1, "pdf"))
        otherSimulationPdf = File(patient, NomeArquivo.montar(name, NomeArquivo.Tipo.FICHA, 2, timestamp, 1, "pdf"))
        for (file in listOf(firstPdf, otherSimulationPdf)) {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
                page.canvas.drawText("Synthetic baseline", 30f, 40f, Paint())
                document.finishPage(page)
                file.outputStream().use(document::writeTo)
            } finally { document.close() }
        }
        check(ObsStore.gravar(patient, 1, observations))
        check(TimeOutStore.gravar(patient, 1, TimeOutStore.Registro(true, "Profissional Exemplo", "Sitio sintetico", false, false)))
    }

    /** Requests the same real Android tree grant as a clinic, using only our generated folder. */
    @RequiresApi(26)
    private fun prepareSafFixture() {
        check(Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) {
            "SAF regression requires all-files access for fixture setup"
        }
        val folder = File(Environment.getExternalStorageDirectory(), "PhotoID_SafRegression_${System.nanoTime()}")
        check(folder.mkdirs())
        safRoot = folder
        val source = File(folder, "PhotoID_RT/PHOTOS/${patient.name}").apply { check(mkdirs()) }
        patient.listFiles().orEmpty().filter { it.extension.lowercase() in listOf("jpg", "pdf") }.forEach {
            it.copyTo(File(source, it.name))
            check(it.delete())
        }
        patient = source
        firstPdf = File(source, firstPdf.name)
        otherSimulationPdf = File(source, otherSimulationPdf.name)
        // An existing target Activity receives the URI grant; no test-only application component is needed.
        val patientScreen = startPatientViewer()
        val documentId = "primary:${folder.name}"
        val initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", documentId)
        val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", documentId)
        runner.runOnMainSync {
            patientScreen.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
            }, 0x5af)
        }
        val chooseFolder = awaitPositiveDialog()
        tap(chooseFolder, external = true)
        tap(awaitPositiveDialog(excluding = chooseFolder), external = true)
        await("return from real document tree picker") { patientScreen.hasWindowFocus() }
        context.contentResolver.takePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        safPermission = tree
        config.pastaFotosUri = tree.toString()
        // Re-open after configuration so the viewer also reads from the provider, never the setup copy.
        runner.runOnMainSync { patientScreen.finish() }
        viewer = null
    }

    private fun startPatientViewer(): Activity {
        if (viewer == null) {
            viewer = runner.startActivitySync(Intent(context, PatientViewerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(PatientViewerActivity.EXTRA_NOME, name)
                putExtra(PatientViewerActivity.EXTRA_PRONTUARIO, record)
            })
        }
        val screen = viewer ?: error("Patient viewer unavailable")
        await("patient viewer window") { screen.hasWindowFocus() }
        return screen
    }

    private fun photos(): List<TreatmentPhotoFetcher.FotoInfo> = runBlocking {
        val simulations = TreatmentPhotoFetcher(context).buscarSimulacoesLocais(name, record)
            .filter { it.numeroSimulacao == 1 && it.nomePastaCompleto == patient.name }
        check(simulations.size <= 1) { "The completed simulation was duplicated" }
        simulations.singleOrNull()?.fotos.orEmpty()
    }

    private fun openEditor(allowEmpty: Boolean = false): Activity {
        val patientScreen = startPatientViewer()
        await("visible Edit photos action in patient viewer") {
            patientScreen.hasWindowFocus() && patientScreen.findViewById<View>(R.id.btnEditarFotosPaciente).isShown &&
                patientScreen.findViewById<View>(R.id.progressPv).visibility != View.VISIBLE
        }
        screenshot("00-patient-visible-edit-action")
        val monitor = runner.addMonitor(AddPhotoInTreatmentActivity::class.java.name, null, false)
        val screen = try {
            tap(patientScreen.findViewById(R.id.btnEditarFotosPaciente))
            runner.waitForMonitorWithTimeout(monitor, 15000) ?: error("Edit photos action did not open the editor")
        } finally {
            runner.removeMonitor(monitor)
        }
        activity = screen
        await("completed photo editor") {
            screen.hasWindowFocus() && (allowEmpty || screen.findViewById<ViewGroup>(R.id.faixaApExistentes).childCount > 0) &&
                screen.findViewById<View>(R.id.apImgPreview).isShown &&
                screen.findViewById<View>(R.id.btnApRecortarExistente).isShown
        }
        return screen
    }

    private fun checkInitialGeometry(screen: Activity) {
        runner.runOnMainSync {
            val thumbnail = screen.findViewById<ViewGroup>(R.id.faixaApExistentes).getChildAt(0)
            val rect = Rect()
            check(thumbnail.getGlobalVisibleRect(rect) && rect.height() == thumbnail.height && rect.width() == thumbnail.width) {
                "Existing photo thumbnail is clipped behind another control"
            }
            for (id in listOf(R.id.btnApRecortarExistente, R.id.btnApArquivarExistente, R.id.btnApExcluirExistente, R.id.btnApSalvarRolo)) {
                val action = screen.findViewById<View>(id)
                check(action.isShown && action.getGlobalVisibleRect(rect) && rect.height() == action.height && rect.width() == action.width) {
                    "Existing-photo action $id is not fully visible"
                }
            }
        }
    }

    private fun verifyUpdatedPdf(): ByteArray {
        val pdfs = patient.listFiles().orEmpty().filter { NomeArquivo.ehFichaDaSimulacao(it.name, 1) }
        check(pdfs.size == 1) { "Expected one current PDF; got ${pdfs.size}" }
        val pdf = pdfs.single()
        PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
            check(renderer.pageCount >= 2) { "Updated PDF lost its Time-Out or photo pages" }
        }
        return pdf.readBytes()
    }

    private fun positiveDialogBounds(): Rect? = runner.uiAutomation.rootInActiveWindow
        ?.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull { it.isVisibleToUser && it.isEnabled }
        ?.let { node -> Rect().also(node::getBoundsInScreen) }

    private fun awaitPositiveDialog(excluding: Rect? = null): Rect {
        val deadline = SystemClock.uptimeMillis() + 15000
        do {
            positiveDialogBounds()?.takeIf { it != excluding }?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for delete confirmation")
    }

    private fun awaitDialogButton(id: String, text: String): Rect {
        val deadline = SystemClock.uptimeMillis() + 30000
        do {
            runner.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isVisibleToUser && it.isEnabled && it.text?.toString()?.equals(text, ignoreCase = true) == true }
                ?.let { return Rect().also(it::getBoundsInScreen) }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for dialog action $text")
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30000
        do {
            var ready = false
            runner.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for $description")
    }

    private fun tap(view: View) {
        val rect = Rect()
        runner.runOnMainSync {
            check(view.isShown && view.isEnabled && view.getGlobalVisibleRect(rect)) { "Tap target unavailable" }
        }
        tap(rect)
    }

    private fun tap(rect: Rect, external: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY(), 0)
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY(), 0)
        try {
            if (external) {
                check(runner.uiAutomation.injectInputEvent(down, true))
                check(runner.uiAutomation.injectInputEvent(up, true))
            } else {
                runner.sendPointerSync(down)
                runner.sendPointerSync(up)
                runner.waitForIdleSync()
            }
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun screenshot(name: String) {
        val directory = File(context.filesDir, if (useSaf) "edit-photo-saf-evidence" else "edit-photo-evidence").apply { mkdirs() }
        val bitmap = runner.uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        try {
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }
}
