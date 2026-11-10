package com.radioterapia.ai.treatment

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.radioterapia.ai.sync.AcervoSpeech
import com.radioterapia.ai.sync.PastaPacienteSmb
import com.radioterapia.ai.sync.PerfilStore
import com.radioterapia.ai.sync.PerfilSync
import com.radioterapia.ai.sync.ReceberSpeech
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.sync.destino.DestinoSmb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Consulta sob demanda da cópia local ou do servidor, com imagens paginadas. */
internal class ConsultaSpeech(private val context: Context) {
    class Conflito : IOException()

    data class Paciente(val perfil: PerfilSync, val nome: String, val prontuario: String, val local: Boolean = false)
    data class Catalogo(val paciente: Paciente, val sessoes: List<ProtocoloSpeech.Sessao>)
    data class Disponibilidade(val online: Boolean, val locais: List<Catalogo>) {
        val ultimaData: String? get() = locais.mapNotNull { it.sessoes.firstOrNull()?.dia }.maxOrNull()
    }

    data class SessaoAberta(
        val paciente: Paciente,
        val sessao: ProtocoloSpeech.Sessao,
        val transcricao: String?,
        val notas: String?,
        val imagens: List<ProtocoloSpeech.Imagem>,
        val pdfs: List<String>,
        val parcial: Boolean,
    ) {
        val caminho: List<String> get() = listOf(sessao.pastaPaciente, sessao.pastaDia, sessao.pasta)
    }

    data class Foto(val imagem: Bitmap?, val ocr: String?)
    data class Pagina(val indice: Int, val fotos: List<Foto>, val parcial: Boolean)

    /** A leitura da configuração local não abre conexão. */
    fun perfis(): List<PerfilSync> = if (SyncConfig(context).ativo) perfisConfigurados().filter { it.ativo }
        else emptyList()

    private fun perfisConfigurados(): List<PerfilSync> =
        PerfilStore(context).listar().filter { it.utilizavel() && it.usaIntegracaoSpeech() }

    suspend fun disponibilidade(nome: String, prontuario: String): Disponibilidade = withContext(Dispatchers.IO) {
        val perfis = perfisConfigurados()
        val acervo = AcervoSpeech(context)
        val locais = perfis.mapNotNull { perfil ->
            ensureActive()
            val sessoes = acervo.listarSessoes(perfil, nome, prontuario).sortedWith(ProtocoloSpeech.ordemSessoes)
            if (sessoes.isEmpty()) null else Catalogo(Paciente(perfil, nome, prontuario, local = true), sessoes)
        }
        Disponibilidade(SyncConfig(context).ativo && perfis.any { it.ativo }, locais)
    }

    suspend fun copiar(perfil: PerfilSync, nome: String, prontuario: String): ReceberSpeech.Resumo =
        withContext(Dispatchers.IO) {
            val atual = perfis().firstOrNull { it.semEstado() == perfil.semEstado() } ?: throw IOException()
            val trabalho = coroutineContext[Job]
            ReceberSpeech(context).sincronizar(atual, ReceberSpeech.Paciente(nome, prontuario)) {
                trabalho?.isActive == true
            }
        }

    suspend fun listar(perfil: PerfilSync, nome: String, prontuario: String): Catalogo? =
        comDestino(perfil) { destino ->
            val pastas = localizar(destino, nome, prontuario)
            if (pastas.isEmpty()) return@comDestino null
            val paciente = Paciente(perfil, nome, prontuario)
            val sessoes = mutableListOf<ProtocoloSpeech.Sessao>()
            for (pasta in pastas) {
                coroutineContext.ensureActive()
                for (dia in destino.listarPastaSpeech(pasta)) {
                    coroutineContext.ensureActive()
                    if (!dia.diretorio || ProtocoloSpeech.dataDaPasta(dia.nome) == null) continue
                    sessoes += destino.listarPastaSpeech(pasta, dia.nome)
                        .mapNotNull { ProtocoloSpeech.sessao(pasta, dia.nome, it) }
                }
            }
            Catalogo(paciente, sessoes.sortedWith(ProtocoloSpeech.ordemSessoes))
        }

    suspend fun abrir(paciente: Paciente, sessao: ProtocoloSpeech.Sessao): Pair<SessaoAberta, Pagina> =
        comArquivos(paciente, sessao.pastaPaciente) { arquivos ->
            val caminho = listOf(sessao.pastaPaciente, sessao.pastaDia, sessao.pasta)
            val entradas = arquivos.listar(caminho)
            val leitura = Leitura(arquivos)

            fun texto(nome: String): String? = entradas.singleOrNull { !it.diretorio && it.nome == nome }
                ?.let { leitura.texto(caminho, it) }

            coroutineContext.ensureActive()
            val transcricao = texto("transcricao.txt")
            coroutineContext.ensureActive()
            val notas = texto("notas.txt")
            coroutineContext.ensureActive()
            val imagens = if (entradas.any { it.diretorio && it.nome == "imagens" }) {
                ProtocoloSpeech.imagens(arquivos.listar(caminho + "imagens"))
            } else emptyList()
            // PDF abre sob demanda no tablet, sem carregar o arquivo inteiro na tela.
            val pdfs = if (paciente.local) nomesDeArquivos(entradas, PDF) else emptyList()
            val aberta = SessaoAberta(paciente, sessao, transcricao, notas, imagens, pdfs, leitura.parcial)
            aberta to lerPagina(arquivos, aberta, 0)
        }

    suspend fun pagina(sessao: SessaoAberta, indice: Int): Pagina =
        comArquivos(sessao.paciente, sessao.sessao.pastaPaciente) { lerPagina(it, sessao, indice) }

