package com.radioterapia.ai.protocolo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.radioterapia.ai.R
import java.io.File
import java.io.IOException
import kotlin.math.sqrt

/**
 * Reproduz os PDFs próprios da abertura e dos anexos do protocolo.
 *
 * O PDF DO USUÁRIO NÃO É EDITADO. Ele é reproduzido página a página e o app
 * sobrepõe, por cima, no máximo três coisas: a etiqueta de identificação do
 * paciente, o logotipo do serviço e o rodapé da ficha. Nada é removido,
 * reposicionado ou reescrito — a promessa feita a quem carrega o arquivo é que
 * o documento sai como entrou.
 *
 * RASTERIZA, pelo mesmo motivo de [com.radioterapia.ai.pdf.PdfPaginas]: o
 * Android não expõe API para copiar página de PDF preservando o vetor.
 * `PdfRenderer` só desenha em bitmap. O layout é reproduzido na medida exata; o
 * que muda é a nitidez do texto.
 *
 * A ETIQUETA E O RODAPÉ VÊM DE QUEM GERA A FICHA, como funções: a mesma rotina
 * de etiqueta das primeiras páginas e o mesmo rodapé de toda página. Uma
 * rotina paralela aqui divergiria da original — contorno, corpo, rótulos
 * traduzidos — a cada ajuste feito só numa delas. Este objeto decide só ONDE
 * e EM QUE PÁGINA cada coisa entra.
 *
 * POSIÇÃO POR PÁGINA: cada página do PDF da frente usa
 * [ProtocoloStore.Pagina.posicaoDa] — o ajuste próprio dela ou, sem ajuste, a
 * posição da primeira página, que é o que um PDF salvo antes da posição por
 * página continua recebendo.
 *
 * O RODAPÉ sai em toda página, frente e verso. Nos anexos, o editor pode
 * desligá-lo se o impresso da clínica já tiver rodapé. Sem ele, a
 * ordem das folhas soltas deixa de ser rastreável — e folha de ficha clínica
 * que perde a ordem é achado de auditoria.
 */
object ProtocoloRenderer {

    /** Ver PdfPaginas.DPI: 200 é o limite prático de memória do tablet. */
    private const val DPI = 200f
    private const val PONTOS_POR_POLEGADA = 72f
    private const val MM_TO_PT = 72f / 25.4f
    private const val MAX_PIXELS_INICIAL = 8_000_000.0

    /** Altura fixa do logotipo, igual à das demais páginas (PdfBuilder.LOGO_ALTURA). */
    private const val LOGO_ALTURA_PT = 40f
    private const val LOGO_LARGURA_MAX_PT = 150f

    /**
     * Desenha todas as páginas do protocolo no documento aberto.
     *
     * @param desenharEtiqueta desenha a etiqueta do paciente no retângulo dado,
     *   em pontos da página.
     * @param rodape desenha o rodapé: canvas, número da página no documento,
     *   largura e altura da página em pontos. O número é a posição da página no
     *   arquivo, contadas as folhas em branco de pareamento.
     * @return quantas páginas foram acrescentadas, folhas em branco incluídas.
     */
    fun desenhar(
        doc: PdfDocument,
        context: Context,
        protocolo: ProtocoloStore.Protocolo,
        logo: Bitmap?,
        desenharEtiqueta: (Canvas, RectF) -> Unit,
        rodape: (Canvas, Int, Int, Int) -> Unit,
        exigirTodos: Boolean = false
    ): Int = desenharSecao(
        doc, context, protocolo, protocolo.paginas, logo, desenharEtiqueta, rodape,
        inicial = false, exigirTodos = exigirTodos)

    /** Se um impresso da abertura falhar, o chamador descarta a ficha em memória. */
    @Throws(IOException::class)
    fun desenharIniciais(
        doc: PdfDocument,
        context: Context,
        protocolo: ProtocoloStore.Protocolo,
        logo: Bitmap?,
        desenharEtiqueta: (Canvas, RectF) -> Unit,
        rodape: (Canvas, Int, Int, Int) -> Unit
    ): Int = desenharSecao(
        doc, context, protocolo, protocolo.paginasIniciais, logo, desenharEtiqueta, rodape,
        inicial = true, exigirTodos = true)

