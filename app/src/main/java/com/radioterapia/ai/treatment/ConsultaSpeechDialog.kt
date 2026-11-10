package com.radioterapia.ai.treatment

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.radioterapia.ai.R
import com.radioterapia.ai.sync.PerfilSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/** Sair do resumo cancela a consulta. A chamada SMB em curso pode levar até o timeout para retornar. */
internal class ConsultaSpeechDialog(private val activity: PatientViewerActivity) {
    private val consulta = ConsultaSpeech(activity.applicationContext)
    private val escopo = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var dialogo: AlertDialog? = null
    private var operacao: Job? = null
    private var disponibilidade: Job? = null

    fun verificarDisponibilidade(nome: String, prontuario: String, atualizar: (ConsultaSpeech.Disponibilidade) -> Unit) {
        disponibilidade?.cancel()
        disponibilidade = escopo.launch {
            val estado = try {
                consulta.disponibilidade(nome, prontuario)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val online = withContext(Dispatchers.IO) { consulta.perfis().isNotEmpty() }
                ConsultaSpeech.Disponibilidade(online, emptyList())
            }
            atualizar(estado)
        }
    }

    fun abrir(nome: String, prontuario: String) {
        if (nome.isBlank() || prontuario.isBlank()) return
        escolherServidor { listar(it, nome, prontuario) }
    }

    fun abrirLocais(locais: List<ConsultaSpeech.Catalogo>) {
        when (locais.size) {
            0 -> mensagem(R.string.speech_local_empty)
            1 -> mostrarCatalogo(locais.single())
            else -> mostrar(AlertDialog.Builder(activity)
                .setTitle(R.string.speech_pick_server)
                .setItems(locais.map { it.paciente.perfil.nome }.toTypedArray()) { _, i -> mostrarCatalogo(locais[i]) }
                .setNegativeButton(R.string.cancel, null))
        }
    }

    fun copiar(nome: String, prontuario: String, atualizar: () -> Unit) {
        if (nome.isBlank() || prontuario.isBlank()) return
        escolherServidor(erro = R.string.speech_copy_error) { perfil ->
            executar({ consulta.copiar(perfil, nome, prontuario) }, erro = R.string.speech_copy_error) { resumo ->
                atualizar()
                val detalhes = activity.getString(R.string.speech_copy_done, resumo.copiados,
                    resumo.conflitos, resumo.falhas, resumo.ignorados)
                val mensagem = if (resumo.incompleto) {
                    "$detalhes\n${activity.getString(R.string.speech_copy_partial)}"
                } else detalhes
                mostrar(AlertDialog.Builder(activity).setTitle(R.string.speech_copy_recent).setMessage(mensagem)
                    .setPositiveButton(R.string.close, null))
            }
        }
    }

    private fun escolherServidor(erro: Int = R.string.speech_open_error, escolhido: (PerfilSync) -> Unit) {
        executar({ withContext(Dispatchers.IO) { consulta.perfis() } }, erro = erro) { perfis ->
            when (perfis.size) {
                0 -> mensagem(erro)
                1 -> escolhido(perfis.single())
                else -> mostrar(AlertDialog.Builder(activity)
                    .setTitle(R.string.speech_pick_server)
                    .setItems(perfis.map { it.nome }.toTypedArray()) { _, i -> escolhido(perfis[i]) }
                    .setNegativeButton(R.string.cancel, null))
            }
        }
    }

    fun fechar() {
        disponibilidade?.cancel()
        operacao?.cancel()
        removerDialogo()
    }

    fun destruir() {
        fechar()
        escopo.cancel()
    }

    private fun listar(perfil: PerfilSync, nome: String, prontuario: String) =
        executar({ consulta.listar(perfil, nome, prontuario) }) { catalogo ->
            if (catalogo == null) mensagem(R.string.speech_no_sessions) else mostrarCatalogo(catalogo)
        }

    private fun mostrarCatalogo(catalogo: ConsultaSpeech.Catalogo) {
        when (catalogo.sessoes.size) {
            0 -> mensagem(R.string.speech_no_sessions)
            1 -> abrirSessao(catalogo, catalogo.sessoes.single())
            else -> mostrarSessoes(catalogo)
        }
    }

    private fun mostrarSessoes(catalogo: ConsultaSpeech.Catalogo) {
        val sessoesPorDia = catalogo.sessoes.groupingBy { it.dia }.eachCount()
        val rotulos = catalogo.sessoes.map {
            if (sessoesPorDia[it.dia] == 1) it.dia else "${it.dia} · ${it.id.take(8)}"
        }
        mostrar(AlertDialog.Builder(activity)
            .setTitle(R.string.speech_open)
            .setItems(rotulos.toTypedArray()) { _, i -> abrirSessao(catalogo, catalogo.sessoes[i]) }
            .setNegativeButton(R.string.cancel, null))
    }

