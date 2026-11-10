package com.radioterapia.ai.treatment

import com.radioterapia.ai.sync.destino.DestinoSmb.Entrada

/** Só os nomes publicados pelo Microfone RT podem virar segmentos de leitura. */
internal object ProtocoloSpeech {
    private const val UUID = "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"
    private val pastaDia = Regex("""SPEECH \[(\d{4})-(\d{2})-(\d{2})\]""")
    private val pastaSessao = Regex("SESSAO_($UUID)")
    private val nomeImagem = Regex("($UUID)\\.(jpg|txt)")

    data class Sessao(
        val pastaPaciente: String,
        val pastaDia: String,
        val dia: String,
        val pasta: String,
        val id: String,
        val criadaEm: Long,
    )

    data class Imagem(val foto: Entrada, val ocr: Entrada?)

    val ordemSessoes = compareByDescending<Sessao> { it.dia }
        .thenByDescending { it.criadaEm }
        .thenBy { it.id }

    fun dataDaPasta(nome: String): String? {
        val m = pastaDia.matchEntire(nome) ?: return null
        val (ano, mes, dia) = m.destructured
        val y = ano.toInt()
        val ultimoDia = when (mes.toInt()) {
            2 -> if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28
            4, 6, 9, 11 -> 30
            1, 3, 5, 7, 8, 10, 12 -> 31
            else -> 0
        }
        return "$ano-$mes-$dia".takeIf { y > 0 && dia.toInt() in 1..ultimoDia }
    }

    fun pastasDaPublicacao(dia: String, id: String): Pair<String, String>? {
        val data = "SPEECH [$dia]"
        val sessao = "SESSAO_$id"
        if (dataDaPasta(data) != dia || !pastaSessao.matches(sessao)) return null
        return data to sessao
    }

    fun sessao(pastaPaciente: String, pastaDia: String, entrada: Entrada): Sessao? {
        if (!entrada.diretorio) return null
        val dia = dataDaPasta(pastaDia) ?: return null
        val id = pastaSessao.matchEntire(entrada.nome)?.groupValues?.get(1) ?: return null
        val criadaEm = entrada.criadoEm.takeIf { it > 0 } ?: entrada.modificadoEm
        return Sessao(pastaPaciente, pastaDia, dia, entrada.nome, id, criadaEm)
    }

    fun imagens(entradas: List<Entrada>): List<Imagem> = entradas.asSequence()
        .filterNot { it.diretorio }
        .mapNotNull { entrada ->
            val id = nomeImagem.matchEntire(entrada.nome)?.groupValues?.get(1)
            id?.lowercase()?.let { it to entrada }
        }
        .groupBy({ it.first }, { it.second })
        .values.mapNotNull { par ->
            val foto = par.singleOrNull { it.nome.endsWith(".jpg") } ?: return@mapNotNull null
            Imagem(foto, par.singleOrNull { it.nome.endsWith(".txt") })
        }
        .sortedWith(compareBy<Imagem> { it.foto.criadoEm.takeIf { data -> data > 0 } ?: it.foto.modificadoEm }
            .thenBy { it.foto.nome })
}
