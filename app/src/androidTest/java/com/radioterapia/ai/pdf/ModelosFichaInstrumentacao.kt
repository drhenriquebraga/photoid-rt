package com.radioterapia.ai.pdf

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.protocolo.ModeloFichaInicial
import com.radioterapia.ai.protocolo.ProtocoloStore
import com.radioterapia.ai.rubricario.RubricarioStore
import com.radioterapia.ai.util.TimeOutStore
import java.io.File
import java.util.Date
import java.util.Locale

/** Exercita o renderer do APK com arquivos sintéticos, em pasta e preferências isoladas. */
internal object ModelosFichaInstrumentacao {
    fun executar(contexto: Context): String {
        val pasta = File(contexto.filesDir, "modelos-painel-03-smoke").apply { mkdirs() }
        val locale = Configuration(contexto.resources.configuration).apply { setLocale(Locale("pt", "BR")) }
        val ctx = object : ContextWrapper(contexto.createConfigurationContext(locale)) {
            override fun getFilesDir(): File = pasta
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("modelos_painel_03_smoke_$name", mode)
        }
        AppConfig(ctx).printerDuplexMode = "simplex"
        AppConfig(ctx).pdfIncluiTimeOut = false
        AppConfig(ctx).rubricarioAtivo = true
        AppConfig(ctx).rubricarioCargos = "Medicina = CRM\nFísica médica = CNEN\nTécnica = CRT"
        cadastrarEquipeFicticia(ctx)
        criarLogo(File(pasta, "logo_empresa.png"))
        val fotos = (0..5).map { i ->
            File(pasta, "demo-$i.jpg").also { criarImagem(it, i) }
        }
        val rotulos = listOf("Rosto", "Etiqueta", "Posicionamento.1", "Posicionamento.2", "Posicionamento.3", "Acessório.1")
        val dados = PdfBuilder.DadosCabecalho(
            "Pessoa Exemplo", "14/03/1970", "DEMO-024", emptyList(), Date(1794045600000L),
            1, "Clínica Modelo · Demonstração", medicoAssistente = "Equipe de demonstração"
        )
        val timeout = PdfBuilder.DadosTimeOut(
            "Equipe de demonstração", "Sítio de exemplo", true, false, fotos.first(),
            "Acelerador de exemplo", "NAO", 25
        )
        val store = ProtocoloStore(ctx)
        val modelos = linkedMapOf(
            ModeloFichaInicial.PADRAO to "00-padrao",
            ModeloFichaInicial.PAINEL to "03-painel-paisagem",
            ModeloFichaInicial.PAINEL_RETRATO to "03b-painel-retrato"
        )
        val observacoesExemplo = listOf(
            "Documento de exemplo com dados inventados.",
            "Apoios e posicionamento ilustrados nas fotos.",
            "Registro fictício da simulação para revisar a ficha impressa.",
            "Última linha da observação de exemplo."
        ).joinToString("\n")
        fun gerar(nome: String, id: String, to: PdfBuilder.DadosTimeOut? = timeout,
                  paisagem: Boolean = false, larguraEtiqueta: Int = 60, alturaEtiqueta: Int = 30,
                  observacoes: String = observacoesExemplo) =
            PdfBuilder.gerarFolhaPosicionamento(ctx, dados, fotos, File(pasta, "$nome.pdf"),
                rotulos = rotulos, timeOut = to, landscape = paisagem,
                etiquetaLarguraMm = larguraEtiqueta, etiquetaAlturaMm = alturaEtiqueta,
                observacoes = observacoes, protocoloId = id)
        for ((modelo, nome) in modelos) {
            val id = "teste_${modelo.id}"
            check(store.salvar(ProtocoloStore.Protocolo(id, nome, false, modeloInicial = modelo)))
            check(PdfBuilder.modeloExigeTimeOut(ctx, id) == modelo.ajustavel)
            val tamanhos = paginas(gerar(nome, id, paisagem = modelo == ModeloFichaInicial.PAINEL_RETRATO))
            check(tamanhos.size == if (modelo.ajustavel) 4 else 3) { "$nome: $tamanhos" }
            if (modelo == ModeloFichaInicial.PAINEL || modelo == ModeloFichaInicial.PAINEL_RETRATO) {
                val fotosEmPaisagem = modelo == ModeloFichaInicial.PAINEL
                check(tamanhos[0] == (if (fotosEmPaisagem) 842 to 595 else 595 to 842)) { "$nome: $tamanhos" }
                check(tamanhos[1] == (595 to 842)) { "$nome: $tamanhos" }
                check(tamanhos[2] == tamanhos[0]) { "$nome: $tamanhos" }
            }
        }
        val painel = store.obter("teste_painel_retrato")!!
        val calibracao = ProtocoloStore.Posicao(etqXmm = 20f, etqYmm = 31f, logoAtivo = true,
            logoXmm = 16f, logoYmm = 34f)
        check(store.salvar(painel.copy(ajustesIniciais = mapOf(
            painel.modeloInicial.chavePosicao(ModeloFichaInicial.TIPO_FOTOS) to calibracao))))
        check(store.obter(painel.id)?.posicaoInicial(ModeloFichaInicial.TIPO_FOTOS) == calibracao)
        val calibrado = gerar("05-painel-calibrado", painel.id)
        check(paginas(calibrado) == paginas(File(pasta, "03b-painel-retrato.pdf")))
        check(paginas(gerar("06-timeout-preferencia-desligada", painel.id, null)).size >= 3)
        val tresRiscos = timeout.copy(precaucaoContato = true, alergia = "SIM")
        check(paginas(gerar("00a-padrao-tres-riscos", "teste_padrao", tresRiscos)).size == 3)
        check(paginas(gerar("00b-padrao-etiqueta-grande", "teste_padrao", tresRiscos,
            larguraEtiqueta = 95, alturaEtiqueta = 50)).size == 3)
        check(paginas(gerar("03c-painel-tres-riscos", painel.id, tresRiscos)).size == 4)
        val obsExtensa = (1..160).joinToString(" ") { "Nota${it.toString().padStart(3, '0')} de observação fictícia." }
        check(paginas(gerar("03d-painel-observacoes-longas", painel.id, observacoes = obsExtensa)).size >= 4)

        val idProprio = "teste_proprio"
        val idNenhum = "teste_nenhum"
        val abertura = ProtocoloStore.Pagina("abertura.pdf", logoAtivo = true)
        val final = ProtocoloStore.Pagina("final.pdf")
        criarPdf(store.pastaDe(idProprio).resolve(abertura.arquivo), "PDF PRÓPRIO · ABERTURA")
        criarPdf(store.pastaDe(idProprio).resolve(final.arquivo), "PÁGINA FINAL DO PROTOCOLO")
        criarPdf(store.pastaDe(idNenhum).resolve(final.arquivo), "FICHA COMPLETA DA CLÍNICA")
        check(store.salvar(ProtocoloStore.Protocolo(idProprio, "PDF próprio", false, paginas = listOf(final),
            modeloInicial = ModeloFichaInicial.PDF_PROPRIO, paginasIniciais = listOf(abertura))))
        check(store.salvar(ProtocoloStore.Protocolo(idNenhum, "Nenhum", false, paginas = listOf(final),
            modeloInicial = ModeloFichaInicial.NENHUM)))
        check(paginas(gerar("07-pdf-proprio", idProprio)).size == 2)
        check(paginas(gerar("08-nenhum", idNenhum)).size == 1)
        val dadosSalvos = File(pasta, "dados-sinteticos").apply { mkdirs() }
        check(TimeOutStore.gravarProtocolo(dadosSalvos, 1, idNenhum))
        check(TimeOutStore.ler(dadosSalvos, 1) == null)
        check(TimeOutStore.lerProtocolo(dadosSalvos, 1) == idNenhum)
        val corrompido = File(pasta, "09-pdf-invalido.pdf")
        if (corrompido.exists()) check(corrompido.delete())
        store.pastaDe(idProprio).resolve(abertura.arquivo).writeText("não é um PDF")
        check(runCatching { gerar("09-pdf-invalido", idProprio) }.isFailure && !corrompido.exists())
        val finalCorrompido = ProtocoloStore.Pagina("final-invalido.pdf")
        store.pastaDe(idNenhum).resolve(finalCorrompido.arquivo).writeText("não é um PDF")
        val nenhum = store.obter(idNenhum)!!
        check(store.salvar(nenhum.copy(paginas = nenhum.paginas + finalCorrompido)))
        val parcial = File(pasta, "10-ficha-incompleta.pdf")
        if (parcial.exists()) check(parcial.delete())
        check(runCatching { gerar("10-ficha-incompleta", idNenhum) }.isFailure && !parcial.exists())
        return "Padrão com equipe no rubricário, dois painéis, Time-out, calibração, PDF próprio e Nenhum verificados"
    }

