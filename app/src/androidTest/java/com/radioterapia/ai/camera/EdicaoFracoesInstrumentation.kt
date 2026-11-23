package com.radioterapia.ai.camera

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.pdf.ModelosFichaInstrumentacao
import com.radioterapia.ai.pdf.PdfBuilder
import com.radioterapia.ai.protocolo.ProtocoloStore
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.ui.EditarSimulacaoActivity
import com.radioterapia.ai.util.NomeArquivo
import com.radioterapia.ai.util.ObsStore
import com.radioterapia.ai.util.StorageLocal
import com.radioterapia.ai.util.TimeOutStore
import java.io.File
import java.util.Date

/** Real editor and rendered PDF regression. Only synthetic data, in a secondary Android user. */
internal class EdicaoFracoesInstrumentation(private val runner: Instrumentation) {
    private val context get() = runner.targetContext
    private val config by lazy { AppConfig(context) }
    private val name = "Pessoa Exemplo Fracoes"
    private val record = "DEMO-FRAC-474"
    private val birth = "14/03/1980"
    private val protocolId = "fractions_demo_protocol"
    private val observations = "Observacao sintetica preservada."
    private val timestamp = 1795420800000L
    private val original = TimeOutStore.Registro(true, "Profissional Exemplo", "Sitio de exemplo",
        true, true, "Equipamento de exemplo", "SIM", 10, protocolId)
    private lateinit var root: File
    private lateinit var patient: File
    private lateinit var evidence: File
    private var screen: Activity? = null

