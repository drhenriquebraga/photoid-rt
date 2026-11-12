package com.radioterapia.ai.util

import android.content.Context
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher.Simulacao
import java.security.MessageDigest

/**
 * Uma exclusão/edição local não é desfeita pela leitura de um backup anterior.
 * O marcador fica privado no tablet. Não remove nem altera arquivos remotos.
 */
object EdicaoFotosLocais {
    private const val PREFERENCIAS = "edicoes_fotos_locais"

    fun marcar(context: Context, pasta: String, numSim: Int) {
        if (pasta.isBlank() || numSim < 1) return
        context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE).edit()
            .putBoolean(chave(pasta, numSim), true).apply()
    }

    fun foiEditada(context: Context, pasta: String, numSim: Int): Boolean =
        pasta.isNotBlank() && numSim > 0 &&
            context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)
                .getBoolean(chave(pasta, numSim), false)

    /** Só depois de conferir a cópia integral de uma simulação remota exata. */
    fun vincularOrigem(context: Context, pastaRemota: String, pastaLocal: String, numSim: Int) {
        if (pastaRemota.isBlank() || pastaLocal.isBlank() || numSim < 1 || pastaRemota == pastaLocal) return
        context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE).edit()
            .putString("origem_" + chave(pastaRemota, numSim), pastaLocal).apply()
    }

    fun pastaMaterializada(context: Context, pasta: String, numSim: Int): String =
        context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)
            .getString("origem_" + chave(pasta, numSim), null)?.takeIf { it.isNotBlank() } ?: pasta

    fun preferir(context: Context, consultadas: List<Simulacao>, locais: List<Simulacao>): List<Simulacao> {
        val preferencias = context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)
        val origens = consultadas.mapNotNull { sim ->
            preferencias.getString("origem_" + chave(sim.nomePastaCompleto, sim.numeroSimulacao), null)
                ?.takeIf { it.isNotBlank() }
                ?.let { (sim.nomePastaCompleto to sim.numeroSimulacao) to it }
        }.toMap()
        val marcadas = (consultadas + locais).map { it.nomePastaCompleto to it.numeroSimulacao }
            .filter { (pasta, numero) -> foiEditada(context, pasta, numero) }.toSet()
        return conciliar(consultadas, locais, marcadas, origens)
    }

    /** Pasta EXATA + simulação; nunca escolhe só pelo número ou nome de pessoa. */
    internal fun conciliar(consultadas: List<Simulacao>, locais: List<Simulacao>,
                           marcadas: Set<Pair<String, Int>>,
                           origens: Map<Pair<String, Int>, String> = emptyMap()): List<Simulacao> {
        if (marcadas.isEmpty()) return consultadas
        val porChave = locais.associateBy { it.nomePastaCompleto to it.numeroSimulacao }
        val incluidas = mutableSetOf<Pair<String, Int>>()
        val resultado = mutableListOf<Simulacao>()
        consultadas.forEach { consulta ->
            val remota = consulta.nomePastaCompleto to consulta.numeroSimulacao
            val identidade = (origens[remota] ?: consulta.nomePastaCompleto) to consulta.numeroSimulacao
            val editada = porChave[identidade]?.takeIf { identidade in marcadas }
            if (editada == null) {
                resultado.add(consulta)
            } else if (incluidas.add(identidade)) {
                // Uma lista vazia também é uma edição: o usuário pode ter
                // excluído a última foto e conservado somente a ficha/PDF.
                resultado.add(editada)
            }
        }
        locais.forEach { local ->
            val identidade = local.nomePastaCompleto to local.numeroSimulacao
            if (identidade in marcadas && incluidas.add(identidade)) resultado.add(local)
        }
        return resultado
    }

    private fun chave(pasta: String, numero: Int): String =
        MessageDigest.getInstance("SHA-256").digest("$numero\u0000$pasta".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
