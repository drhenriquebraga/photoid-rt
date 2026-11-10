package com.radioterapia.ai.csv

import com.radioterapia.ai.util.DateUtils

/** A etiqueta sugere candidatos. Quem confirma a identidade é o operador. */
internal object CandidatosPaciente {
    enum class Campo { NOME, NASCIMENTO, PRONTUARIO }

    data class Identidade(val nome: String, val nascimento: String, val prontuario: String)
    data class Candidato(val identidade: Identidade, val coincide: Set<Campo>)

    private val espacos = Regex("\\s+")
    private val iso = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val compacto = Regex("[0-9]{8}")

    fun nomeComparavel(valor: String): String = CsvImporter.normalizarParaBusca(valor).replace(espacos, " ")

    fun nascimentoComparavel(valor: String): String {
        val texto = valor.trim()
        val canonico = when {
            iso.matches(texto) -> "${texto.substring(8)}/${texto.substring(5, 7)}/${texto.take(4)}"
            compacto.matches(texto) -> "${texto.take(2)}/${texto.substring(2, 4)}/${texto.substring(4)}"
            else -> texto.replace('-', '/').replace('.', '/')
        }
        return canonico.takeIf(DateUtils::nascimentoValido).orEmpty()
    }

    private fun valores(identidade: Identidade): Map<Campo, String> = mapOf(
        Campo.NOME to nomeComparavel(identidade.nome),
        Campo.NASCIMENTO to nascimentoComparavel(identidade.nascimento),
        Campo.PRONTUARIO to identidade.prontuario.takeIf { it.isNotBlank() }.orEmpty(),
    )

    fun buscar(etiqueta: Identidade, registros: Iterable<Identidade>): List<Candidato> {
        val lidos = valores(etiqueta)
        if (lidos.values.all(String::isBlank)) return emptyList()
        val correspondencias = registros.mapNotNull { registro ->
            val cadastro = valores(registro)
            val iguais = Campo.entries.filter { lidos.getValue(it).isNotEmpty() && lidos[it] == cadastro[it] }.toSet()
            if (iguais.isEmpty()) return@mapNotNull null
            Candidato(registro.copy(nascimento = cadastro.getValue(Campo.NASCIMENTO)), iguais)
        }
        return correspondencias.groupBy { nomeComparavel(it.identidade.nome) to it.identidade.prontuario }
            .flatMap { (chave, grupo) ->
                if (chave.first.isBlank() || chave.second.isBlank()) return@flatMap grupo.distinct()
                val datas = grupo.map { it.identidade.nascimento }.filter { it.isNotBlank() }.distinct()
                val subgrupos = if (datas.size <= 1) listOf(grupo)
                    else grupo.groupBy { it.identidade.nascimento }.values
                subgrupos.map { uniao ->
                    val completo = uniao.firstOrNull { it.identidade.nascimento.isNotBlank() } ?: uniao.first()
                    completo.copy(coincide = uniao.flatMap { it.coincide }.toSet())
                }
            }.sortedWith(compareByDescending<Candidato> { Campo.PRONTUARIO in it.coincide }
                .thenByDescending { it.coincide.size }
                .thenBy { nomeComparavel(it.identidade.nome) }
                .thenBy { it.identidade.prontuario })
    }

    fun divergencias(etiqueta: Identidade, cadastro: Identidade): Set<Campo> {
        val a = valores(etiqueta)
        val b = valores(cadastro)
        return Campo.entries.filter { a.getValue(it).isNotEmpty() && b.getValue(it).isNotEmpty() && a[it] != b[it] }
            .toSet()
    }
}