    suspend fun arquivoLocal(sessao: SessaoAberta, nome: String): File = withContext(Dispatchers.IO) {
        val paciente = sessao.paciente
        if (!paciente.local || nome !in sessao.pdfs) throw IOException()
        val caminho = sessao.caminho + nome
        val perfil = perfilLocal(paciente)
        AcervoSpeech(context).arquivo(perfil, paciente.nome, paciente.prontuario, caminho) ?: throw IOException()
    }

    private fun nomesDeArquivos(entradas: List<DestinoSmb.Entrada>, nome: Regex): List<String> = entradas
        .filter { !it.diretorio && nome.matches(it.nome) }.map { it.nome }.sorted()

    private suspend fun lerPagina(arquivos: Arquivos, sessao: SessaoAberta, indice: Int): Pagina {
        val leitura = Leitura(arquivos)
        val caminho = sessao.caminho + "imagens"
        val lote = sessao.imagens.drop(indice).take(IMAGENS_POR_PAGINA)
        val fotos = lote.map { imagem ->
            coroutineContext.ensureActive()
            val foto = leitura.imagem(caminho, imagem.foto)
            coroutineContext.ensureActive()
            Foto(foto, imagem.ocr?.let { leitura.texto(caminho, it) })
        }
        return Pagina(indice, fotos, leitura.parcial)
    }

    private fun localizar(destino: DestinoSmb, nome: String, prontuario: String): List<String> {
        require(nome.isNotBlank() && prontuario.isNotBlank())
        return when (val r = destino.localizarPastasSpeech(nome, prontuario)) {
            is PastaPacienteSmb.Resultado.Encontrada -> listOf(r.pasta) + r.irmas
            PastaPacienteSmb.Resultado.Ausente -> emptyList()
            PastaPacienteSmb.Resultado.Conflito -> throw Conflito()
        }
    }

    private interface Arquivos {
        fun listar(caminho: List<String>): List<DestinoSmb.Entrada>
        fun ler(caminho: List<String>, limite: Int): ByteArray
    }

    private fun perfilLocal(paciente: Paciente): PerfilSync =
        perfisConfigurados().firstOrNull { it.semEstado() == paciente.perfil.semEstado() } ?: throw IOException()

    /** Reconfere a origem antes de usar o catálogo anterior para ler conteúdo. */
    private suspend fun <T> comArquivos(paciente: Paciente, pasta: String, acao: suspend (Arquivos) -> T): T {
        if (paciente.local) return withContext(Dispatchers.IO) {
            val perfil = perfilLocal(paciente)
            val acervo = AcervoSpeech(context)
            acao(object : Arquivos {
                override fun listar(caminho: List<String>) =
                    acervo.listarPasta(perfil, paciente.nome, paciente.prontuario, caminho)

                override fun ler(caminho: List<String>, limite: Int) =
                    acervo.lerArquivo(perfil, paciente.nome, paciente.prontuario, caminho, limite)
            })
        }
        return comDestino(paciente.perfil) { destino ->
            val atuais = localizar(destino, paciente.nome, paciente.prontuario)
            if (atuais.isEmpty()) throw IOException()
            if (pasta !in atuais) throw Conflito()
            coroutineContext.ensureActive()
            acao(object : Arquivos {
                override fun listar(caminho: List<String>) = destino.listarPastaSpeech(*caminho.toTypedArray())
                override fun ler(caminho: List<String>, limite: Int) = destino.lerArquivoSpeech(caminho, limite)
            })
        }
    }

    private suspend fun <T> comDestino(perfil: PerfilSync, acao: suspend (DestinoSmb) -> T): T =
        withContext(Dispatchers.IO) {
            val atual = perfis().firstOrNull { it.semEstado() == perfil.semEstado() } ?: throw IOException()
            val destino = DestinoSmb(atual, PerfilStore(context).senha(atual.id))
            try {
                acao(destino)
            } finally {
                destino.fechar()
            }
        }

    private class Leitura(private val arquivos: Arquivos) {
        var parcial = false
            private set

        fun texto(caminho: List<String>, entrada: DestinoSmb.Entrada): String? = ler {
            bytes(caminho, entrada, MAX_TEXTO).decodeToString(throwOnInvalidSequence = true)
                .removePrefix("\uFEFF").takeUnless { it.isBlank() }
        }

        fun imagem(caminho: List<String>, entrada: DestinoSmb.Entrada): Bitmap? = ler {
            val dados = bytes(caminho, entrada, MAX_IMAGEM)
            val limites = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(dados, 0, dados.size, limites)
            val maiorLado = maxOf(limites.outWidth, limites.outHeight)
            if (limites.outMimeType != "image/jpeg" || limites.outWidth <= 0 || limites.outHeight <= 0) {
                throw IOException()
            }
            var amostra = 1
            while (maiorLado / amostra > MAX_LADO_BITMAP) amostra *= 2
            val opcoes = BitmapFactory.Options().apply { inSampleSize = amostra }
            BitmapFactory.decodeByteArray(dados, 0, dados.size, opcoes) ?: throw IOException()
        }

        private fun bytes(caminho: List<String>, entrada: DestinoSmb.Entrada, limite: Int): ByteArray {
            if (entrada.tamanho > limite) throw IOException()
            return arquivos.ler(caminho + entrada.nome, limite)
        }

        private inline fun <T> ler(acao: () -> T?): T? = try {
            acao()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            parcial = true
            null
        }
    }

    companion object {
        const val IMAGENS_POR_PAGINA = 4
        private val PDF = Regex("SPEECH_RT_[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}\\.pdf")
        private const val MAX_TEXTO = 256 * 1024
        private const val MAX_IMAGEM = 16 * 1024 * 1024
        private const val MAX_LADO_BITMAP = 1280
    }
}
