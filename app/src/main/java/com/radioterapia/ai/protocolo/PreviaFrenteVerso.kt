package com.radioterapia.ai.protocolo

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.BaseActivity
import com.radioterapia.ai.R
import com.radioterapia.ai.pdf.PdfBuilder
import com.radioterapia.ai.pdf.PdfPaginas
import com.radioterapia.ai.protocolo.ProtocoloStore.Pagina
import com.radioterapia.ai.protocolo.ProtocoloStore.Protocolo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

internal object PreviaFrenteVerso {
    // O serviço do Android e o pen-drive podem ler a cópia depois de fechar a
    // janela. A limpeza posterior só alcança as pastas temporárias desta prévia.
    private val pastaDeCopia = Regex("impressao_[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")

    private fun limparAntigas(cache: File) {
        val limite = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        cache.listFiles()?.forEach { pasta ->
            if (pastaDeCopia.matches(pasta.name) && pasta.isDirectory && pasta.lastModified() < limite) {
                pasta.listFiles()?.filter { it.isFile && it.lastModified() < limite }?.forEach { it.delete() }
                pasta.delete()
            }
        }
    }

    fun protocolo(activity: BaseActivity, protocolo: Protocolo, aoAplicar: (List<Pagina>) -> Boolean): Dialog =
        Janela(activity, protocolo = protocolo, aoAplicar = aoAplicar).abrir()

    fun impressao(activity: BaseActivity, pdf: File, aoContinuar: (File) -> Unit): Dialog =
        Janela(activity, pdf = pdf, aoContinuar = aoContinuar).abrir()

    private class Janela(
        val activity: BaseActivity,
        val protocolo: Protocolo? = null,
        val pdf: File? = null,
        val aoAplicar: ((List<Pagina>) -> Boolean)? = null,
        val aoContinuar: ((File) -> Unit)? = null
    ) {
        private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val dialogo = Dialog(activity)
        private val vista = activity.layoutInflater.inflate(R.layout.dialog_previa_frente_verso, null)
        private val lista = vista.findViewById<RecyclerView>(R.id.previaLista)
        private val layout = LinearLayoutManager(activity)
        private val adaptador = FolhasPreviaAdapter(escopo) { indice ->
            selecionado = indice
            atualizar()
        }
        private val carregando = vista.findViewById<View>(R.id.previaCarregando)
        private val aplicar = vista.findViewById<Button>(R.id.previaAplicar)
        private val cancelar = vista.findViewById<Button>(R.id.previaCancelar)
        private val edicao = vista.findViewById<View>(R.id.previaEdicao)
        private val acima = vista.findViewById<Button>(R.id.previaAcima)
        private val abaixo = vista.findViewById<Button>(R.id.previaAbaixo)
        private val sempre = vista.findViewById<CheckBox>(R.id.previaSempre)
        private val branco = vista.findViewById<Button>(R.id.previaBranco)
        private val selecionada = vista.findViewById<TextView>(R.id.previaSelecionada)
        private var selecionado = 0
        private lateinit var ordem: OrdemPrevia
        private val amostra = File(activity.cacheDir, "abertura_${UUID.randomUUID()}.pdf")

        fun abrir(): Dialog {
            val exemplo = protocolo != null && protocolo.modeloInicial != ModeloFichaInicial.NENHUM &&
                protocolo.modeloInicial != ModeloFichaInicial.PDF_PROPRIO
            vista.findViewById<TextView>(R.id.previaDescricao).text = when {
                pdf != null -> activity.getString(R.string.prot_previa_impressao)
                protocolo?.paginas.isNullOrEmpty() -> activity.getString(R.string.prot_previa_nao_salva)
                exemplo -> activity.getString(R.string.prot_previa_exemplo) + " " +
                    activity.getString(R.string.prot_previa_selecione)
                else -> activity.getString(R.string.prot_previa_selecione)
            }
            lista.layoutManager = layout
            lista.adapter = adaptador
            lista.itemAnimator = null
            cancelar.setOnClickListener { dialogo.dismiss() }
            acima.setOnClickListener { mover(-1) }
            abaixo.setOnClickListener { mover(1) }
            sempre.setOnClickListener {
                ordem.iniciarNaFrente(selecionado, sempre.isChecked)
                atualizar(revelar = true)
            }
            branco.setOnClickListener {
                ordem.alternarBranco(selecionado)
                atualizar(revelar = true)
            }
            aplicar.setOnClickListener {
                if (pdf != null) continuar(pdf)
                else if (aoAplicar?.invoke(ordem.itens.map { requireNotNull(it.anexo) }) == true) dialogo.dismiss()
            }
            if (pdf != null) {
                aplicar.setText(R.string.prot_previa_continuar)
                acima.visibility = View.GONE
                abaixo.visibility = View.GONE
                sempre.visibility = View.GONE
                vista.findViewById<View>(R.id.previaDica).visibility = View.GONE
            }
            val ciclo = LifecycleEventObserver { _, evento ->
                if (evento == Lifecycle.Event.ON_DESTROY) dialogo.dismiss()
            }
            activity.lifecycle.addObserver(ciclo)
            dialogo.setOnDismissListener {
                activity.lifecycle.removeObserver(ciclo)
                lista.adapter = null
                escopo.cancel()
                amostra.delete()
            }
            exibir()
            escopo.launch {
                try {
                    ordem = withContext(Dispatchers.IO) { preparar() }
                    if (!dialogo.isShowing) return@launch
                    carregando.visibility = View.GONE
                    if (ordem.itens.isEmpty()) {
                        cancelar.setText(R.string.close)
                        aplicar.visibility = View.GONE
                    } else {
                        edicao.visibility = View.VISIBLE
                        aplicar.isEnabled = true
                    }
                    atualizar(revelar = protocolo != null)
                } catch (erro: IOException) {
                    Toast.makeText(activity, erro.message, Toast.LENGTH_LONG).show()
                    dialogo.dismiss()
                } finally {
                    // Se a janela fechou antes de gerar o exemplo, ele pode ter
                    // terminado de ser gravado depois do primeiro delete().
                    if (!dialogo.isShowing) amostra.delete()
                }
            }
            return dialogo
        }

        private fun exibir() {
            val cfg = activity.resources.configuration
            val densidade = activity.resources.displayMetrics.density
            val altura = (minOf(960f, cfg.screenHeightDp * .94f) * densidade).toInt()
            val lateral = cfg.screenHeightDp < 540 && cfg.screenWidthDp >= 550
            val largura = (minOf(cfg.screenWidthDp * 0.96f, if (lateral) 940f else 720f) * densidade).toInt()
            val controles = vista.findViewById<View>(R.id.previaControles)
            if (lateral) {
                vista.findViewById<LinearLayout>(R.id.previaConteudo).orientation = LinearLayout.HORIZONTAL
                vista.findViewById<View>(R.id.previaDocumento).layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                controles.layoutParams = LinearLayout.LayoutParams((largura * .41f).toInt(),
                    LinearLayout.LayoutParams.MATCH_PARENT).apply { marginStart = (8 * densidade).toInt() }
            } else {
                // Mesmo com fonte ampliada, a lista precisa conservar espaço para rolar.
                controles.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    if (v.height > altura / 2) v.layoutParams = v.layoutParams.apply { height = altura / 2 }
                }
            }
            dialogo.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialogo.setContentView(vista)
            dialogo.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dialogo.show()
            dialogo.window?.setLayout(largura, altura)
        }

