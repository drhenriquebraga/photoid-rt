package com.radioterapia.ai.csv

import android.content.Context
import android.util.AtomicFile
import com.radioterapia.ai.sync.PerfilStore
import com.radioterapia.ai.sync.PerfilSync
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.sync.destino.DestinoSmb
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

/** Cópia privada para consulta. A publicação da base é exclusiva da instituição. */
internal object BasePacientesInstitucional {
    enum class Resultado { ATUALIZADA, SEM_FONTE, FONTES_AMBIGUAS, AUSENTE, INVALIDA, FALHA, INTERROMPIDA }

    private const val ARQUIVO = "base_pacientes_institucional.snapshot"
    private const val TAM_HASH = 64
    private val travaAtualizacao = ReentrantLock()
    private val travaSnapshot = Any()
    private var emMemoria: Snapshot? = null

    private data class Snapshot(
        val raiz: String,
        val hashConteudo: String,
        val geracao: BasePacientesCsv.Geracao,
    )

    internal data class Fonte(val raiz: String, val perfil: PerfilSync)

    /** A ordem dos perfis só decide a credencial quando todos apontam para a mesma raiz. */
    internal fun fontes(perfis: List<PerfilSync>): List<Fonte> =
        perfis.filter { it.ativo && it.utilizavel() && it.usaIntegracaoSpeech() }
            .map { Fonte(chaveRaiz(it), it.semEstado()) }
            .distinctBy(Fonte::raiz)

    private fun chaveRaiz(p: PerfilSync): String {
        // A caixa do caminho é preservada: um compartilhamento Samba pode
        // distinguir duas pastas que só diferem por maiúsculas e minúsculas.
        val chave = listOf(
            p.host.trim().lowercase(Locale.ROOT),
            p.portaEfetiva().toString(),
            p.share.trim(),
            p.caminhoRemoto.trim('/', '\\').replace('\\', '/'),
        ).joinToString("\u0000")
        return sha256(chave.toByteArray(Charsets.UTF_8))
    }

    /** I/O de rede e disco. Chamado pelo Worker, fora da thread principal. */
    fun atualizar(context: Context, continuar: () -> Boolean): Resultado {
        val config = SyncConfig(context)
        if (!config.ativo || !continuar() || !travaAtualizacao.tryLock()) return Resultado.INTERROMPIDA
        return try {
            val store = PerfilStore(context)
            val candidatas = fontes(store.listar())
            if (candidatas.isEmpty()) return Resultado.SEM_FONTE
            val fonte = candidatas.singleOrNull() ?: return Resultado.FONTES_AMBIGUAS
            if (!config.ativo || !continuar()) return Resultado.INTERROMPIDA
            val destino = DestinoSmb(fonte.perfil, store.senha(fonte.perfil.id))
            val bytes = try {
                destino.lerBasePacientes(BasePacientesCsv.LIMITE)
            } finally {
                destino.fechar()
            } ?: return Resultado.AUSENTE
            if (!config.ativo || !continuar()) return Resultado.INTERROMPIDA
            val hash = sha256(bytes)
            synchronized(travaSnapshot) {
                if (fontes(store.listar()).singleOrNull() != fonte || !config.ativo || !continuar()) {
                    return Resultado.INTERROMPIDA
                }
                val atual = snapshot(context)
                if (atual?.raiz == fonte.raiz && atual.hashConteudo == hash) return Resultado.ATUALIZADA
                val geracao = BasePacientesCsv.ler(bytes) ?: return Resultado.INVALIDA
                salvar(context, fonte.raiz, bytes)
                emMemoria = Snapshot(fonte.raiz, hash, geracao)
            }
            Resultado.ATUALIZADA
        } catch (_: Exception) {
            // Sem dados de identidade ou caminhos do hospital no resultado.
            Resultado.FALHA
        } finally {
            travaAtualizacao.unlock()
        }
    }

    /** A base antiga fica em disco após falha, mas nunca vale para uma raiz diferente. */
    fun paraConsulta(context: Context): BasePacientesCsv.Geracao? {
        val fonte = fontes(PerfilStore(context).listar()).singleOrNull() ?: return null
        return daRaiz(context, fonte.raiz)
    }

    /** O envio carrega uma geração por perfil/rodada, para conferir a pasta de cada paciente. */
    fun paraPerfil(context: Context, perfil: PerfilSync): BasePacientesCsv.Geracao? {
        if (!perfil.usaIntegracaoSpeech()) return null
        val fonte = fontes(PerfilStore(context).listar()).singleOrNull() ?: return null
        return daRaiz(context, fonte.raiz.takeIf { it == chaveRaiz(perfil) } ?: return null)
    }

    private fun daRaiz(context: Context, raiz: String): BasePacientesCsv.Geracao? {
        return synchronized(travaSnapshot) {
            snapshot(context)?.takeIf { it.raiz == raiz }?.geracao
        }
    }

    // O hash da raiz e o CSV são publicados na mesma troca atômica. Guardar
    // metadados em um segundo arquivo permitiria consultar a base de outro
    // destino se o aparelho parasse entre as duas gravações.
    private fun salvar(context: Context, raiz: String, bytes: ByteArray) {
        val arquivo = arquivo(context)
        val saida = arquivo.startWrite()
        try {
            saida.write(raiz.toByteArray(Charsets.US_ASCII))
            saida.write('\n'.code)
            saida.write(bytes)
            arquivo.finishWrite(saida)
        } catch (e: Exception) {
            arquivo.failWrite(saida)
            throw e
        }
    }

    private fun snapshot(context: Context): Snapshot? {
        emMemoria?.let { return it }
        return try {
            arquivo(context).openRead().use { entrada ->
                val maximo = TAM_HASH + 1L + BasePacientesCsv.LIMITE
                if (entrada.channel.size() !in (TAM_HASH + 2L)..maximo) return null
                val bytes = entrada.readBytes()
                if (bytes[TAM_HASH] != '\n'.code.toByte()) return null
                val raiz = String(bytes, 0, TAM_HASH, Charsets.US_ASCII)
                val conteudo = bytes.copyOfRange(TAM_HASH + 1, bytes.size)
                val geracao = BasePacientesCsv.ler(conteudo) ?: return null
                Snapshot(raiz, sha256(conteudo), geracao).also { emMemoria = it }
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun arquivo(context: Context): AtomicFile =
        AtomicFile(File(context.noBackupFilesDir, ARQUIVO))

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