    private fun cadastrarEquipeFicticia(contexto: Context) {
        val equipe = RubricarioStore(contexto)
        val cargos = listOf("Medicina", "Física médica", "Técnica")
        for ((i, cargo) in cargos.withIndex()) {
            val marca = Bitmap.createBitmap(180, 68, Bitmap.Config.ARGB_8888)
            try {
                val deslocamento = i * 4f
                val traço = Path().apply {
                    moveTo(18f, 52f - deslocamento)
                    cubicTo(43f, 50f, 45f, 10f + deslocamento, 68f, 23f)
                    cubicTo(85f, 33f, 71f, 61f, 109f, 39f - deslocamento)
                    quadTo(125f, 22f + deslocamento, 157f, 34f)
                }
                Canvas(marca).drawPath(traço, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xff383838.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = 3.5f
                    strokeCap = Paint.Cap.ROUND
                })
                check(equipe.salvar("equipe-demo-${i + 1}", cargo, "Profissional Exemplo ${i + 1}",
                    "DEMO-0${i + 1}", marca) != null)
            } finally {
                marca.recycle()
            }
        }
    }

    private fun paginas(arquivo: File): List<Pair<Int, Int>> =
        PdfRenderer(ParcelFileDescriptor.open(arquivo, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            (0 until pdf.pageCount).map { i -> pdf.openPage(i).use { it.width to it.height } }
        }

    private fun criarPdf(arquivo: File, titulo: String) {
        val doc = PdfDocument()
        try {
            val folha = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
            folha.canvas.drawText(titulo, 56f, 175f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 23f })
            doc.finishPage(folha)
            arquivo.outputStream().use(doc::writeTo)
        } finally {
            doc.close()
        }
    }

    private fun criarLogo(arquivo: File) {
        val bmp = Bitmap.createBitmap(320, 125, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff383838.toInt() }
        c.drawRoundRect(0f, 0f, 320f, 125f, 19f, 19f, p)
        p.color = Color.WHITE
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 38f
        c.drawText("CLÍNICA MODELO", 15f, 73f, p)
        arquivo.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun criarImagem(arquivo: File, i: Int) {
        val bmp = Bitmap.createBitmap(if (i == 0) 460 else 640, 440, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(listOf(0xffcccccc, 0xfff2f2f2, 0xffd3d3d3, 0xffdddddd, 0xffc2c2c2, 0xffe1e1e1)[i].toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        when (i) {
            0 -> {
                p.color = 0xff585858.toInt()
                c.drawOval(83f, 273f, 377f, 506f, p)
                p.color = 0xffa9a9a9.toInt()
                c.drawOval(155f, 67f, 305f, 283f, p)
                p.color = 0xff424242.toInt()
                c.drawOval(158f, 59f, 301f, 140f, p)
            }
            1 -> {
                p.color = Color.WHITE
                c.drawRect(58f, 76f, 585f, 357f, p)
                p.color = 0xff292929.toInt()
                p.typeface = Typeface.DEFAULT_BOLD
                p.textSize = 44f
                c.drawText("PESSOA EXEMPLO", 95f, 155f, p)
                p.textSize = 29f
                c.drawText("DEMO-024   ·   14/03/1970", 95f, 210f, p)
                for (j in 0..47) c.drawRect(97f + j * 9, 242f, 100f + j * 9 + j % 4, 309f, p)
            }
            else -> {
                c.save()
                c.rotate((i - 3) * 11f, 320f, 220f)
                p.color = 0xff484848.toInt()
                c.drawRoundRect(60f, 166f, 580f, 306f, 23f, 23f, p)
                p.color = 0xffaaaaaa.toInt()
                c.drawOval(93f, 185f, 196f, 285f, p)
                p.color = 0xff818181.toInt()
                c.drawRoundRect(184f, 190f, 510f, 276f, 34f, 34f, p)
                p.color = 0xffe9e9e9.toInt()
                c.drawRoundRect(267f, 221f, 383f, 253f, 12f, 12f, p)
                c.restore()
                p.color = 0xff606060.toInt()
                p.strokeWidth = 2f
                c.drawLine(320f, 130f, 320f, 316f, p)
            }
        }
        p.color = 0xff424242.toInt()
        p.textSize = 19f
        p.typeface = Typeface.DEFAULT_BOLD
        c.drawText("ILUSTRAÇÃO SINTÉTICA  ·  0${i + 1}", 27f, 413f, p)
        arquivo.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
        bmp.recycle()
    }
}
