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

            /*
                PAREAMENTO DA FOLHA, quando há verso, do SEGUNDO impresso do
                protocolo em diante.

                A impressora em frente-e-verso junta as páginas aos pares: 1 com
                2, 3 com 4. Para a frente e o verso caírem na MESMA folha, a
                frente precisa estar em posição ímpar; em posição par, ela
                recebe uma folha em branco antes. Uma folha gasta é mais barata
                que um impresso clínico montado errado.

                O PRIMEIRO impresso começa logo depois da ficha, sem página em
                branco entre a ficha e o protocolo — no verso da última página
                da ficha quando ela tem número ímpar de páginas, o que varia
                com o número de fotos do paciente. Se esse impresso tem verso,
                frente e verso dele ficam então em folhas consecutivas, e o
                verso abre a folha seguinte — sem etiqueta, salvo se o serviço
                a ligou na calibração do verso.
             */
            if (precisaFolhaEmBranco(doc.pages.size + 1, verso != null,
                    inicioDaCauda = !inicial && !exigirTodos && desenhadas == 0)) {
                val brancas = paginaEmBranco(doc, arq)
                if (exigirTodos && brancas == 0) pdfInvalido()
                desenhadas += brancas
            }

            fun emitir(arquivo: File, posicao: (Int) -> ProtocoloStore.Posicao): Int =
                try {
                    desenharArquivo(doc, arquivo, posicao, logo, desenharEtiqueta, rodape, inicial, exigirTodos)
                } catch (falha: IOException) {
                    throw IOException(context.getString(R.string.pdf_open_error), falha)
                }
            desenhadas += emitir(arq, pag::posicaoDa)

            if (verso != null) {
                // O verso só leva etiqueta e logotipo quando o serviço os ligou
                // na calibração dele (ver ProtocoloStore.Pagina.verso).
                desenhadas += emitir(verso, pag::posicaoDoVerso)
            }
        }
        return desenhadas
    }

    /**
     * A frente de uma folha com verso precisa de uma página em branco antes?
     *
     * Sim quando ela cairia em posição PAR, que a impressora em frente-e-verso
     * põe no verso da folha anterior. [proximaPosicao] é a posição (base 1) que
     * a próxima página teria no documento.
     *
     * Nunca para página SÓ DE FRENTE, que pode começar no verso da página
     * anterior e economiza uma folha, nem para o primeiro impresso do
     * protocolo ([inicioDaCauda]), que começa logo depois da ficha, sem página
     * em branco entre as duas (ver [desenhar]).
     */
    internal fun precisaFolhaEmBranco(
        proximaPosicao: Int, temVerso: Boolean, inicioDaCauda: Boolean = false
    ): Boolean = temVerso && !inicioDaCauda && proximaPosicao % 2 == 0

    /**
     * Folha em branco, do tamanho da página que vem a seguir.
     *
     * Existe só para acertar o pareamento do frente-e-verso (ver [desenhar]).
     * Sai limpa: sem rodapé, porque ela não é uma página do documento do ponto
     * de vista de quem lê — é um efeito da impressão. Mas conta na numeração
     * das páginas seguintes, que é a ordem física que sai da impressora.
     */
    private fun paginaEmBranco(doc: PdfDocument, modelo: File): Int = try {
        var pfd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        try {
            pfd = ParcelFileDescriptor.open(modelo, ParcelFileDescriptor.MODE_READ_ONLY)
            r = PdfRenderer(pfd)
            val p0 = r.openPage(0)
            val w = p0.width; val h = p0.height
            p0.close()
            val nova = doc.startPage(
                PdfDocument.PageInfo.Builder(w, h, doc.pages.size + 1).create())
            nova.canvas.drawColor(Color.WHITE)
            doc.finishPage(nova)
            1
        } finally {
            try { r?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    } catch (_: Exception) {
        // Sem a folha em branco o pareamento fica errado, mas a ficha sai.
        0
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
        exigirTodos: Boolean
    ): Int {
        var pfd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        var n = 0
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
                    n++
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
        return n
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
