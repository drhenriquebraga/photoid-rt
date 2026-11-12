package com.radioterapia.ai.camera

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.view.KeyEvent
import android.view.View
import com.radioterapia.ai.R
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.session.SessionManager
import com.radioterapia.ai.ui.FinalizarActivity
import com.radioterapia.ai.util.ArquivoAtomico
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Injected I/O failure and real FinalizarActivity result handling, synthetic user only. */
object FinalizacaoFalhaInstrumentation {
    fun verificar(runner: Instrumentation): String {
        check(Process.myUid() / 100000 >= 10) { "Requires isolated Android test user" }
        val context = runner.targetContext
        val session = SessionManager(context)
        check(!session.temRascunho()) { "Will not replace an existing draft" }
        val folder = File(context.cacheDir, "finalizacao-falha-${System.nanoTime()}").apply { check(mkdirs()) }
        var activity: FinalizarActivity? = null
        try {
            val destination = File(folder, "original-sintetico.jpg")
            val previous = byteArrayOf(10, 20, 30, 40)
            destination.writeBytes(previous)
            val partialInput = object : InputStream() {
                var first = true
                override fun read(): Int = throw IOException("synthetic interrupted read")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!first) throw IOException("synthetic interrupted read")
                    first = false
                    buffer[offset] = 99
                    return 1
                }
            }
            check(runCatching { ArquivoAtomico.copiar(partialInput, destination) }.isFailure)
            check(destination.readBytes().contentEquals(previous)) { "Interrupted write truncated previous file" }
            check(runCatching { ArquivoAtomico.copiar(ByteArrayInputStream(byteArrayOf(1)), destination, 2) }.isFailure)
            check(destination.readBytes().contentEquals(previous)) { "Short copy replaced previous file" }
            val validSource = File(folder, "nova-sintetica.jpg").apply { writeBytes(byteArrayOf(50, 60, 70)) }
            ArquivoAtomico.copiar(validSource, destination)
            check(destination.readBytes().contentEquals(validSource.readBytes()))
            val emptySource = File(folder, "vazia.jpg").apply { writeBytes(byteArrayOf()) }
            check(runCatching { ArquivoAtomico.copiar(emptySource, destination) }.isFailure)
            check(destination.readBytes().contentEquals(validSource.readBytes()))

            val image = File(folder, "entrada.jpg")
            val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.GRAY)
            image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            bitmap.recycle()
            session.nomePaciente = "Pessoa Exemplo"
            session.prontuario = "DEMO-FALHA-FINALIZACAO"
            val draftPhoto = session.adicionarFoto(image, SessionManager.Category.POSITIONING)
            val draftBytes = draftPhoto.readBytes()
            val cache = PatientCache(context)
            val countBefore = cache.obterContagemSimulacoes(session.nomePaciente, session.prontuario)
            activity = runner.startActivitySync(Intent(context, FinalizarActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as FinalizarActivity
            val finalization = checkNotNull(activity)
            val pdf = File(folder, "ficha-sintetica.pdf").apply { writeText("%PDF-1.4\n%%EOF") }
            val method = FinalizarActivity::class.java.getDeclaredMethod("mostrarResultado",
                List::class.java, List::class.java, File::class.java, String::class.java,
                Int::class.javaPrimitiveType, String::class.java, String::class.java).apply { isAccessible = true }
            runner.runOnMainSync {
                method.invoke(finalization, emptyList<Any>(), listOf("synthetic write failure"), pdf,
                    session.nomePaciente, 1, "PESSOA EXEMPLO - DEMO-FALHA-FINALIZACAO", pdf.name)
            }
            runner.waitForIdleSync()
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) // Dismiss only the error dialog.
            runner.waitForIdleSync()
            check(!finalization.isFinishing) { "Failure closed the retry form" }
            check(SessionManager(context).quantidade() == 1) { "Failure cleared the draft" }
            check(draftPhoto.readBytes().contentEquals(draftBytes)) { "Failure removed the only photo copy" }
            check(PatientCache(context).obterContagemSimulacoes(session.nomePaciente, session.prontuario) == countBefore) {
                "Failure registered a completed simulation"
            }
            val completed = FinalizarActivity::class.java.getDeclaredField("simulacaoFinalizada").apply { isAccessible = true }
            check(!completed.getBoolean(finalization)) { "Failure marked simulation complete" }
            runner.runOnMainSync {
                check(finalization.findViewById<View>(R.id.layoutAcoes).visibility == View.VISIBLE)
                check(finalization.findViewById<View>(R.id.layoutResultado).visibility == View.GONE)
            }
            return "Interrupted/short/empty file copy preserves old bytes; valid copy succeeds. Finalization error preserves draft/photo, leaves retry form open and does not increment history."
        } finally {
            runner.runOnMainSync { activity?.finish() }
            SessionManager(context).limparSessao()
            if (folder.parentFile == context.cacheDir && folder.name.startsWith("finalizacao-falha-")) folder.deleteRecursively()
        }
    }
}
