package com.radioterapia.ai.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.R
import com.radioterapia.ai.patient.PatientCache
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Adapter da lista do histórico de pacientes.
 *
 * Cada item mostra:
 *  - Thumbnail da foto-rosto - se houver caminho salvo no PatientCache
 *  - Nome do paciente em destaque
 *  - Prontuário e nascimento; última simulação; equipamento e sítio
 *  - Contagem de simulações como badge
 *
 * A apresentação cresce em páginas de 20; a busca e a seleção em lote continuam
 * abrangendo todos os pacientes. Metadados e miniaturas são lidos fora da UI.
 */
class HistoricoAdapter(
    pacientes: List<PatientCache.DadosPaciente>,
    private val fonte: FonteCartoesHistorico,
    private val onPdfClick: ((PatientCache.DadosPaciente, ImageView) -> Unit)? = null,
    private val onPrintClick: ((PatientCache.DadosPaciente) -> Unit)? = null,
    private val tratLabel: String? = null,
    private val tratCorRes: Int = R.color.brand_primary,
    private val onTratClick: ((PatientCache.DadosPaciente) -> Unit)? = null,
    private val tratLabelProvider: ((PatientCache.DadosPaciente) -> Pair<String, Int>)? = null,
    private val onClick: (PatientCache.DadosPaciente) -> Unit
) : RecyclerView.Adapter<HistoricoAdapter.PacienteVH>() {

    private val todos = pacientes.toList()
    private val pagina = PaginaHistorico(todos)
    private val pesquisa = todos.associateWith {
        com.radioterapia.ai.util.StorageLocal.chaveNome(it.nome) to
            com.radioterapia.ai.util.StorageLocal.chaveNome(it.prontuario)
    }
    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val miniaturas = CarregadorMiniaturasHistorico(fonte)

    val totalFiltrado: Int get() = pagina.resultados.size

    fun carregarMais(): Boolean {
        val anterior = itemCount
        if (!pagina.carregarMais()) return false
        notifyItemRangeInserted(anterior, itemCount - anterior)
        return true
    }

    /** Mantém a posição já visitada ao reconstruir a lista depois de uma edição. */
    fun garantirQuantidadeVisivel(quantidade: Int) {
        val anterior = itemCount
        pagina.garantirQuantidadeVisivel(quantidade)
        if (itemCount > anterior) notifyItemRangeInserted(anterior, itemCount - anterior)
    }

    fun diagnosticoMiniaturas(): Map<String, Int> = miniaturas.diagnostico()

    fun liberar() {
        escopo.cancel()
        miniaturas.limpar()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        liberar()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    // ---------- Modo LOTE (seleção múltipla para impressão) ----------
    /** Em modo lote a coluna de ações vira checkbox e o toque marca/desmarca. */
    private var modoLote = false
    /** Chave estável do paciente (nome+prontuário) — sobrevive a refiltragem. */
    private val selecionados = linkedSetOf<String>()
    /** Avisa a tela quantos estão marcados, para atualizar o cabeçalho. */
    var aoMudarSelecao: ((Int) -> Unit)? = null

    private fun chaveDe(p: PatientCache.DadosPaciente) = "${p.nome}|${p.prontuario}"

    fun entrarModoLote() {
        if (modoLote) return
        modoLote = true; selecionados.clear()
        notifyDataSetChanged(); aoMudarSelecao?.invoke(0)
    }

    fun sairModoLote() {
        if (!modoLote) return
        modoLote = false; selecionados.clear()
        notifyDataSetChanged(); aoMudarSelecao?.invoke(0)
    }

    fun estaEmModoLote() = modoLote

    fun restaurarSelecao(pacientes: List<PatientCache.DadosPaciente>) {
        val existentes = todos.map(::chaveDe).toSet()
        selecionados.clear()
        selecionados.addAll(pacientes.map(::chaveDe).filter { it in existentes })
        notifyDataSetChanged()
        aoMudarSelecao?.invoke(selecionados.size)
    }

    /** Marca ou desmarca TODO o resultado filtrado, inclusive páginas ainda não desenhadas. */
    fun alternarTodos() {
        val visiveis = pagina.resultados.map { chaveDe(it) }
        if (selecionados.containsAll(visiveis)) selecionados.removeAll(visiveis.toSet())
        else selecionados.addAll(visiveis)
        notifyDataSetChanged(); aoMudarSelecao?.invoke(selecionados.size)
    }

    /** Pacientes marcados, na ordem em que aparecem na lista. */
    fun selecionados(): List<PatientCache.DadosPaciente> =
        todos.filter { chaveDe(it) in selecionados }

    /** Filtra por trecho do nome OU prontuário (case/acento-insensível). */
    fun filtrar(query: String) {
        val q = com.radioterapia.ai.util.StorageLocal.chaveNome(query)
        pagina.filtrar {
            val termos = pesquisa.getValue(it)
            q.isBlank() || termos.first.contains(q) || termos.second.contains(q)
        }
        notifyDataSetChanged()
    }

    /** Itens atualmente exibidos (após filtro) — útil para "se sobrar 1, abrir direto". */
    fun itensVisiveis(): List<PatientCache.DadosPaciente> = pagina.resultados.toList()

    inner class PacienteVH(view: android.view.View) : RecyclerView.ViewHolder(view) {
        val imgThumb: ImageView = view.findViewById(R.id.imgPacienteThumb)
        val txtNome: TextView = view.findViewById(R.id.txtNomePaciente)
        val txtRecord: TextView = view.findViewById(R.id.txtRecord)
        val txtLast: TextView = view.findViewById(R.id.txtLast)
        val txtEquipSitio: TextView = view.findViewById(R.id.txtEquipSitio)
        val txtCount: TextView = view.findViewById(R.id.txtCount)
        val btnPdf: android.widget.ImageButton = view.findViewById(R.id.btnHistPdf)
        val btnPrint: android.widget.ImageButton = view.findViewById(R.id.btnHistPrint)
        val btnTrat: android.widget.Button = view.findViewById(R.id.btnHistTrat)
        val chkSelecao: android.widget.CheckBox = view.findViewById(R.id.chkHistSelecao)
        val colAcoes: android.view.View = view.findViewById(R.id.colHistAcoes)
        var carga: Job? = null
        var vinculo: Any? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PacienteVH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_historico, parent, false)
        return PacienteVH(v)
    }

    override fun onBindViewHolder(holder: PacienteVH, position: Int) {
        val p = pagina[position]
        val ctx = holder.itemView.context

        holder.txtNome.text = p.nome
        val registro = ctx.getString(R.string.patient_record, p.prontuario.ifBlank { "—" })
        val nascimento = ctx.getString(R.string.patient_birth,
            com.radioterapia.ai.util.DateUtils.formatarNascimento(
                p.nascimento, com.radioterapia.ai.i18n.LocaleManager.obterIdiomaAtual(ctx)
            ).ifBlank { "—" })
        holder.txtRecord.text = listOf(registro, nascimento).joinToString(" • ")
        holder.txtCount.text = ctx.resources.getQuantityString(
            R.plurals.simulations_count_plural, p.simulacoes, p.simulacoes)

        // Modo LOTE: a coluna de ações (contagem, PDF, imprimir, tag) some e o
        // checkbox assume; o toque na linha passa a marcar em vez de abrir.
        holder.colAcoes.visibility = if (modoLote) View.GONE else View.VISIBLE
        holder.chkSelecao.visibility = if (modoLote) View.VISIBLE else View.GONE
        holder.chkSelecao.isChecked = chaveDe(p) in selecionados

        holder.txtLast.text = if (p.ultimaSimulacao > 0) {
            val fmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
            ctx.getString(R.string.last_simulation, fmt.format(Date(p.ultimaSimulacao)))
        } else ""

        carregarDetalhes(holder, p)
        holder.itemView.setOnClickListener {
            if (modoLote) {
                val k = chaveDe(p)
                if (k in selecionados) selecionados.remove(k) else selecionados.add(k)
                holder.chkSelecao.isChecked = k in selecionados
                aoMudarSelecao?.invoke(selecionados.size)
            } else onClick(p)
        }

        // Ícone de PDF: aparece quando há um manipulador (modo seleção do tratamento).
        if (onPdfClick != null) {
            holder.btnPdf.visibility = android.view.View.VISIBLE
            holder.btnPdf.setOnClickListener { onPdfClick.invoke(p, holder.imgThumb) }
        } else {
            holder.btnPdf.visibility = android.view.View.GONE
            holder.btnPdf.setOnClickListener(null)
        }

        if (onPrintClick != null) {
            holder.btnPrint.visibility = android.view.View.VISIBLE
            holder.btnPrint.setOnClickListener { onPrintClick.invoke(p) }
        } else {
            holder.btnPrint.visibility = android.view.View.GONE
            holder.btnPrint.setOnClickListener(null)
        }

        // Botão Alta (no tratamento) ou Tratar/Em tratamento (no histórico)
        val prov = tratLabelProvider?.invoke(p)
        val label = prov?.first ?: tratLabel
        val cor = prov?.second ?: tratCorRes
        if (onTratClick != null && label != null) {
            holder.btnTrat.visibility = android.view.View.VISIBLE
            holder.btnTrat.text = label
            holder.btnTrat.backgroundTintList =
                android.content.res.ColorStateList.valueOf(ctx.getColor(cor))
            holder.btnTrat.setOnClickListener { onTratClick.invoke(p) }
        } else {
            holder.btnTrat.visibility = android.view.View.GONE
            holder.btnTrat.setOnClickListener(null)
        }
    }

    private fun carregarDetalhes(holder: PacienteVH, paciente: PatientCache.DadosPaciente) {
        holder.carga?.cancel()
        val vinculo = Any()
        holder.vinculo = vinculo
        holder.imgThumb.setImageResource(R.drawable.icon_circle)
        holder.txtEquipSitio.text = ""
        holder.carga = escopo.launch {
            try {
                val resultado = miniaturas.carregar(paciente)
                // Um holder pode já representar outro paciente ao terminar o disco.
                if (holder.vinculo !== vinculo) return@launch
                holder.txtEquipSitio.text = listOf(resultado.detalhes.equipamento, resultado.detalhes.sitio)
                    .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" • ")
                resultado.bitmap?.let(holder.imgThumb::setImageBitmap)
            } catch (cancelada: CancellationException) {
                throw cancelada
            } catch (_: Exception) {
                // Mantém o placeholder; uma imagem ilegível não bloqueia a lista.
            }
        }
    }

    override fun onViewRecycled(holder: PacienteVH) {
        holder.carga?.cancel()
        holder.carga = null
        holder.vinculo = null
        holder.imgThumb.setImageResource(R.drawable.icon_circle)
        holder.txtEquipSitio.text = ""
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = pagina.quantidadeVisivel
}
