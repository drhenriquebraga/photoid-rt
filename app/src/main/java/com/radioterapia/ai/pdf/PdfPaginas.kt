package com.radioterapia.ai.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream

/**
 * Extrai páginas ou prepara uma cópia de impressão com páginas em branco.
 *
 * POR QUE EXISTE: a ficha completa pode ter Time-Out, várias páginas de fotos,
 * rubricário e — quando houver — as páginas do protocolo do serviço. Reimprimir
 * tudo para repor uma folha que rasgou gasta papel e tempo do acelerador, e é o
 * que o técnico fazia por não haver alternativa.
 *
 * RASTERIZA, e é bom saber disso. O Android não tem API para copiar páginas de
 * um PDF preservando o vetor: `PdfRenderer` só sabe desenhar a página num
 * bitmap. A página selecionada sai como imagem em [DPI] pontos por polegada, e
 * não como texto selecionável.
 *
 * O LAYOUT NÃO MUDA — a página é reproduzida na mesma medida, sem
 * reposicionar nada. O que muda é a nitidez do texto, e 200 dpi é acima do que
 * uma laser comum resolve em papel comum. Regenerar a partir dos dados daria
 * vetor, mas exigiria reconstruir a ficha inteira a partir do paciente, e a
 * tela de onde isso é chamado tem só o arquivo em mãos.
 */
object PdfPaginas {

    /**
     * Resolução do rasterizado.
     *
     * 200 e não 300: uma A4 a 300 dpi são 2480x3508 pixels, cerca de 35 MB em
     * ARGB_8888 por página. O tablet da sala não tem essa folga, e a falta
     * chegaria como OutOfMemoryError bem no meio de uma impressão.
     */
    private const val DPI = 200f
    private const val PONTOS_POR_POLEGADA = 72f
    private const val MAX_PIXELS_IMPRESSAO = 8_000_000L

    /** Quantas páginas o PDF tem. 0 quando não dá para abrir. */
    fun contar(pdf: File): Int {
        var pfd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        return try {
            pfd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)
            r = PdfRenderer(pfd)
            r.pageCount
        } catch (_: Throwable) {
            0
        } finally {
            try { r?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Gera um PDF novo só com as páginas pedidas, na ordem em que vierem.
     *
     * @param paginas índices base 1, como o usuário os vê na tela.
     * @return o arquivo gravado, ou `null` se nada pôde ser extraído.
     */
    fun extrair(pdf: File, paginas: List<Int>, destino: File): File? {
        if (paginas.isEmpty()) return null
        return gerar(pdf, paginas, emptySet(), destino)
    }

    /**
     * [antesDe] usa os números do original, a partir de 1, mesmo após inserir
     * vários brancos. Sem alterações, devolve o próprio original, sem rasterizar.
     * A cópia só é entregue depois de conferir a contagem do PDF gravado.
     */
    fun comBrancos(pdf: File, antesDe: Set<Int>, destino: File): File? {
        if (antesDe.isEmpty()) return pdf.takeIf { contar(it) > 0 }
        return gerar(pdf, null, antesDe, destino)
    }

    private fun gerar(pdf: File, paginas: List<Int>?, antesDe: Set<Int>, destino: File): File? {
        val integral = paginas == null
        var temporario: File? = null
        return try {
            if (pdf.canonicalFile == destino.canonicalFile) return null
            val doc = PdfDocument()
            val esperadas = try {
                ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { leitor ->
                        val intervalo = 1..leitor.pageCount
                        if (antesDe.any { it !in intervalo }) return null
                        val ordem: Iterable<Int> = paginas ?: intervalo
                        for (numero in ordem) {
                            if (numero !in intervalo) continue
                            leitor.openPage(numero - 1).use { pagina ->
                                if (numero in antesDe) {
                                    // No verso, repetir o formato da frente da mesma folha.
                                    val frente = doc.pages.lastOrNull()?.takeIf { doc.pages.size % 2 == 1 }
                                    adicionar(doc, frente?.pageWidth ?: pagina.width,
                                        frente?.pageHeight ?: pagina.height, null)
                                }
                                reproduzir(doc, pagina, integral)
                            }
                        }
                        if (integral && doc.pages.size != leitor.pageCount + antesDe.size) return null
                    }
                }
                if (doc.pages.isEmpty()) return null
                val saida = if (integral) File.createTempFile("impressao_", ".tmp",
                    destino.absoluteFile.parentFile).also { temporario = it } else destino
                FileOutputStream(saida).use { doc.writeTo(it) }
                doc.pages.size
            } finally {
                doc.close()
            }
            temporario?.let {
                if (contar(it) != esperadas || !it.renameTo(destino)) return null
                temporario = null
            }
            destino
        } catch (_: Throwable) {
            null
        } finally {
            try { temporario?.delete() } catch (_: SecurityException) {}
        }
    }

    private fun reproduzir(doc: PdfDocument, pagina: PdfRenderer.Page, integral: Boolean) {
        val escala = DPI / PONTOS_POR_POLEGADA
        val largura = (pagina.width * escala).toInt().coerceAtLeast(1)
        val altura = (pagina.height * escala).toInt().coerceAtLeast(1)
        if (integral) require(largura.toLong() * altura <= MAX_PIXELS_IMPRESSAO)
        val imagem = try {
            Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888)
        } catch (erro: Throwable) {
            // A extração avulsa tolera falha de alocação. Na montagem frente e
            // verso, perder uma página trocaria a face de todas as seguintes.
            if (integral) throw erro
            return
        }
        try {
            imagem.eraseColor(Color.WHITE)
            pagina.render(imagem, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            adicionar(doc, pagina.width, pagina.height, imagem)
        } finally {
            imagem.recycle()
        }
    }

    private fun adicionar(doc: PdfDocument, largura: Int, altura: Int, imagem: Bitmap?) {
        val info = PdfDocument.PageInfo.Builder(largura, altura, doc.pages.size + 1).create()
        val nova = doc.startPage(info)
        try {
            if (imagem != null) {
                nova.canvas.drawBitmap(imagem, null, RectF(0f, 0f, largura.toFloat(), altura.toFloat()), null)
            }
        } finally {
            doc.finishPage(nova)
        }
    }
}
