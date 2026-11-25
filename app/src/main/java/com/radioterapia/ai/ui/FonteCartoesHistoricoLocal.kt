package com.radioterapia.ai.ui

import android.content.Context
import com.radioterapia.ai.patient.PatientCache
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher
import com.radioterapia.ai.util.NomeArquivo
import com.radioterapia.ai.util.StorageLocal
import com.radioterapia.ai.util.TimeOutStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Uma geração da lista: somente arquivos locais, sem atualizar o cadastro. */
class FonteCartoesHistoricoLocal private constructor(
    private val raiz: () -> File,
    pacientes: List<PatientCache.DadosPaciente>,
    private val resolver: (PatientCache.DadosPaciente, Int, String) -> File,
    private val listar: (File) -> List<File>
) : FonteCartoesHistorico {
    constructor(context: Context, pacientes: List<PatientCache.DadosPaciente>) : this(
        { StorageLocal.photos(context.applicationContext) }, pacientes,
        { p, numero, nome ->
            StorageLocal.resolverPastaSim(context.applicationContext, p.nome, numero, nome, p.prontuario)
        }, { it.listFiles()?.toList().orEmpty() }
    )

    /** Disco temporário e resolução injetáveis nos testes, sem Context ou armazenamento Android. */
    internal constructor(
        base: File,
        pacientes: List<PatientCache.DadosPaciente>,
        resolver: (PatientCache.DadosPaciente, Int, String) -> File = { _, _, nome -> File(base, nome) },
        listar: (File) -> List<File> = { it.listFiles()?.toList().orEmpty() }
    ) : this({ base }, pacientes, resolver, listar)

    private data class Indice(val porNome: Map<String, List<File>>, val legadas: List<File>)
    private data class PastaLida(val pasta: File, val arquivos: List<File>, val numeros: Set<Int>)
    private val cadastro = pacientes.groupBy { chaveNome(it.nome) }
    private val trava = Mutex()
    private val detalhes = mutableMapOf<Pair<String, String>, DetalhesCartaoHistorico>()
    private val indice: Indice by lazy {
        val base = raiz()
        val canonica = base.canonicalFile
        val pastas = listar(base).filter {
            it.isDirectory && !it.name.startsWith('.') && !it.name.startsWith('_') &&
                it.name != "BACKUP_ATUALIZACAO" && it.canonicalFile == File(canonica, it.name)
        }
        val porNome = mutableMapOf<String, MutableList<File>>()
        for (pasta in pastas) {
            // A segunda chave também contempla nomes que contêm o separador " - ".
            val chaves = setOf(chaveNome(StorageLocal.nomeDaPasta(pasta.name)), chaveNome(semSufixo(pasta.name)))
            for (chave in chaves) porNome.getOrPut(chave) { mutableListOf() }.add(pasta)
        }
        Indice(porNome, pastas.filter { !semSufixo(it.name).contains(" - ") })
    }

    override suspend fun carregar(p: PatientCache.DadosPaciente): DetalhesCartaoHistorico =
        withContext(Dispatchers.IO) {
            trava.withLock {
                val chave = StorageLocal.chaveNome(p.nome) to StorageLocal.chaveNome(p.prontuario)
                detalhes.getOrPut(chave) { carregarDoDisco(p) }
            }
        }

    private fun carregarDoDisco(p: PatientCache.DadosPaciente): DetalhesCartaoHistorico {
        val pastas = pastasInequivocas(p).mapNotNull { candidata ->
            // O nome precisa ter passado pelo índice e pelo desempate antes do resolver.
            if (!candidata.isDirectory) return@mapNotNull null
            val pasta = resolver(p, numeroDaPasta(candidata.name), candidata.name)
            if (!pasta.isDirectory || pasta.canonicalFile != candidata.canonicalFile) return@mapNotNull null
            val arquivos = listar(pasta).filter { it.isFile && it.canonicalFile.parentFile == pasta.canonicalFile }
            val numeroPasta = numeroDaPasta(pasta.name)
            val numeros = arquivos.mapNotNull { arquivo ->
                numeroMetadado(arquivo.name) ?: if (arquivo.extension.lowercase() in EXTENSOES) {
                    val analise = NomeArquivo.analisar(arquivo.name)
                    if (analise.original || analise.arquivada) null
                    else maxOf(numeroPasta, analise.numeroSimulacao)
                } else null
            }.toSet() + numeroPasta
            PastaLida(pasta, arquivos, numeros)
        }
        val ultima = pastas.flatMap { it.numeros }.maxOrNull() ?: 1
        val registro = pastas.filter { ultima in it.numeros }
            .sortedByDescending { lida ->
                lida.arquivos.filter { numeroTimeOut(it.name) == ultima }.maxOfOrNull { it.lastModified() } ?: 0L
            }.firstNotNullOfOrNull { TimeOutStore.ler(it.pasta, ultima) }
        val rosto = pastas.asSequence().flatMap { it.arquivos.asSequence() }
            .filter { it.extension.lowercase() in EXTENSOES_FOTO }
            .filter {
                val analise = NomeArquivo.analisar(it.name)
                analise.tipo == NomeArquivo.Tipo.ROSTO && !analise.original && !analise.arquivada
            }.maxByOrNull { it.lastModified() }
        return DetalhesCartaoHistorico(rosto, registro?.equipamento ?: p.equipamento, registro?.sitio.orEmpty())
    }

    private fun pastasInequivocas(p: PatientCache.DadosPaciente): List<File> {
        val candidatas = (indice.porNome[chaveNome(p.nome)].orEmpty() + indice.legadas).distinct()
        val porBase = candidatas.groupBy { semSufixo(it.name) }
        val escolha = TreatmentPhotoFetcher.escolherPastasPaciente(porBase.keys, p.nome, p.prontuario)
        val paresCadastro = cadastro[chaveNome(p.nome)].orEmpty()
        val idsCadastro = paresCadastro.map { StorageLocal.chaveNome(it.prontuario) }.toSet()
        val homonimos = idsCadastro.size > 1
        val pedido = TreatmentPhotoFetcher.prontuarioComparavel(p.prontuario)
        if (escolha.ambigua || (pedido.isBlank() && homonimos)) return emptyList()
        val idsPastas = escolha.candidatas.map {
            StorageLocal.chaveNome(TreatmentPhotoFetcher.prontuarioDaPastaDoPaciente(it, p.nome))
        }
        val colisoes = (idsCadastro + idsPastas).filter {
            TreatmentPhotoFetcher.prontuarioComparavel(it) == pedido
        }.toSet().size > 1
        return escolha.aceitas.filter { nome ->
            val id = TreatmentPhotoFetcher.prontuarioDaPastaDoPaciente(nome, p.nome)
            !(homonimos && id.isBlank()) &&
                (!colisoes || StorageLocal.chaveNome(id) == StorageLocal.chaveNome(p.prontuario))
        }.flatMap { porBase[it].orEmpty() }
    }

    private companion object {
        val SUFIXO = Regex("(?i)\\s*NOVA SIMULACAO\\s*([0-9]+)\\s*$")
        val METADADO = Regex("^\\.(?:timeout|obs|ficha_protocolo)_sim(\\p{Nd}+)[.](?:json|txt)$")
        val TIMEOUT = Regex("^\\.timeout_sim(\\p{Nd}+)[.]json$")
        val EXTENSOES_FOTO = setOf("jpg", "jpeg")
        val EXTENSOES = EXTENSOES_FOTO + setOf("pdf", "dcm")
        fun chaveNome(nome: String): String = StorageLocal.chaveNomeSolta(nome)
            .ifBlank { StorageLocal.chaveNome(nome) }
        fun semSufixo(nome: String): String = nome.replace(SUFIXO, "").trim()
        fun numeroDaPasta(nome: String): Int = SUFIXO.find(nome)?.groupValues?.get(1)
            ?.toIntOrNull()?.takeIf { it in 1 until Int.MAX_VALUE }?.plus(1) ?: 1
        fun numeroMetadado(nome: String): Int? = METADADO.matchEntire(nome)?.groupValues?.get(1)
            ?.toIntOrNull()?.takeIf { it > 0 }
        fun numeroTimeOut(nome: String): Int? = TIMEOUT.matchEntire(nome)?.groupValues?.get(1)
            ?.toIntOrNull()?.takeIf { it > 0 }
    }
}
