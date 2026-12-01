package com.radioterapia.ai.print

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import com.radioterapia.ai.BaseActivity
import com.radioterapia.ai.ui.SettingsActivity
import java.io.File

/**
 * O modo «Impressora Bluetooth, Wi-Fi Direct ou USB» de ponta a ponta: o app
 * entrega um PDF sintético de duas páginas ao serviço de impressão do Android
 * pela mesma função que o menu Imprimir chama.
 *
 * Quem conduz o diálogo do sistema é o lado de fora (adb): escolhe "Salvar
 * como PDF", salva, e cria `cache/fim_impressao` quando terminar. Até lá o
 * processo do app fica vivo, porque o adaptador de impressão mora nele.
 */
class ImpressaoAndroidInstrumentation(private val instrumentation: Instrumentation) {

    fun run(): String {
        val ctx = instrumentation.targetContext
        val pdf = File(ctx.cacheDir, "TESTE_IMPRESSAO_SINTETICA.pdf")
        gerarPdf(pdf, paginas = 2)
        val fim = File(ctx.cacheDir, "fim_impressao").apply { delete() }

        val activity = instrumentation.startActivitySync(
            Intent(ctx, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.runOnMainSync {
            val imprimir = BaseActivity::class.java.getDeclaredMethod(
                "imprimirPeloAndroid", File::class.java, String::class.java)
            imprimir.isAccessible = true
            imprimir.invoke(activity, pdf, "TESTE_IMPRESSAO_SINTETICA.pdf")
        }
        val limite = SystemClock.uptimeMillis() + 240_000
        while (!fim.exists() && SystemClock.uptimeMillis() < limite) SystemClock.sleep(500)
        val resultado = if (fim.exists()) "impressao=concluida" else "impressao=tempo_esgotado"
        activity.finish()
        return "$resultado bytes_entregues=${pdf.length()}"
    }

    private fun gerarPdf(destino: File, paginas: Int) {
        val doc = PdfDocument()
        val tinta = Paint().apply { color = Color.BLACK; textSize = 28f }
        for (n in 1..paginas) {
            val pagina = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, n).create())
            pagina.canvas.drawText("Ficha sintetica de teste - pagina $n de $paginas", 60f, 100f, tinta)
            pagina.canvas.drawRect(60f, 140f, 535f, 780f, Paint().apply {
                color = Color.rgb(30, 90, 160); style = Paint.Style.STROKE; strokeWidth = 4f
            })
            doc.finishPage(pagina)
        }
        destino.outputStream().use { doc.writeTo(it) }
        doc.close()
    }
}