    fun run(): String {
        check(Process.myUid() / 100000 >= 10) { "fractionsFlow requires an isolated secondary Android user" }
        check(!SyncConfig(context).ativo && config.obterDestinosAtivos().none { it.valido() }) {
            "fractionsFlow refuses configured synchronization"
        }
        check(config.pastaFotosUri.isBlank()) { "fractionsFlow refuses a configured document provider" }
        check(PatientCache(context).totalPacientes() == 0) { "fractionsFlow refuses existing patients" }
        val cache = File(context.filesDir, "pacientes_cache.json")
        val cacheBefore = cache.takeIf { it.exists() }?.readBytes()
        val protocols = File(context.filesDir, "protocolos/lista.json")
        val protocolsBefore = protocols.takeIf { it.exists() }?.readBytes()
        val protocolFolder = File(context.filesDir, "protocolos/$protocolId")
        check(!protocolFolder.exists()) { "fractionsFlow refuses an existing fixture protocol" }
        root = File(context.filesDir, "fractions-synthetic-fixture")
        check(!root.exists()) { "fractionsFlow refuses an existing fixture folder" }
        evidence = File(context.filesDir, "fractions-evidence").apply { mkdirs() }
        val previousRoot = config.pastaBaseCustom
        val previousUpdates = config.procurarAtualizacao
        val previousAllFiles = config.allFilesSolicitado
        val previousTimeout = config.pdfIncluiTimeOut
        val previousLandscape = config.pdfLandscape
        val previousRubricary = config.rubricarioAtivo
        try {
            config.pastaBaseCustom = root.absolutePath
            config.procurarAtualizacao = false
            config.allFilesSolicitado = true
            config.pdfIncluiTimeOut = true
            config.pdfLandscape = false
            config.rubricarioAtivo = false
            createFixture(cache)
            val protectedFiles = patient.listFiles().orEmpty().filter {
                it.extension == "jpg" || NomeArquivo.ehFichaDaSimulacao(it.name, 2) ||
                    it.name in listOf(".timeout_sim2.json", ".obs_sim2.txt", ".ficha_protocolo_sim2.json")
            }.associateWith { it.readBytes() }
            val beforeData = PatientCache(context).obterDadosPaciente(name, record) ?: error("Synthetic patient missing")
            val initial = currentPdf().copyTo(File(evidence, "fractions-10.pdf"), overwrite = true)
            val y10 = highlightCenter(initial)
            check(y10 != null) { "Initial last-fraction highlight was not rendered" }

            var editor = openEditor()
            var spinner = fractionsSpinner(editor)
            await("saved fraction count loaded") { spinner.isEnabled && spinner.selectedItemPosition == 10 }
            screenshot("01-edit-fractions-10")
            runner.runOnMainSync { spinner.setSelection(20) }
            save(editor)
            check(TimeOutStore.ler(patient, 1) == original.copy(fracoesMax = 20)) {
                "Editing fractions did not persist 20 while preserving simulation metadata"
            }
            val changed = currentPdf().copyTo(File(evidence, "fractions-20.pdf"), overwrite = true)
            check(!initial.readBytes().contentEquals(changed.readBytes())) { "Changing fractions did not regenerate the PDF" }
            val y20 = highlightCenter(changed)
            check(y20 != null && y20 > y10 + 80) { "The PDF highlight did not move from fraction 10 to 20: $y10 -> $y20" }

            editor = openEditor()
            spinner = fractionsSpinner(editor)
            await("edited fractions reload") { spinner.isEnabled && spinner.selectedItemPosition == 20 }
            screenshot("02-edit-fractions-20")
            // Saving another field must retain the selected count and identity.
            runner.runOnMainSync { editor.findViewById<EditText>(id("edtEsObs")).setText("$observations Segunda linha.") }
            save(editor)
            check(TimeOutStore.ler(patient, 1)?.fracoesMax == 20)
            check(ObsStore.ler(patient, 1) == "$observations Segunda linha.")

            editor = openEditor()
            spinner = fractionsSpinner(editor)
            await("unchanged count reloaded") { spinner.isEnabled && spinner.selectedItemPosition == 20 }
            runner.runOnMainSync { spinner.setSelection(0) }
            screenshot("03-edit-fractions-not-informed")
            save(editor)
            check(TimeOutStore.ler(patient, 1) == original.copy(fracoesMax = 0)) {
                "Not informed did not clear only the optional fraction count"
            }
            val unspecified = currentPdf().copyTo(File(evidence, "fractions-not-informed.pdf"), overwrite = true)
            check(highlightCenter(unspecified) == null) { "Not informed left an obsolete highlighted fraction in the PDF" }
            editor = openEditor()
            spinner = fractionsSpinner(editor)
            await("not-informed reload") { spinner.isEnabled && spinner.selectedItemPosition == 0 }
            runner.runOnMainSync { editor.findViewById<View>(id("btnEsCancelar")).performClick() }
            await("cancel editor") { editor.isFinishing || editor.isDestroyed }
            screen = null

            val afterData = PatientCache(context).obterDadosPaciente(name, record) ?: error("Patient disappeared")
            check(afterData == beforeData) { "Editing fractions changed patient identity, simulation count, or date" }
            check(PatientCache(context).totalPacientes() == 1) { "Editing fractions duplicated the patient" }
            check(TimeOutStore.lerProtocolo(patient, 1) == protocolId) { "Editing fractions lost the selected protocol" }
            check(protectedFiles.all { (file, bytes) -> file.exists() && file.readBytes().contentEquals(bytes) }) {
                "Editing fractions modified photos or another simulation"
            }
            check(patient.listFiles().orEmpty().count { NomeArquivo.ehFichaDaSimulacao(it.name, 1) } == 1)
            val previewResult = ModelosFichaInstrumentacao.executar(context)
            return "Fractions 10 -> 20 -> not informed: editor reload, actual PDF highlight movement/removal, unchanged choice, patient identity/count, photos, other simulation and protocol preserved. $previewResult"
        } finally {
            runner.runOnMainSync { screen?.let { if (!it.isDestroyed) it.finish() } }
            runner.waitForIdleSync()
            config.pastaBaseCustom = previousRoot
            config.procurarAtualizacao = previousUpdates
            config.allFilesSolicitado = previousAllFiles
            config.pdfIncluiTimeOut = previousTimeout
            config.pdfLandscape = previousLandscape
            config.rubricarioAtivo = previousRubricary
            if (cacheBefore == null) cache.delete() else cache.writeBytes(cacheBefore)
            if (protocolsBefore == null) protocols.delete() else protocols.writeBytes(protocolsBefore)
            if (protocolFolder.parentFile == File(context.filesDir, "protocolos") && protocolFolder.name == protocolId)
                protocolFolder.deleteRecursively()
            if (root.parentFile == context.filesDir && root.name == "fractions-synthetic-fixture") root.deleteRecursively()
        }
    }

