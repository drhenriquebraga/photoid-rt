package com.radioterapia.ai.protocolo

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.R
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Cada linha representa uma folha física. Só as faces visíveis pedem miniaturas. */
internal class FolhasPreviaAdapter(
    private val escopo: CoroutineScope,
    private val selecionar: (Int) -> Unit
) : RecyclerView.Adapter<FolhasPreviaAdapter.Folha>() {

    private var faces: List<FacePrevia> = emptyList()
    private var selecionada: Int? = null

    // O arquivo e o índice original não mudam quando o usuário desloca a página.
    private data class Chave(val arquivo: File, val indice: Int)
    private val cache = object : LruCache<Chave, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Chave, value: Bitmap) = value.allocationByteCount
    }
    private val leitura = Mutex()

    fun mostrar(faces: List<FacePrevia>, selecionada: Int?) {
        this.faces = faces.toList()
        this.selecionada = selecionada
        notifyDataSetChanged()
    }

    override fun getItemCount() = (faces.size + 1) / 2

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Folha =
        Folha(LayoutInflater.from(parent.context).inflate(R.layout.item_previa_folha, parent, false))

    override fun onBindViewHolder(holder: Folha, position: Int) = holder.mostrar(position)

    override fun onViewRecycled(holder: Folha) {
        holder.liberar()
        super.onViewRecycled(holder)
    }

    inner class Folha(view: View) : RecyclerView.ViewHolder(view) {
        private val titulo = view.findViewById<TextView>(R.id.previaFolha)
        private val frente = Lado(view.findViewById(R.id.previaFrente), R.string.prot_face_frente)
        private val verso = Lado(view.findViewById(R.id.previaVerso), R.string.prot_face_verso)

        fun mostrar(posicao: Int) {
            titulo.text = itemView.context.getString(R.string.prot_previa_folha, posicao + 1)
            frente.mostrar(posicao * 2)
            verso.mostrar(posicao * 2 + 1)
        }

        fun liberar() {
            frente.liberar()
            verso.liberar()
        }
    }

    private inner class Lado(private val bloco: View, rotulo: Int) {
        private val lado = bloco.context.getString(rotulo)
        private val titulo = bloco.findViewById<TextView>(R.id.previaLado)
        private val imagem = bloco.findViewById<ImageView>(R.id.previaImagem)
        private val aviso = bloco.findViewById<TextView>(R.id.previaAviso)
        private val corAviso = aviso.currentTextColor
        private val nome = bloco.findViewById<TextView>(R.id.previaNome)
        private var tarefa: Job? = null
        private var atual: FacePrevia? = null

        init {
            val recursos = bloco.resources
            val alturaDp = when {
                recursos.configuration.screenHeightDp < 480 -> 100
                recursos.configuration.screenHeightDp >= 700 &&
                    recursos.configuration.screenWidthDp >= 600 -> 190
                else -> 154
            }
            val altura = (alturaDp * recursos.displayMetrics.density).roundToInt()
            bloco.findViewById<FrameLayout>(R.id.previaQuadro).layoutParams.height = altura
            // O aviso central também representa o papel quando a página é branca.
            aviso.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
            aviso.setWidth((altura * 0.707f).roundToInt())
        }

        fun liberar() {
            tarefa?.cancel()
            tarefa = null
            atual = null
            imagem.setImageDrawable(null)
            bloco.setOnClickListener(null)
        }

        fun mostrar(indiceFisico: Int) {
            liberar()
            val face = faces.getOrNull(indiceFisico)
            atual = face
            val alvo = face?.alvo
            if (alvo != null) bloco.setOnClickListener { selecionar(alvo) }
            bloco.isClickable = alvo != null
            bloco.isFocusable = alvo != null
            bloco.isSelected = alvo != null && alvo == selecionada
            bloco.setBackgroundResource(if (bloco.isSelected) R.drawable.bg_bloco_selecionado
                else R.drawable.bg_bloco_normal)
            titulo.text = if (face == null) lado
                else bloco.context.getString(R.string.prot_previa_posicao, lado, indiceFisico + 1)
            nome.text = face?.nome
            val branca = face != null && face.arquivo == null
            aviso.visibility = View.VISIBLE
            aviso.setBackgroundColor(if (branca) Color.WHITE else Color.TRANSPARENT)
            aviso.setTextColor(if (branca) Color.DKGRAY else corAviso)
            when {
                face == null -> aviso.setText(R.string.prot_previa_vazio)
                face.arquivo == null -> aviso.setText(R.string.prot_previa_branca)
                else -> carregar(Chave(face.arquivo, face.indice), face)
            }
        }

        private fun carregar(chave: Chave, face: FacePrevia) {
            aviso.setText(R.string.loading)
            tarefa = escopo.launch(Dispatchers.Main.immediate) {
                val bitmap = cache.get(chave) ?: withContext(Dispatchers.IO) {
                    // Evita abrir vários renderizadores ao mesmo tempo numa rolagem rápida.
                    leitura.withLock {
                        cache.get(chave) ?: miniatura(chave)?.also { cache.put(chave, it) }
                    }
                }
                if (atual !== face) return@launch
                if (bitmap == null) {
                    aviso.setText(R.string.pdf_open_error)
                } else {
                    imagem.setImageBitmap(bitmap)
                    aviso.visibility = View.GONE
                }
            }
        }
    }

    private fun miniatura(chave: Chave): Bitmap? = try {
        ParcelFileDescriptor.open(chave.arquivo, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { pdf ->
                pdf.openPage(chave.indice).use { pagina ->
                    val escala = minOf(320f / pagina.width, 400f / pagina.height)
                    Bitmap.createBitmap(
                        (pagina.width * escala).roundToInt().coerceIn(1, 320),
                        (pagina.height * escala).roundToInt().coerceIn(1, 400),
                        Bitmap.Config.ARGB_8888
                    ).also {
                        it.eraseColor(Color.WHITE)
                        pagina.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}
