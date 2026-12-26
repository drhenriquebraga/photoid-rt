package com.radioterapia.ai.pdf

import android.app.Dialog
import android.app.Instrumentation
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.R
import com.radioterapia.ai.protocolo.ModeloFichaInicial
import com.radioterapia.ai.protocolo.PreviaFrenteVerso
import com.radioterapia.ai.protocolo.ProtocoloRenderer
import com.radioterapia.ai.protocolo.ProtocoloStore
import com.radioterapia.ai.protocolo.ProtocoloStore.Pagina
import com.radioterapia.ai.protocolo.ProtocoloStore.Protocolo
import com.radioterapia.ai.ui.AboutActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** -e previaProtocoloFlow true. Não abre fichas, preferências ou protocolos do usuário. */
internal class PreviaProtocoloInstrumentation(private val inst: Instrumentation) {
    private val raiz = File(inst.targetContext.cacheDir, "previa-${UUID.randomUUID()}")
    private val contexto = object : ContextWrapper(inst.targetContext) {
        override fun getFilesDir() = raiz
    }
    private var evidencias: File? = null

    // O bloco central identifica o conteúdo mesmo depois de duas rasterizações.
    private data class Folha(val titulo: String, val cor: Int, val largura: Int = 216, val altura: Int = 306) {
        fun branca() = copy(titulo = "", cor = Color.WHITE)
    }
    private val ficha = Folha("Ficha", Color.rgb(28, 69, 122))
    private val termo = Folha("Termo", Color.rgb(15, 119, 102))
    private val instrucoes = Folha("Orientações", Color.rgb(141, 60, 20), 306, 216)
    private val verso = Folha("Continuação", Color.rgb(82, 55, 146))

    fun run(args: Bundle?): String {
        val isolado = args?.getString("previaUsuarioIsolado") == "true"
        if (args?.getString("previaEvidencias") == "true") {
            evidencias = File(inst.targetContext.cacheDir, "previa-protocolo-evidence").apply { mkdirs() }
        }
        check(raiz.mkdir())
        try {
            val original = sintetico(raiz, "original.pdf", ficha, termo, instrucoes)
            val bytes = original.readBytes()
            verificarImpressao(original)
            verificarAnexos()
            if (isolado) verificarAberturas()
            verificarInterface(original, isolado)
            check(original.readBytes().contentEquals(bytes)) { "O PDF original mudou" }
            return "impressao=ok integridade=ok anexos=ok popup_impressao=ok popup_protocolo=" +
                if (isolado) "ok" else "omitido"
        } finally {
            raiz.deleteRecursively()
        }
    }

    private fun gravar(arquivo: File, montar: (PdfDocument) -> Unit): File {
        val doc = PdfDocument()
        try {
            montar(doc)
            arquivo.outputStream().use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return arquivo
    }

    private fun adicionar(doc: PdfDocument, folha: Folha) {
        val pagina = doc.startPage(PdfDocument.PageInfo.Builder(
            folha.largura, folha.altura, doc.pages.size + 1).create())
        try {
            val tinta = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = folha.cor; textSize = 18f }
            val w = folha.largura.toFloat()
            val h = folha.altura.toFloat()
            with(pagina.canvas) {
                drawColor(Color.WHITE)
                drawText(folha.titulo, 16f, 32f, tinta)
                drawRect(16f, 40f, w - 16f, 42f, tinta)
                drawRect(16f, h * .36f, w - 16f, h * .64f, tinta)
                tinta.color = Color.LTGRAY
                repeat(4) { drawRect(16f, h - 64f + 12 * it, w - 16f, h - 62f + 12 * it, tinta) }
            }
        } finally {
            doc.finishPage(pagina)
        }
    }

    private fun sintetico(dir: File, nome: String, vararg folhas: Folha) =
        gravar(File(dir, nome)) { doc -> folhas.forEach { adicionar(doc, it) } }

