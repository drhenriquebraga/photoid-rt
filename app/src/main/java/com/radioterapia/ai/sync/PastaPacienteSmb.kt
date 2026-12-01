package com.radioterapia.ai.sync

import com.radioterapia.ai.util.StorageLocal
import java.text.Normalizer

/** Resolução de identidade das pastas locais e SMB sem misturar homônimos. */
internal object PastaPacienteSmb {

    private const val SEPARADOR = " - "
    private val SUFIXO_NOVA_SIM = Regex("\\s+NOVA SIMULACAO\\s+([1-9][0-9]*)$", RegexOption.IGNORE_CASE)
    private val MARCAS = Regex("\\p{M}+")
    private val ILEGAIS = Regex("[\\\\/:*?\"<>|\\x00-\\x1F\\x7F]")

    data class Candidata(val nome: String, val pastaRegular: Boolean = true)
    data class Identidade(val nome: String, val prontuario: String, val novaSimulacao: Int?)

    sealed interface Resultado {
        data class Encontrada(val pasta: String, val irmas: List<String> = emptyList()) : Resultado
        object Ausente : Resultado
        object Conflito : Resultado
    }

    fun segmentoSeguro(segmento: String): Boolean =
        segmento.isNotBlank() && !segmento.endsWith('.') && !segmento.endsWith(' ') &&
            !ILEGAIS.containsMatchIn(segmento)

    fun identificar(pasta: String): Identidade? = decompor(pasta)?.takeIf {
        it.nome.isNotBlank() && it.prontuario.isNotBlank() && !ambigua(pasta)
    }

    fun prontuarioDaCandidata(pasta: String): String? = decompor(pasta)?.prontuario

    fun chaveProntuario(prontuario: String): String =
        prontuario.trim().map { it.uppercaseChar().lowercaseChar() }.joinToString("")

    private fun ambigua(pasta: String): Boolean = pasta.indexOf(SEPARADOR) != pasta.lastIndexOf(SEPARADOR)

    private fun decompor(pasta: String): Identidade? {
        val sufixo = SUFIXO_NOVA_SIM.find(pasta)
        val nova = sufixo?.groupValues?.get(1)?.let { it.toIntOrNull() ?: return null }
        val base = if (sufixo == null) pasta else pasta.substring(0, sufixo.range.first)
        if (SEPARADOR !in base) return null
        val nome = base.substringBeforeLast(SEPARADOR, "").trim()
        val prontuario = base.substringAfterLast(SEPARADOR, "").trim()
        return Identidade(nome, prontuario, nova)
    }

    fun resolver(
        nome: String,
        prontuario: String,
        candidatas: Collection<Candidata>,
        novaSimulacao: Int? = null,
        incluirVariantes: Boolean = false,
    ): Resultado {
        val nomePedido = chaveNome(nome)
        val prontuarioPedido = prontuario.trim()
        if (nomePedido.isBlank() || !segmentoSeguro(prontuarioPedido) || SEPARADOR in prontuarioPedido) {
            return Resultado.Conflito
        }

        val chave = chaveProntuario(prontuarioPedido)
        val correspondentes = candidatas.mapNotNull { candidata ->
            val id = decompor(candidata.nome) ?: return@mapNotNull null
            if (chaveProntuario(id.prontuario) != chave) return@mapNotNull null
            // O SMB pode ignorar caixa no caminho. Isso detecta uma colisão,
            // mas só o prontuário textual exato confirma a identidade.
            if (id.prontuario != prontuarioPedido || !candidata.pastaRegular ||
                !segmentoSeguro(candidata.nome) || ambigua(candidata.nome) ||
                chaveNome(id.nome) != nomePedido) {
                return Resultado.Conflito
            }
            id.novaSimulacao to candidata.nome
        }.groupBy({ it.first }, { it.second })

        if (correspondentes.values.any { it.size > 1 }) return Resultado.Conflito
        if (incluirVariantes) {
            val pastas = correspondentes.entries.sortedBy { it.key ?: 0 }.map { it.value.single() }
            return pastas.firstOrNull()?.let { Resultado.Encontrada(it, pastas.drop(1)) } ?: Resultado.Ausente
        }
        return correspondentes[novaSimulacao]?.single()?.let { Resultado.Encontrada(it) }
            ?: Resultado.Ausente
    }

    // Nomes em NFD perdem apenas as marcas Unicode. O prontuário conserva
    // sua pontuação e os zeros à esquerda para não confundir identidades.
    fun chaveNome(nome: String): String =
        StorageLocal.chaveNome(Normalizer.normalize(nome, Normalizer.Form.NFD).replace(MARCAS, ""))

    fun nomesEquivalentes(a: String, b: String): Boolean = chaveNome(a) == chaveNome(b)
}