        private fun preparar(): OrdemPrevia {
            limparAntigas(activity.cacheDir)
            val abertura = mutableListOf<FacePrevia>()
            val grupos = mutableListOf<GrupoPrevia>()
            fun falha(id: Int): Nothing = throw IOException(activity.getString(id))
            val contagens = mutableMapOf<File, Int>()
            fun contar(arquivo: File) = contagens.getOrPut(arquivo) {
                PdfPaginas.contar(arquivo).takeIf { it > 0 } ?: falha(R.string.pdf_open_error)
            }
            if (pdf != null) {
                repeat(contar(pdf)) { i ->
                    val face = FacePrevia(pdf, i, null, activity.getString(R.string.prot_previa_original, i + 1))
                    grupos.add(GrupoPrevia(listOf(face)))
                }
            } else if (protocolo != null) {
                val store = ProtocoloStore(activity)
                fun ler(pagina: Pagina, nome: String): List<FacePrevia> {
                    val frente = store.arquivoPagina(protocolo, pagina) ?: falha(R.string.prot_pdf_ilegivel)
                    val verso = store.arquivoVerso(protocolo, pagina)
                    if (pagina.verso.isNotBlank() && verso == null) falha(R.string.prot_pdf_ilegivel)
                    val arquivos = listOfNotNull(frente, verso)
                    val total = arquivos.sumOf { contar(it) }
                    return buildList {
                        for (arq in arquivos) repeat(contar(arq)) { i ->
                            val titulo = if (total == 1) nome else
                                activity.getString(R.string.prot_previa_posicao, nome, size + 1)
                            add(FacePrevia(arq, i, null, titulo))
                        }
                    }
                }
                when (protocolo.modeloInicial) {
                    ModeloFichaInicial.NENHUM -> if (protocolo.paginas.isEmpty()) falha(R.string.prot_inicio_sem_finais)
                    ModeloFichaInicial.PDF_PROPRIO -> {
                        if (protocolo.paginasIniciais.isEmpty()) falha(R.string.prot_inicio_sem_pdf)
                        for (pagina in protocolo.paginasIniciais) {
                            if (ProtocoloRenderer.precisaFolhaEmBranco(abertura.size + 1, pagina.verso.isNotBlank())) {
                                abertura.add(FacePrevia(null, 0, null, activity.getString(R.string.prot_previa_auto)))
                            }
                            abertura += ler(pagina, pagina.nome.ifBlank { activity.getString(R.string.prot_inicio_titulo) })
                        }
                    }
                    else -> {
                        try {
                            PdfBuilder.gerarAberturaPrevia(activity, protocolo, amostra)
                        } catch (_: Exception) { falha(R.string.pdf_open_error) }
                        val painel = protocolo.modeloInicial.ajustavel
                        val timeout = AppConfig(activity).pdfIncluiTimeOut
                        repeat(contar(amostra)) { i ->
                            val titulo = when {
                                i == 0 && painel -> R.string.pdf_ficha_tecnica
                                i == 0 && !timeout -> R.string.prot_inicio_fotos
                                i == 0 || (i == 1 && painel) -> R.string.prot_inicio_timeout
                                i == 1 && timeout -> R.string.prot_inicio_fotos
                                else -> R.string.prot_rubricario
                            }
                            abertura.add(FacePrevia(amostra, i, null, activity.getString(titulo)))
                        }
                    }
                }
                protocolo.paginas.forEachIndexed { i, pagina ->
                    val nome = pagina.nome.ifBlank { activity.getString(R.string.prot_previa_anexo, i + 1) }
                    grupos.add(GrupoPrevia(ler(pagina, nome), pagina))
                }
            }
            return OrdemPrevia(abertura, grupos, "",
                activity.getString(R.string.prot_previa_auto))
        }