    private fun conferir(pdf: File, vararg esperadas: Folha) {
        check(PdfPaginas.contar(pdf) == esperadas.size) { "Total incorreto em ${pdf.name}" }
        ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { leitor ->
                esperadas.forEachIndexed { i, folha ->
                    leitor.openPage(i).use { pag ->
                        val onde = "${pdf.name} página ${i + 1}"
                        check(pag.width == folha.largura && pag.height == folha.altura) { "Formato em $onde" }
                        val imagem = Bitmap.createBitmap(pag.width, pag.height, Bitmap.Config.ARGB_8888)
                        try {
                            imagem.eraseColor(Color.WHITE)
                            pag.render(imagem, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            if (folha.cor == Color.WHITE) {
                                val pixels = IntArray(pag.width * pag.height)
                                imagem.getPixels(pixels, 0, pag.width, 0, 0, pag.width, pag.height)
                                check(pixels.all { it == Color.WHITE }) { "Branco com conteúdo em $onde" }
                            } else {
                                val lida = imagem.getPixel(pag.width / 2, pag.height / 2)
                                check(mesmaCor(lida, folha.cor)) { "Esperava ${folha.titulo} em $onde, cor lida $lida" }
                            }
                        } finally {
                            imagem.recycle()
                        }
                    }
                }
            }
        }
    }

    private fun verificarImpressao(original: File) {
        val copia = File(raiz, "impressao.pdf")
        conferir(original, ficha, termo, instrucoes)
        check(PdfPaginas.comBrancos(original, emptySet(), copia) == original && !copia.exists())
        check(PdfPaginas.comBrancos(original, setOf(2), copia) == copia)
        conferir(copia, ficha, ficha.branca(), termo, instrucoes)
        evidencias?.let {
            original.copyTo(File(it, "antes.pdf"), true)
            copia.copyTo(File(it, "depois.pdf"), true)
        }

        // A ordem do conjunto não importa. Os índices referem-se sempre ao PDF sem brancos.
        check(PdfPaginas.comBrancos(original, setOf(3, 1), copia) == copia)
        conferir(copia, ficha.branca(), ficha, termo, termo.branca(), instrucoes)
        check(PdfPaginas.comBrancos(original, setOf(3), copia) == copia)
        conferir(copia, ficha, termo, instrucoes.branca(), instrucoes)
        val anterior = copia.readBytes()
        check(PdfPaginas.comBrancos(original, setOf(2), original) == null)
        for (indices in listOf(setOf(0), setOf(-1, 2), setOf(1, 4))) {
            check(PdfPaginas.comBrancos(original, indices, copia) == null)
        }
        val grande = sintetico(raiz, "grande.pdf", ficha, termo.copy(largura = 1300, altura = 1300))
        check(PdfPaginas.comBrancos(grande, setOf(2), copia) == null)
        val invalido = File(raiz, "invalido.pdf").apply { writeText("PDF inválido") }
        check(PdfPaginas.comBrancos(invalido, setOf(1), copia) == null)
        check(copia.readBytes().contentEquals(anterior)) { "Uma falha substituiu a cópia já conferida" }
        check(PdfPaginas.extrair(original, listOf(3, 0, 1, 1), copia) == copia)
        conferir(copia, instrucoes, ficha, ficha)
    }

    private fun verificarAberturas() {
        val destino = File(raiz, "abertura.pdf")
        for (modelo in listOf(ModeloFichaInicial.PADRAO, ModeloFichaInicial.PAINEL,
                ModeloFichaInicial.PAINEL_RETRATO)) {
            val protocolo = Protocolo("exemplo", "Exemplo", false, modeloInicial = modelo)
            PdfBuilder.gerarAberturaPrevia(contexto, protocolo, destino)
            val paginas = PdfPaginas.contar(destino)
            check(paginas >= if (modelo.ajustavel) 2 else 1) { "Abertura vazia para $modelo" }
            check(!PdfBuilder.temFrenteVerso(destino, contexto))
        }
    }