    private fun abrirSessao(catalogo: ConsultaSpeech.Catalogo, sessao: ProtocoloSpeech.Sessao) =
        executar({ consulta.abrir(catalogo.paciente, sessao) }) { (aberta, pagina) ->
            mostrarConteudo(catalogo, aberta, pagina, focarImagens = false)
        }

    private fun mostrarConteudo(catalogo: ConsultaSpeech.Catalogo, sessao: ConsultaSpeech.SessaoAberta,
                               pagina: ConsultaSpeech.Pagina, focarImagens: Boolean) {
        val conteudo = coluna().apply { setPadding(dp(16), dp(12), dp(16), dp(8)) }
        sessao.transcricao?.let { adicionarTexto(conteudo, R.string.speech_transcript, it) }
        sessao.notas?.let { adicionarTexto(conteudo, R.string.speech_notes, it) }
        if (sessao.transcricao == null && sessao.notas == null && sessao.imagens.isEmpty() &&
            sessao.pdfs.isEmpty() && !sessao.parcial) {
            conteudo.addView(texto(activity.getString(R.string.speech_empty_session)))
        }

        val voltarConteudo: () -> Unit = { mostrarConteudo(catalogo, sessao, pagina, focarImagens = false) }
        if (sessao.pdfs.isNotEmpty()) {
            botaoConteudo(conteudo, activity.getString(R.string.pdf_button)) {
                selecionarArquivo(sessao.pdfs, R.string.speech_pdf_item, voltarConteudo) { nome, voltar ->
                    abrirPdf(sessao, nome, 0, voltar)
                }
            }
        }
        val fotos = coluna()
        conteudo.addView(fotos)
        pagina.fotos.forEachIndexed { posicao, foto ->
            if (foto.imagem == null && foto.ocr == null) return@forEachIndexed
            val rotulo = activity.getString(R.string.speech_image, pagina.indice + posicao + 1)
            val card = card(fotos, rotulo)
            foto.imagem?.let { imagem ->
                val visao = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = rotulo
                    setImageBitmap(imagem)
                }
                card.addView(visao, LinearLayout.LayoutParams(-1, dp(240)))
            }
            foto.ocr?.let {
                card.addView(texto(activity.getString(R.string.speech_ocr), titulo = true))
                card.addView(texto(it))
            }
        }
        if (sessao.parcial || pagina.parcial) {
            conteudo.addView(texto(activity.getString(R.string.speech_content_unavailable)))
        }

        val tamanho = ConsultaSpeech.IMAGENS_POR_PAGINA
        if (sessao.imagens.size > tamanho) {
            val acoes = LinearLayout(activity)
            if (pagina.indice > 0) adicionarAcao(acoes, R.string.back) {
                carregarPagina(catalogo, sessao, pagina.indice - tamanho)
            }
            if (pagina.indice + tamanho < sessao.imagens.size) {
                adicionarAcao(acoes, R.string.speech_more_images) {
                    carregarPagina(catalogo, sessao, pagina.indice + tamanho)
                }
            }
            conteudo.addView(acoes)
        }

