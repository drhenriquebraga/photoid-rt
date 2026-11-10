package com.radioterapia.ai.voice

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.radioterapia.ai.sync.PastaPacienteSmb
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal data class IdentidadeConsultaVoz(val nome: String, val prontuario: String, val nascimento: String = "")

internal data class SessaoConsultaVoz(
    val id: String,
    val identidade: IdentidadeConsultaVoz,
    val dia: String,
    val criadaEm: Long,
)

/** Rascunhos privados de voz. O armazenamento só recebe metadados e texto. */
internal class ConsultaVozStore(
    private val raiz: File,
    private val sincronizarPasta: (File) -> Unit = {},
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "consulta_voz"), ::sincronizarPastaAndroid)

    fun criar(identidade: IdentidadeConsultaVoz): SessaoConsultaVoz = synchronized(TRAVA) {
        val paciente = identidade.copy(nome = identidade.nome.trim(), prontuario = identidade.prontuario.trim(),
            nascimento = identidade.nascimento.trim())
        require(identidadeValida(paciente))
        val agora = System.currentTimeMillis()
        val dia = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(agora))
        val sessao = SessaoConsultaVoz(UUID.randomUUID().toString(), paciente, dia, agora)
        garantirPasta(raiz)
        val prontuario = pastaPaciente(paciente).also(::garantirPasta)
        val pasta = prontuario.resolve(sessao.id)
        check(!pasta.exists())
        garantirPasta(pasta)
        val dados = JSONObject()
            .put("id", sessao.id).put("nome", paciente.nome)
            .put("prontuario", paciente.prontuario).put("nascimento", paciente.nascimento)
            .put("dia", dia).put("criadaEm", agora)
        escreverNovo(pasta.resolve(METADADOS), dados.toString())
        sessao
    }

    fun listar(identidade: IdentidadeConsultaVoz): List<SessaoConsultaVoz> = synchronized(TRAVA) {
        if (!identidadeValida(identidade)) return emptyList()
        pastaPaciente(identidade).listFiles().orEmpty()
            .filter { it.isDirectory && UUID_TEXTO.matches(it.name) }
            .mapNotNull(::lerSessao)
            .filter { corresponde(it.identidade, identidade) }
            .sortedWith(compareByDescending<SessaoConsultaVoz> { it.criadaEm }.thenBy { it.id })
    }

    fun lerTexto(sessao: SessaoConsultaVoz): String = synchronized(TRAVA) {
        lerTextoNaPasta(pastaValidada(sessao))
    }

    fun estaConfirmada(sessao: SessaoConsultaVoz): Boolean = synchronized(TRAVA) {
        pastaValidada(sessao).resolve(TRANSCRICAO).isFile
    }

    /** Persiste um bloco inteiro e devolve a transcrição recuperável até ele. */
    fun salvarBloco(sessao: SessaoConsultaVoz, texto: String): String = synchronized(TRAVA) {
        val pasta = pastaValidada(sessao)
        check(!pasta.resolve(TRANSCRICAO).exists())
        if (texto.isNotBlank()) {
            val blocos = pasta.resolve(BLOCOS)
            garantirPasta(blocos)
            val ultimo = listarBlocos(pasta).lastOrNull()?.name?.substringBefore('.')?.toInt() ?: -1
            check(ultimo < 99_999_999)
            escreverNovo(blocos.resolve((ultimo + 1).toString().padStart(8, '0') + ".txt"), texto)
        }
        lerTextoNaPasta(pasta)
    }

    /** O arquivo final é também o marcador de confirmação. O rascunho permanece recuperável. */
    fun confirmar(sessao: SessaoConsultaVoz): String? = synchronized(TRAVA) {
        val pasta = pastaValidada(sessao)
        val texto = lerTextoNaPasta(pasta)
        if (texto.isBlank()) return null
        val final = pasta.resolve(TRANSCRICAO)
        if (!final.isFile) escreverNovo(final, texto)
        texto
    }

    private fun pastaValidada(sessao: SessaoConsultaVoz): File {
        require(UUID_TEXTO.matches(sessao.id) && identidadeValida(sessao.identidade))
        val pasta = pastaPaciente(sessao.identidade).resolve(sessao.id)
        check(lerSessao(pasta) == sessao)
        return pasta
    }

    private fun pastaPaciente(identidade: IdentidadeConsultaVoz): File {
        val chave = PastaPacienteSmb.chaveNome(identidade.nome) + "\u0000" + identidade.prontuario.trim()
        val digest = MessageDigest.getInstance("SHA-256").digest(chave.toByteArray(Charsets.UTF_8))
        return raiz.resolve(digest.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) })
    }

    private fun lerSessao(pasta: File): SessaoConsultaVoz? = try {
        val json = JSONObject(pasta.resolve(METADADOS).readText(Charsets.UTF_8))
        val identidade = IdentidadeConsultaVoz(json.getString("nome"), json.getString("prontuario"),
            json.getString("nascimento"))
        val dia = json.getString("dia")
        val id = json.getString("id")
        if (id != pasta.name || !DIA.matches(dia) || !identidadeValida(identidade)) null
        else SessaoConsultaVoz(id, identidade, dia, json.getLong("criadaEm"))
    } catch (_: Exception) {
        null
    }

    private fun lerTextoNaPasta(pasta: File): String {
        val final = pasta.resolve(TRANSCRICAO)
        return if (final.isFile) final.readText(Charsets.UTF_8)
        else listarBlocos(pasta).joinToString("\n\n") { it.readText(Charsets.UTF_8) }
    }

    private fun listarBlocos(pasta: File): List<File> =
        pasta.resolve(BLOCOS).listFiles { arquivo -> arquivo.isFile && BLOCO.matches(arquivo.name) }
            .orEmpty().sortedBy(File::getName)

    private fun garantirPasta(pasta: File) {
        if (pasta.isDirectory) return
        check(pasta.mkdir())
        sincronizarPasta(checkNotNull(pasta.parentFile))
    }

    // Todos os alvos são novos. Uma falha no rename nunca cai em cópia por
    // cima: o leitor vê apenas blocos e confirmações integralmente publicados.
    private fun escreverNovo(destino: File, texto: String) {
        check(!destino.exists())
        val pai = checkNotNull(destino.parentFile)
        val temporario = File.createTempFile(".texto-", ".tmp", pai)
        try {
            FileOutputStream(temporario).use { saida ->
                saida.write(texto.toByteArray(Charsets.UTF_8))
                saida.fd.sync()
            }
            check(temporario.renameTo(destino))
            sincronizarPasta(pai)
        } finally {
            temporario.delete()
        }
    }

    companion object {
        val TRAVA = Any()
        val UUID_TEXTO = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val DIA = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val BLOCO = Regex("[0-9]{8}\\.txt")
        const val BLOCOS = "blocos"
        const val METADADOS = "sessao.json"
        const val TRANSCRICAO = "transcricao.txt"

        fun sincronizarPastaAndroid(pasta: File) {
            val fd = Os.open(pasta.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }

        fun identidadeValida(i: IdentidadeConsultaVoz): Boolean =
            PastaPacienteSmb.chaveNome(i.nome).isNotEmpty() && i.prontuario.isNotBlank() &&
                listOf(i.nome, i.prontuario, i.nascimento).none { valor -> valor.any { it.isISOControl() } }

        fun corresponde(a: IdentidadeConsultaVoz, b: IdentidadeConsultaVoz): Boolean =
            a.prontuario == b.prontuario.trim() && PastaPacienteSmb.nomesEquivalentes(a.nome, b.nome) &&
                (a.nascimento.isBlank() || b.nascimento.isBlank() || a.nascimento == b.nascimento.trim())
    }
}