    private fun verificarAnexos() {
        val store = ProtocoloStore(contexto)
        val id = "simulado"
        val dir = store.pastaDe(id)
        sintetico(dir, "termo.pdf", termo)
        sintetico(dir, "verso.pdf", verso)
        sintetico(dir, "instrucoes.pdf", instrucoes, verso)
        val anexo = Pagina("termo.pdf")
        val outro = Pagina("instrucoes.pdf", iniciarNaFrente = true)
        val ajustado = anexo.copy(iniciarNaFrente = true)
        val protocolo = Protocolo(id, "Simulado", false, paginas = listOf(anexo))
        check(store.salvar(protocolo))
        fun montar(iniciais: Int, paginas: List<Pagina>, vararg esperadas: Folha) {
            val rodapes = mutableListOf<Int>()
            val pdf = gravar(File(raiz, "anexos.pdf")) { doc ->
                repeat(iniciais) { adicionar(doc, ficha) }
                val total = ProtocoloRenderer.desenhar(doc, contexto, protocolo.copy(paginas = paginas),
                    null, { _, _ -> }, { _, n, _, _ -> rodapes.add(n) })
                check(total == esperadas.size - iniciais) { "Contagem de anexos incorreta" }
            }
            conferir(pdf, *esperadas)
            val fisicas = esperadas.indices.filter { it >= iniciais && esperadas[it].cor != Color.WHITE }
            check(rodapes == fisicas.map { it + 1 }) { "Rodapés em páginas incorretas: $rodapes" }
        }
        montar(1, listOf(anexo), ficha, termo)
        check(store.atualizarPagina(id, ajustado))
        val salvas = checkNotNull(ProtocoloStore(contexto).obter(id)).paginas
        check(salvas == listOf(ajustado))
        montar(1, salvas, ficha, ficha.branca(), termo)
        montar(2, salvas, ficha, ficha, termo)
        montar(1, listOf(ajustado.copy(verso = "verso.pdf")), ficha, ficha.branca(), termo, verso)
        montar(2, listOf(anexo, outro), ficha, ficha, termo, termo.branca(), instrucoes, verso)
        val fixo = outro.copy(iniciarNaFrente = false, brancoAntes = true)
        montar(2, listOf(fixo), ficha, ficha, instrucoes.branca(), instrucoes, verso)
        montar(1, listOf(fixo), ficha, ficha.branca(), instrucoes, verso)
        check(store.atualizarPagina(id, anexo))
        montar(1, checkNotNull(store.obter(id)).paginas, ficha, termo)
    }

    private fun mesmaCor(a: Int, b: Int) = listOf(0, 8, 16).all { bits ->
        abs(((a shr bits) and 255) - ((b shr bits) and 255)) <= 8
    }

    private fun <T> ui(bloco: () -> T): T {
        var resultado: Result<T>? = null
        inst.runOnMainSync { resultado = runCatching(bloco) }
        return checkNotNull(resultado).getOrThrow()
    }

    private fun aguardar(descricao: String, pronto: () -> Boolean) {
        val fim = SystemClock.uptimeMillis() + 15000
        while (!ui(pronto)) {
            check(SystemClock.uptimeMillis() < fim) { "Tempo esgotado: $descricao" }
            SystemClock.sleep(60)
        }
    }

    private fun Dialog.face(lado: Int, linha: Int = 0): View? =
        findViewById<RecyclerView>(R.id.previaLista)?.findViewHolderForAdapterPosition(linha)
            ?.itemView?.findViewById<View>(lado)

    private fun Dialog.mostra(lado: Int, folha: Folha, linha: Int = 0): Boolean {
        val bloco = face(lado, linha) ?: return false
        val frente = lado == R.id.previaFrente
        val numero = linha * 2 + if (frente) 1 else 2
        val nome = context.getString(if (frente) R.string.prot_face_frente else R.string.prot_face_verso)
        val titulo = bloco.findViewById<TextView>(R.id.previaLado)
        if (titulo.text.toString() != context.getString(R.string.prot_previa_posicao, nome, numero)) return false
        val imagem = bloco.findViewById<ImageView>(R.id.previaImagem)
        val bmp = (imagem.drawable as? BitmapDrawable)?.bitmap ?: return false
        return imagem.isShown && !bmp.isRecycled && mesmaCor(bmp.getPixel(bmp.width / 2, bmp.height / 2), folha.cor)
    }

    private fun Dialog.tocar(id: Int) {
        aguardar("controle ${context.resources.getResourceEntryName(id)}") {
            val v = if (id == R.id.previaFrente || id == R.id.previaVerso) face(id) else findViewById<View>(id)
            v != null && v.isShown && v.isEnabled && v.width > 0 && v.performClick()
        }
    }

    private fun Dialog.conferirBranco(branco: Boolean, automatico: Boolean = false) {
        aguardar(if (branco) "branco no verso" else "termo no verso") {
            val lado = face(R.id.previaVerso)
            val texto = if (automatico) R.string.prot_previa_auto else R.string.prot_previa_branca
            if (!branco) mostra(R.id.previaVerso, termo)
            else listOf(R.id.previaAviso, R.id.previaNome).any { id ->
                val rotulo = lado?.findViewById<TextView>(id)
                rotulo?.isShown == true && rotulo.text.toString() == context.getString(texto)
            }
        }
    }