    private fun desenharSecao(
        doc: PdfDocument,
        context: Context,
        protocolo: ProtocoloStore.Protocolo,
        paginas: List<ProtocoloStore.Pagina>,
        logo: Bitmap?,
        desenharEtiqueta: (Canvas, RectF) -> Unit,
        rodape: (Canvas, Int, Int, Int) -> Unit,
        inicial: Boolean,
        exigirTodos: Boolean
    ): Int {
        fun pdfInvalido(): Nothing = throw IOException(context.getString(R.string.pdf_open_error))
        if (paginas.isEmpty()) {
            if (exigirTodos) pdfInvalido()
            return 0
        }
        val store = ProtocoloStore(context)
        var desenhadas = 0

        paginas.forEach { pag ->
            val arq = store.arquivoPagina(protocolo, pag)
            if (arq == null) {
                if (exigirTodos) pdfInvalido()
                return@forEach
            }
            val verso = store.arquivoVerso(protocolo, pag)
            if (exigirTodos && pag.verso.isNotBlank() && verso == null) pdfInvalido()

            // A quantidade de fotos e de páginas dos arquivos anteriores varia por ficha.
            val brancaAntes = precisaFolhaEmBranco(
                doc.pages.size + 1, verso != null,
                inicioDaCauda = !inicial && !exigirTodos && desenhadas == 0,
                iniciarNaFrente = !inicial && pag.iniciarNaFrente,
                brancoAntes = !inicial && pag.brancoAntes)

            fun emitir(arquivo: File, posicao: (Int) -> ProtocoloStore.Posicao, branca: Boolean = false): Int =
                try {
                    desenharArquivo(doc, arquivo, posicao, logo, desenharEtiqueta, rodape, inicial, exigirTodos, branca)
                } catch (falha: IOException) {
                    throw IOException(context.getString(R.string.pdf_open_error), falha)
                }
            desenhadas += emitir(arq, pag::posicaoDa, brancaAntes)

            if (verso != null) {
                // O verso só leva etiqueta e logotipo quando o serviço os ligou
                // na calibração dele (ver ProtocoloStore.Pagina.verso).
                desenhadas += emitir(verso, pag::posicaoDoVerso)
            }
        }
        return desenhadas
    }

    /**
     * Na impressão frente e verso, [proximaPosicao] (base 1) par cai no verso.
     * [iniciarNaFrente] reserva esse espaço até para o primeiro anexo ou um PDF
     * sem verso associado. Se já vai começar em posição ímpar, nada a inserir.
     *
     * Por padrão só há pareamento automático para impressos com verso, exceto
     * no [inicioDaCauda], em que o primeiro anexo segue logo depois da ficha.
     * [brancoAntes] força exatamente uma página, inclusive se o anexo já
     * começaria na frente ou se o pareamento já reservava o verso.
     */
    internal fun precisaFolhaEmBranco(
        proximaPosicao: Int,
        temVerso: Boolean,
        inicioDaCauda: Boolean = false,
        iniciarNaFrente: Boolean = false,
        brancoAntes: Boolean = false
    ): Boolean = brancoAntes || (proximaPosicao % 2 == 0 && (iniciarNaFrente || (temVerso && !inicioDaCauda)))

    /**
     * A página em branco segue o tamanho da outra face da mesma folha:
     * a página anterior no verso, a próxima na frente. Conta na numeração
     * física e sai sem etiqueta, logo ou rodapé.
     */
    private fun paginaEmBranco(doc: PdfDocument, largura: Int, altura: Int) {
        val frente = doc.pages.lastOrNull()?.takeIf { doc.pages.size % 2 == 1 }
        val nova = doc.startPage(PdfDocument.PageInfo.Builder(
            frente?.pageWidth ?: largura, frente?.pageHeight ?: altura, doc.pages.size + 1).create())
        try {
            nova.canvas.drawColor(Color.WHITE)
        } finally {
            doc.finishPage(nova)
        }
    }