    private fun createFixture(cache: File) {
        patient = File(StorageLocal.photos(context), StorageLocal.nomePastaPaciente(name, record)).apply { check(mkdirs()) }
        cache.writeText("""{"__schema__":{"versao":3},"PESSOA EXEMPLO FRACOES | DEMOFRAC474":{"prontuario":"$record","nascimento":"$birth","sexo":"F","simulacoes":2,"ultima_simulacao":$timestamp,"medico_assistente":"${original.medico}","equipamento":"${original.equipamento}"}}""")
        check(ProtocoloStore(context).salvar(ProtocoloStore.Protocolo(protocolId, "Protocolo de demonstracao", false)))
        val photos = listOf(NomeArquivo.Tipo.ROSTO, NomeArquivo.Tipo.POSICIONAMENTO).mapIndexed { index, type ->
            File(patient, NomeArquivo.montar(name, type, 1, timestamp + index * 1000, 1, "jpg")).also { file ->
                val bitmap = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.LTGRAY)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 38f }
                canvas.drawRoundRect(30f, 30f, 610f, 210f, 20f, 20f, paint)
                canvas.drawText("Exemplo sintetico ${index + 1}", 70f, 300f, paint)
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
                bitmap.recycle()
            }
        }
        val header = PdfBuilder.DadosCabecalho(name, birth, record, emptyList(), Date(timestamp), 1,
            "Clinica de demonstracao", sexo = "F", medicoAssistente = original.medico)
        val timeout = PdfBuilder.DadosTimeOut(original.medico, original.sitio, true, true,
            photos.first(), original.equipamento, "SIM", 10)
        val first = File(patient, NomeArquivo.montar(name, NomeArquivo.Tipo.FICHA, 1, timestamp, 1, "pdf"))
        PdfBuilder.gerarFolhaPosicionamento(context, header, photos, first,
            rotulos = listOf("Rosto", "Posicionamento.1"), observacoes = observations,
            timeOut = timeout, protocoloId = protocolId)
        val other = File(patient, NomeArquivo.montar(name, NomeArquivo.Tipo.FICHA, 2, timestamp - 86400000, 1, "pdf"))
        PdfBuilder.gerarFolhaPosicionamento(context, header.copy(numeroSimulacao = 2), photos, other,
            rotulos = listOf("Rosto", "Posicionamento.1"), observacoes = "Outra simulacao preservada",
            timeOut = timeout.copy(fracoesMax = 15), protocoloId = protocolId)
        check(TimeOutStore.gravar(patient, 1, original))
        check(TimeOutStore.gravar(patient, 2, original.copy(fracoesMax = 15)))
        check(TimeOutStore.gravarProtocolo(patient, 1, protocolId))
        check(TimeOutStore.gravarProtocolo(patient, 2, protocolId))
        check(ObsStore.gravar(patient, 1, observations))
        check(ObsStore.gravar(patient, 2, "Outra simulacao preservada"))
    }

    private fun openEditor(): Activity {
        val editor = runner.startActivitySync(Intent(context, EditarSimulacaoActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("nome", name)
            putExtra("prontuario", record)
            putExtra("pasta", patient.name)
            putExtra("num_simulacao", 1)
        })
        screen = editor
        await("editor loaded and visible") {
            editor.hasWindowFocus() && editor.findViewById<View>(id("btnEsSalvar")).isEnabled &&
                editor.findViewById<EditText>(id("edtEsObs")).text.isNotEmpty()
        }
        return editor
    }

    private fun fractionsSpinner(editor: Activity): Spinner {
        val identifier = id("spEsFracoes")
        check(identifier != 0) { "spEsFracoes is missing: the installed app cannot edit fractions after finalization" }
        val spinner = editor.findViewById<Spinner>(identifier)
        check(spinner != null && spinner.isShown) { "Fraction selector is missing from Edit simulation" }
        runner.runOnMainSync {
            spinner.requestRectangleOnScreen(Rect(0, 0, spinner.width, spinner.height), true)
        }
        runner.waitForIdleSync()
        return spinner
    }

    private fun save(editor: Activity) {
        runner.runOnMainSync { editor.findViewById<View>(id("btnEsSalvar")).performClick() }
        await("edited simulation saved without adding any photo") { editor.isFinishing || editor.isDestroyed }
        screen = null
        check(currentPdf().length() > 1000)
    }

    private fun currentPdf(): File = patient.listFiles().orEmpty()
        .filter { NomeArquivo.ehFichaDaSimulacao(it.name, 1) }.single()

    /** Measures the printed pink row in the lower table, not the PDF's metadata or byte timestamp. */
    private fun highlightCenter(file: File): Float? =
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
            check(renderer.pageCount >= 2) { "Edited sheet lost a mandatory page" }
            renderer.openPage(0).use { page ->
                val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    var count = 0
                    var ySum = 0L
                    // This excludes colored risk notices and photos in the header.
                    for (y in (page.height * 0.42f).toInt() until (page.height * 0.9f).toInt()) {
                        for (x in 40 until page.width / 2 - 15) {
                            val color = bitmap.getPixel(x, y)
                            if (Color.red(color) >= 244 && Color.green(color) in 210..225 && Color.blue(color) in 210..225) {
                                count++
                                ySum += y
                            }
                        }
                    }
                    if (count < 150) null else ySum.toFloat() / count
                } finally { bitmap.recycle() }
            }
        }

    private fun id(name: String): Int = context.resources.getIdentifier(name, "id", context.packageName)

    private fun await(description: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 20000
        var success = false
        while (SystemClock.uptimeMillis() < end) {
            runner.runOnMainSync { success = condition() }
            if (success) return
            SystemClock.sleep(100)
        }
        error("Timeout waiting for $description")
    }

    private fun screenshot(name: String) {
        runner.waitForIdleSync()
        runner.uiAutomation.waitForIdle(250, 5000)
        val bitmap = runner.uiAutomation.takeScreenshot() ?: error("Unable to capture visible editor")
        try {
            File(evidence, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
