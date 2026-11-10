package com.radioterapia.ai.csv

import android.content.Context
import com.radioterapia.ai.data.AppDatabase
import com.radioterapia.ai.data.PatientEntity
import com.radioterapia.ai.patient.PatientCache
import kotlinx.coroutines.CancellationException

/**
 * Faz a busca de paciente combinando:
 *  - Lookup no CSV (Room) por prontuário
 *  - Histórico local do tablet
 *
 * Detecta divergências quando o paciente existe em ambos com dados diferentes:
 *  - Nome diferente
 *  - Data de nascimento diferente
 *  - Qualquer campo extra mudou
 */
class PatientLookup(private val context: Context) {

    private val cache = PatientCache(context)

    /** Usada pela identificação inicial: uma geração inteira, ou o fallback local. */
    internal suspend fun buscarCandidatos(etiqueta: CandidatosPaciente.Identidade): List<CandidatosPaciente.Candidato> {
        fun identidade(nome: String, nascimento: String, prontuario: String) =
            CandidatosPaciente.Identidade(nome, nascimento, prontuario)

        BasePacientesInstitucional.paraConsulta(context)?.let { base ->
            return CandidatosPaciente.buscar(etiqueta, base.pacientes().map {
                identidade(it.nome, it.nascimento, it.prontuario)
            })
        }

        val nasc = CandidatosPaciente.nascimentoComparavel(etiqueta.nascimento)
        val dmy = nasc.replace("/", "")
        val ymd = if (dmy.isEmpty()) "" else dmy.takeLast(4) + dmy.substring(2, 4) + dmy.take(2)
        val nome = CandidatosPaciente.nomeComparavel(etiqueta.nome).replace(" ", "")
        val antigos = try {
            AppDatabase.get(context).patientDao().candidatosIdentificacao(etiqueta.prontuario, nome, dmy, ymd)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val doCsv = CandidatosPaciente.buscar(etiqueta, antigos.map { identidade(it.nome, it.nascimento, it.prontuario) })
        if (doCsv.isNotEmpty()) return doCsv
        return CandidatosPaciente.buscar(etiqueta, cache.dadosCadastrados().map {
            identidade(it.nome, it.nascimento, it.prontuario)
        })
    }

    suspend fun buscar(prontuario: String): Resultado {
        if (prontuario.isBlank()) return Resultado.NaoEncontrado(emptyList())

        val dao = AppDatabase.get(context).patientDao()
        val baseInstitucional = BasePacientesInstitucional.paraConsulta(context)

        // Uma geração institucional válida é usada inteira. Misturar nela
        // linhas de outra base poderia sugerir um prontuário de outro serviço.
        val doCsv = if (baseInstitucional == null) dao.buscarPorProntuario(prontuario)
                    else baseInstitucional.buscar(prontuario)?.paraSugestao()
        if (doCsv == null) {
            val similares = if (baseInstitucional == null) dao.buscarSimilarPorProntuario(prontuario)
                            else baseInstitucional.sugerir(prontuario).map { it.paraSugestao() }
            return Resultado.NaoEncontrado(similares)
        }

        // A consulta por nome não migra a chave legada do PatientCache.
        // Na base comum, um histórico de homônimo não confirma este registro.
        val doLocal = cache.obterDadosPaciente(doCsv.nome)
            ?.takeIf { baseInstitucional == null || it.prontuario == doCsv.prontuario }
        if (doLocal == null) return Resultado.Encontrado(doCsv, divergencia = null)

        val divergencias = mutableListOf<Divergencia>()
        if (!nomesIguais(doLocal.nome, doCsv.nome))
            divergencias.add(Divergencia("Nome", doCsv.nome, doLocal.nome))
        if (doLocal.nascimento.isNotBlank() && doCsv.nascimento.isNotBlank()
            && !datasIguais(doLocal.nascimento, doCsv.nascimento))
            divergencias.add(Divergencia("Nascimento", doCsv.nascimento, doLocal.nascimento))
        if (doLocal.prontuario.isNotBlank() && doLocal.prontuario != doCsv.prontuario)
            divergencias.add(Divergencia("Prontuário", doCsv.prontuario, doLocal.prontuario))

        return Resultado.Encontrado(
            doCsv,
            divergencia = if (divergencias.isEmpty()) null else divergencias
        )
    }

    private fun BasePacientesCsv.Paciente.paraSugestao(): PatientEntity = PatientEntity(
        prontuario = prontuario,
        nome = nome,
        nomeSearch = CsvImporter.normalizarParaBusca(nome),
        nascimento = nascimento,
        syncTimestamp = 0L,
    )

    private fun nomesIguais(a: String, b: String): Boolean {
        return CsvImporter.normalizarParaBusca(a) == CsvImporter.normalizarParaBusca(b)
    }

    private fun datasIguais(a: String, b: String): Boolean {
        // Compara depois de remover separadores
        return a.replace(Regex("[^0-9]"), "") == b.replace(Regex("[^0-9]"), "")
    }

    sealed class Resultado {
        /** Paciente encontrado no CSV. divergencia=null significa sem conflito. */
        data class Encontrado(
            val paciente: PatientEntity,
            val divergencia: List<Divergencia>?
        ) : Resultado()

        /** Não achou exato. Pode ter sugestões similares. */
        data class NaoEncontrado(val similares: List<PatientEntity>) : Resultado()
    }

    data class Divergencia(val campo: String, val valorCsv: String, val valorLocal: String)
}