        val scroll = ScrollView(activity).apply { addView(conteudo) }
        val builder = AlertDialog.Builder(activity)
            .setTitle(sessao.sessao.dia)
            .setView(scroll)
            .setPositiveButton(R.string.close, null)
        if (catalogo.sessoes.size > 1) builder.setNeutralButton(R.string.back) { _, _ -> mostrarSessoes(catalogo) }
        mostrar(builder)
        if (focarImagens) scroll.post { scroll.scrollTo(0, fotos.top) }
    }

    private fun carregarPagina(catalogo: ConsultaSpeech.Catalogo, sessao: ConsultaSpeech.SessaoAberta, indice: Int) =
        executar({ consulta.pagina(sessao, indice) }) { pagina ->
            mostrarConteudo(catalogo, sessao, pagina, focarImagens = true)
        }

    private fun botaoConteudo(destino: LinearLayout, rotulo: String, acao: () -> Unit) {
        val botao = Button(activity).apply {
            text = rotulo
            isAllCaps = false
            setOnClickListener { acao() }
        }
        destino.addView(botao, LinearLayout.LayoutParams(-1, -2))
    }

    private fun selecionarArquivo(nomes: List<String>, rotulo: Int, voltar: () -> Unit,
                                  abrir: (String, () -> Unit) -> Unit) {
        if (nomes.size == 1) {
            abrir(nomes.single(), voltar)
            return
        }
        val rotulos = nomes.indices.map { activity.getString(rotulo, it + 1) }
        mostrar(AlertDialog.Builder(activity).setTitle(R.string.speech_open)
            .setItems(rotulos.toTypedArray()) { _, i -> abrir(nomes[i], voltar) }
            .setNegativeButton(R.string.back) { _, _ -> voltar() })
    }

    private data class PaginaPdf(val bitmap: Bitmap, val paginas: Int)

    private fun abrirPdf(sessao: ConsultaSpeech.SessaoAberta, nome: String, indice: Int, voltar: () -> Unit) {
        executar({
            val arquivo = consulta.arquivoLocal(sessao, nome)
            withContext(Dispatchers.IO) {
                val descritor = ParcelFileDescriptor.open(arquivo, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = try { PdfRenderer(descritor) } catch (e: Exception) {
                    descritor.close()
                    throw e
                }
                renderer.use { pdf ->
                    pdf.openPage(indice).use { pagina ->
                        val escala = 1440f / maxOf(pagina.width, pagina.height).coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap((pagina.width * escala).roundToInt().coerceAtLeast(1),
                            (pagina.height * escala).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        pagina.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        PaginaPdf(bitmap, pdf.pageCount)
                    }
                }
            }
        }, erro = R.string.pdf_open_error) { pagina ->
            val rotulo = activity.getString(R.string.pdf_page, indice + 1)
            val conteudo = coluna()
            val visual = ImageView(activity).apply {
                adjustViewBounds = true
                maxHeight = (activity.resources.displayMetrics.heightPixels * 0.60f).roundToInt()
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = rotulo
                setImageBitmap(pagina.bitmap)
            }
            conteudo.addView(visual, LinearLayout.LayoutParams(-1, -2))
            val acoes = LinearLayout(activity)
            if (indice > 0) adicionarAcao(acoes, R.string.back) { abrirPdf(sessao, nome, indice - 1, voltar) }
            if (indice + 1 < pagina.paginas) adicionarAcao(acoes, R.string.next) {
                abrirPdf(sessao, nome, indice + 1, voltar)
            }
            conteudo.addView(acoes)
            mostrar(AlertDialog.Builder(activity).setTitle(rotulo).setView(conteudo)
                .setPositiveButton(R.string.close) { _, _ -> voltar() })
        }
    }

    private fun adicionarAcao(destino: LinearLayout, rotulo: Int, acao: () -> Unit) {
        val botao = Button(activity).apply {
            setText(rotulo)
            setOnClickListener { acao() }
        }
        destino.addView(botao, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun adicionarTexto(destino: LinearLayout, rotulo: Int, valor: String) {
        card(destino, activity.getString(rotulo)).addView(texto(valor))
    }

    private fun card(destino: LinearLayout, titulo: String): LinearLayout {
        val card = coluna().apply {
            setBackgroundColor(activity.getColor(R.color.bg_card))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(texto(titulo, titulo = true))
        }
        destino.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        return card
    }

    private fun coluna() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun texto(valor: String, titulo: Boolean = false) = TextView(activity).apply {
        text = valor
        textSize = if (titulo) 16f else 15f
        setTextColor(activity.getColor(R.color.text_primary))
        if (titulo) setTypeface(null, Typeface.BOLD)
    }

    private fun mensagem(rotulo: Int) {
        mostrar(AlertDialog.Builder(activity)
            .setTitle(R.string.speech_open)
            .setMessage(rotulo)
            .setPositiveButton(R.string.close, null))
    }

    private fun <T> executar(acao: suspend () -> T, erro: Int = R.string.speech_open_error, sucesso: (T) -> Unit) {
        operacao?.cancel()
        val progresso = FrameLayout(activity).apply {
            minimumHeight = dp(72)
            addView(ProgressBar(activity), FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        }
        mostrar(AlertDialog.Builder(activity).setTitle(R.string.loading).setView(progresso)
            .setNegativeButton(R.string.cancel, null))
        operacao = escopo.launch {
            val resultado = try {
                acao()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ConsultaSpeech.Conflito) {
                mensagem(R.string.speech_conflito)
                return@launch
            } catch (_: Exception) {
                mensagem(erro)
                return@launch
            }
            sucesso(resultado)
        }
    }

    private fun mostrar(builder: AlertDialog.Builder) {
        removerDialogo()
        val atual = builder.create()
        dialogo = atual
        atual.setOnDismissListener {
            if (dialogo === atual) {
                dialogo = null
                operacao?.cancel()
            }
        }
        atual.show()
    }

    private fun removerDialogo() {
        val anterior = dialogo
        dialogo = null
        anterior?.setOnDismissListener(null)
        anterior?.dismiss()
    }

    private fun dp(valor: Int) = (valor * activity.resources.displayMetrics.density + 0.5f).toInt()
}