    /** Só o conteúdo da janela, sem barra do sistema, Activity ou identificadores do emulador. */
    private fun Dialog.capturar(nome: String, frente: Folha, segundaFrente: Folha) {
        val dir = evidencias ?: return
        aguardar("miniaturas carregadas para $nome") {
            mostra(R.id.previaFrente, frente) &&
                (face(R.id.previaFrente, 1) == null || mostra(R.id.previaFrente, segundaFrente, 1))
        }
        inst.waitForIdleSync()
        val bmp = ui {
            val v = checkNotNull(findViewById<View>(R.id.previaConteudo))
            v.jumpDrawablesToCurrentState()
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
        }
        try {
            File(dir, nome).outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bmp.recycle()
        }
    }

    private fun verificarInterface(original: File, isolado: Boolean) {
        val activity = inst.startActivitySync(Intent(inst.targetContext, AboutActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AboutActivity
        try {
            val retorno = AtomicReference<File>()
            val dialog = ui {
                activity.setContentView(FrameLayout(activity))
                PreviaFrenteVerso.impressao(activity, original) { retorno.set(it) }
            }
            try {
                aguardar("miniaturas da ficha e do termo") {
                    dialog.mostra(R.id.previaFrente, ficha) && dialog.mostra(R.id.previaVerso, termo)
                }
                dialog.tocar(R.id.previaVerso)
                dialog.capturar("antes.png", ficha, instrucoes)
                dialog.tocar(R.id.previaBranco)
                dialog.conferirBranco(true)
                dialog.tocar(R.id.previaBranco)
                dialog.conferirBranco(false)
                dialog.tocar(R.id.previaBranco)
                dialog.conferirBranco(true)
                dialog.capturar("depois.png", ficha, termo)
                dialog.tocar(R.id.previaAplicar)
                aguardar("retorno da impressão") { retorno.get() != null }
                val copia = checkNotNull(retorno.get())
                check(copia.canonicalFile != original.canonicalFile && copia.name == original.name)
                conferir(copia, ficha, ficha.branca(), termo, instrucoes)
                val pasta = checkNotNull(copia.canonicalFile.parentFile)
                if (pasta.parentFile == activity.cacheDir.canonicalFile && pasta.name.startsWith("impressao_")) {
                    copia.delete()
                    pasta.delete()
                }
            } finally {
                ui { dialog.dismiss() }
            }
            retorno.set(null)
            val cancelar = ui { PreviaFrenteVerso.impressao(activity, original) { retorno.set(it) } }
            try {
                cancelar.conferirBranco(false)
                cancelar.tocar(R.id.previaVerso)
                cancelar.tocar(R.id.previaBranco)
                cancelar.conferirBranco(true)
                cancelar.tocar(R.id.previaCancelar)
                aguardar("cancelamento") { !cancelar.isShowing }
                check(retorno.get() == null) { "Cancelar disparou a impressão" }
            } finally {
                ui { cancelar.dismiss() }
            }
            if (isolado) verificarPopupProtocolo(activity)
        } finally {
            ui { activity.finish() }
        }
    }

    // Somente com -e previaUsuarioIsolado true. Não grava lista.json nem altera protocolos instalados.
    private fun verificarPopupProtocolo(activity: AboutActivity) {
        val id = "previa-${UUID.randomUUID()}"
        val dir = ProtocoloStore(activity).pastaDe(id)
        try {
            val a = Pagina(sintetico(dir, "ficha.pdf", ficha).name, nome = ficha.titulo)
            val b = Pagina(sintetico(dir, "termo.pdf", termo).name, nome = termo.titulo)
            val modelo = Protocolo(id, "Simulado", false, paginas = listOf(a, b),
                modeloInicial = ModeloFichaInicial.NENHUM)
            val retorno = AtomicReference<List<Pagina>>()
            val dialog = ui {
                PreviaFrenteVerso.protocolo(activity, modelo) { retorno.set(it); true }
            }
            try {
                aguardar("anexos na ordem inicial") {
                    dialog.mostra(R.id.previaFrente, ficha) && dialog.mostra(R.id.previaVerso, termo)
                }
                dialog.tocar(R.id.previaFrente)
                dialog.tocar(R.id.previaAbaixo)
                aguardar("anexos reordenados") {
                    dialog.mostra(R.id.previaFrente, termo) && dialog.mostra(R.id.previaVerso, ficha)
                }
                dialog.tocar(R.id.previaVerso)
                dialog.tocar(R.id.previaSempre)
                dialog.conferirBranco(true, automatico = true)
                dialog.capturar("protocolo.png", termo, ficha)
                dialog.tocar(R.id.previaAplicar)
                aguardar("aplicação do protocolo") { retorno.get() != null }
                check(retorno.get() == listOf(b, a.copy(iniciarNaFrente = true)))
            } finally {
                ui { dialog.dismiss() }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