    /**
     * Um PDF do protocolo pode ter mais de uma página; todas entram.
     *
     * [posicaoDe] dá a posição da página i do arquivo: a da frente, ou a do
     * verso, que sem calibração própria segue o rodapé da página i da frente
     * (ver ProtocoloStore.Pagina.posicaoDoVerso).
     */
    private fun desenharArquivo(
        doc: PdfDocument,
        arq: File,
        posicaoDe: (Int) -> ProtocoloStore.Posicao,
        logo: Bitmap?,
        desenharEtiqueta: (Canvas, RectF) -> Unit,
        rodape: (Canvas, Int, Int, Int) -> Unit,
        inicial: Boolean,
        exigirTodos: Boolean,
        brancaAntes: Boolean
    ): Int {
        var pfd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        val paginasAntes = doc.pages.size
        try {
            pfd = ParcelFileDescriptor.open(arq, ParcelFileDescriptor.MODE_READ_ONLY)
            r = PdfRenderer(pfd)
            if (exigirTodos && r.pageCount == 0) throw IOException("PDF sem páginas")
            for (i in 0 until r.pageCount) {
                var bitmap: Bitmap? = null
                try {
                    val page = r.openPage(i)
                    val wPt = page.width
                    val hPt = page.height
                    val bmp = try {
                        val esc = escalaRaster(wPt, hPt, exigirTodos)
                        try {
                            Bitmap.createBitmap(
                                (wPt * esc).toInt().coerceAtLeast(1),
                                (hPt * esc).toInt().coerceAtLeast(1),
                                Bitmap.Config.ARGB_8888)
                        } catch (e: Throwable) {
                            if (exigirTodos) throw e
                            continue
                        }.also {
                            bitmap = it
                            it.eraseColor(Color.WHITE)
                            page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        }
                    } finally {
                        page.close()
                    }

                    // Só insere o branco quando a primeira página já foi lida e
                    // renderizada. PDF ilegível não deixa um branco órfão.
                    if (brancaAntes && doc.pages.size == paginasAntes) paginaEmBranco(doc, wPt, hPt)
                    val numero = doc.pages.size + 1
                    val nova = doc.startPage(PdfDocument.PageInfo.Builder(wPt, hPt, numero).create())
                    try {
                        val cv = nova.canvas
                        cv.drawBitmap(bmp, null, RectF(0f, 0f, wPt.toFloat(), hPt.toFloat()), null)
                        val pos = posicaoDe(i)
                        if (pos.etqAtiva) sobreporEtiqueta(cv, pos, desenharEtiqueta)
                        if (pos.logoAtivo && logo != null) desenharLogo(cv, pos, logo, wPt.toFloat())
                        if (inicial) {
                            rodape(cv, numero, wPt, hPt)
                        } else if (pos.rodapeAtivo) {
                            try { rodape(cv, numero, wPt, hPt) } catch (_: Exception) {}
                        }
                    } finally {
                        doc.finishPage(nova)
                    }
                } finally {
                    bitmap?.recycle()
                }
            }
        } catch (e: Exception) {
            if (exigirTodos) throw IOException("Falha ao ler o PDF", e)
        } catch (e: OutOfMemoryError) {
            if (exigirTodos) throw IOException("Memória insuficiente para ler o PDF", e)
        } finally {
            try { r?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
        return doc.pages.size - paginasAntes
    }

    private fun escalaRaster(wPt: Int, hPt: Int, inicial: Boolean): Float {
        val escala = DPI / PONTOS_POR_POLEGADA
        if (!inicial) return escala
        return minOf(escala, sqrt(MAX_PIXELS_INICIAL / (wPt.toDouble() * hPt)).toFloat())
    }

    /**
     * Etiqueta no retângulo calibrado, em mm convertidos para pontos, com o
     * teto do maior formato que a configuração aceita. Não passa pelos tetos
     * do cabeçalho das primeiras páginas: aqui vale o box que o usuário
     * desenhou sobre o documento dele.
     */
    private fun sobreporEtiqueta(
        cv: Canvas, pos: ProtocoloStore.Posicao, desenharEtiqueta: (Canvas, RectF) -> Unit
    ) {
        try {
            val x = pos.etqXmm * MM_TO_PT
            val y = pos.etqYmm * MM_TO_PT
            val w = pos.etqWmm.coerceAtMost(ProtocoloStore.ETQ_MAX_W) * MM_TO_PT
            val h = pos.etqHmm.coerceAtMost(ProtocoloStore.ETQ_MAX_H) * MM_TO_PT
            desenharEtiqueta(cv, RectF(x, y, x + w, y + h))
        } catch (_: Exception) { /* a etiqueta nunca derruba a folha */ }
    }

    /** Logotipo ancorado à DIREITA, como nas demais páginas. */
    private fun desenharLogo(
        cv: Canvas, pos: ProtocoloStore.Posicao, logo: Bitmap, larguraPagina: Float
    ) {
        try {
            val esc = minOf(LOGO_LARGURA_MAX_PT / logo.width, LOGO_ALTURA_PT / logo.height)
            val w = logo.width * esc
            val h = logo.height * esc
            val direita = larguraPagina - pos.logoXmm * MM_TO_PT
            val topo = pos.logoYmm * MM_TO_PT
            cv.drawBitmap(logo, null, RectF(direita - w, topo, direita, topo + h), null)
        } catch (_: Exception) { /* logo é reforço, nunca requisito */ }
    }
}