        private fun mover(delta: Int) {
            if (selecionado + delta !in ordem.itens.indices) return
            ordem.mover(selecionado, delta)
            selecionado += delta
            atualizar(revelar = true)
        }

        private fun atualizar(revelar: Boolean = false) {
            val faces = ordem.faces()
            val grupo = ordem.itens.getOrNull(selecionado)
            adaptador.mostrar(faces, grupo?.let { selecionado })
            if (grupo == null) return
            val inicio = faces.indexOfFirst { it.alvo == selecionado }
            val anexo = grupo.anexo
            val manual = anexo?.brancoAntes ?: grupo.branco
            val automatico = faces[inicio].arquivo == null && !manual
            selecionada.text = grupo.faces.first().nome
            sempre.isChecked = anexo?.iniciarNaFrente == true
            fun habilitar(botao: Button, ativo: Boolean) {
                botao.isEnabled = ativo
                botao.alpha = if (ativo) 1f else .45f
            }
            habilitar(acima, selecionado > 0)
            habilitar(abaixo, selecionado < ordem.itens.lastIndex)
            branco.setText(if (manual) R.string.prot_previa_retirar else R.string.prot_previa_inserir)
            branco.visibility = if (sempre.isChecked || automatico) View.GONE else View.VISIBLE
            if (revelar) layout.scrollToPositionWithOffset(inicio / 2, 0)
        }

        private fun continuar(original: File) {
            val brancos = ordem.brancosParaImpressao()
            if (brancos.isEmpty()) {
                dialogo.dismiss()
                aoContinuar?.invoke(original)
                return
            }
            aplicar.isEnabled = false
            edicao.visibility = View.GONE
            lista.visibility = View.INVISIBLE
            carregando.visibility = View.VISIBLE
            escopo.launch {
                // O nome original mantém a marca de frente e verso e o nome de entrega.
                val pasta = File(activity.cacheDir, "impressao_${UUID.randomUUID()}")
                val destino = File(pasta, original.name)
                var entregue = false
                try {
                    val copia = withContext(Dispatchers.IO) {
                        if (pasta.mkdir()) PdfPaginas.comBrancos(original, brancos, destino) else null
                    }
                    if (!dialogo.isShowing) return@launch
                    if (copia != null) {
                        entregue = true
                        dialogo.dismiss()
                        aoContinuar?.invoke(copia)
                    } else {
                        Toast.makeText(activity, R.string.print_pages_fail, Toast.LENGTH_LONG).show()
                        aplicar.isEnabled = true
                        edicao.visibility = View.VISIBLE
                        lista.visibility = View.VISIBLE
                        carregando.visibility = View.GONE
                    }
                } finally {
                    if (!entregue) {
                        destino.delete()
                        pasta.delete()
                    }
                }
            }
        }
    }
}
