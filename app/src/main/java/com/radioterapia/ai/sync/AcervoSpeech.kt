package com.radioterapia.ai.sync

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import com.radioterapia.ai.sync.destino.DestinoSmb.Entrada
import com.radioterapia.ai.treatment.ProtocoloSpeech
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Cópia privada do Microfone. A base que o MotorSync envia não contém esta pasta. */
internal class AcervoSpeech(
    raiz: File,
    private val agora: () -> Long = System::currentTimeMillis,
    private val reservaBytes: Long = 256L * MIB,
    private val publicar: (File, File) -> Unit,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "speech"), publicar = { origem, destino ->
        try {
            Os.rename(origem.path, destino.path)
        } catch (e: ErrnoException) {
            throw IOException(e)
        }
    })

    private val raiz = raiz.canonicalFile

    class SemEspaco : IOException()

    fun diaNaJanela(pastaDia: String): Boolean =
        ProtocoloSpeech.dataDaPasta(pastaDia)?.let { it in janela() } == true

    private fun janela(): ClosedRange<String> {
        val hoje = agora()
        val calendario = Calendar.getInstance(Locale.ROOT).apply {
            timeInMillis = hoje
            add(Calendar.MONTH, -6)
        }
        val formato = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        return formato.format(calendario.time)..formato.format(Date(hoje))
    }

    fun listarSessoes(perfil: PerfilSync, nome: String, prontuario: String): List<ProtocoloSpeech.Sessao> {
        if (!perfil.usaIntegracaoSpeech() || temConflito(perfil, prontuario)) return emptyList()
        val paciente = pastaPaciente(perfil, nome, prontuario)
        val intervalo = janela()
        val candidatas = filhos(paciente).map { PastaPacienteSmb.Candidata(it.name, it.isDirectory) }
        val pastas = PastaPacienteSmb.resolver(nome, prontuario, candidatas, incluirVariantes = true)
            as? PastaPacienteSmb.Resultado.Encontrada ?: return emptyList()
        return (listOf(pastas.pasta) + pastas.irmas).flatMap { pasta ->
            filhos(File(paciente, pasta)).filter { it.isDirectory }.flatMap dia@{ dia ->
                val data = ProtocoloSpeech.dataDaPasta(dia.name) ?: return@dia emptyList()
                if (data !in intervalo) return@dia emptyList()
                filhos(dia).mapNotNull { sessao ->
                    val descricao = ProtocoloSpeech.sessao(pasta, dia.name, entrada(sessao))
                        ?: return@mapNotNull null
                    val caminho = listOf(pasta, dia.name, sessao.name)
                    descricao.takeIf { temArquivo(sessao, caminho) }
                }
            }
        }.sortedWith(ProtocoloSpeech.ordemSessoes).distinctBy { it.id.lowercase(Locale.ROOT) }
    }

    fun listarPasta(perfil: PerfilSync, nome: String, prontuario: String, segmentos: List<String>): List<Entrada> {
        val diretorio = caminho(perfil, nome, prontuario, segmentos) ?: return emptyList()
        return filhos(diretorio).filter { filho ->
            val relativo = segmentos + filho.name
            if (filho.isDirectory) pastaValida(relativo) else limiteArquivo(relativo) > 0
        }.map(::entrada)
    }

    fun arquivo(perfil: PerfilSync, nome: String, prontuario: String, segmentos: List<String>): File? {
        val limite = limiteArquivo(segmentos)
        if (limite == 0L) return null
        return caminho(perfil, nome, prontuario, segmentos)?.takeIf { it.isFile && it.length() <= limite }
    }

    fun lerArquivo(perfil: PerfilSync, nome: String, prontuario: String,
                   segmentos: List<String>, limite: Int): ByteArray {
        val arquivo = arquivo(perfil, nome, prontuario, segmentos) ?: throw IOException()
        if (limite <= 0 || arquivo.length() > limite) throw IOException()
        return arquivo.inputStream().use { entrada ->
            val saida = ByteArrayOutputStream(minOf(limite, 8 * 1024))
            val bloco = ByteArray(8 * 1024)
            while (true) {
                val lidos = entrada.read(bloco)
                if (lidos < 0) break
                if (lidos > limite - saida.size()) throw IOException()
                saida.write(bloco, 0, lidos)
            }
            saida.toByteArray()
        }
    }

    fun atualizado(perfil: PerfilSync, nome: String, prontuario: String,
                   segmentos: List<String>, entrada: Entrada): Boolean =
        arquivo(perfil, nome, prontuario, segmentos)?.let { atualizado(it, entrada) } == true

    fun guardar(perfil: PerfilSync, nome: String, prontuario: String, segmentos: List<String>,
                entrada: Entrada, continuar: () -> Boolean = { true }, copiar: (OutputStream) -> Long): Boolean {
        val limite = limiteArquivo(segmentos)
        if (limite <= 0 || entrada.diretorio || entrada.nome != segmentos.last() ||
            entrada.tamanho !in 0..limite) throw IOException()
        val final = caminho(perfil, nome, prontuario, segmentos) ?: throw IOException()
        if (atualizado(final, entrada)) return false
        if (!continuar()) throw InterruptedIOException()
        val pasta = final.parentFile ?: throw IOException()
        garantirDiretorio(pasta)
        if (pasta.usableSpace < reservaBytes + entrada.tamanho) throw SemEspaco()

        val temporario = File.createTempFile(".speech-", ".part", pasta)
        try {
            FileOutputStream(temporario).use { saida ->
                if (copiar(saida) != entrada.tamanho || temporario.length() != entrada.tamanho) throw IOException()
                saida.fd.sync()
            }
            if (entrada.modificadoEm > 0) temporario.setLastModified(entrada.modificadoEm)
            if (!continuar()) throw InterruptedIOException()
            // Android renomeia dentro do mesmo diretório. Até aqui, a versão
            // anterior continuou inteira e disponível para quem já abriu o arquivo.
            if (!semLink(final)) throw IOException()
            publicar(temporario, final)
            return true
        } finally {
            temporario.delete()
        }
    }

    fun expirar() {
        val inicio = janela().start
        val limiteTemporario = agora() - 86_400_000L
        val namespaces = filhos(raiz).filter { it.isDirectory && HASH.matches(it.name) }
        val pacientes = namespaces.flatMap { namespace -> filhos(namespace).filter { HASH.matches(it.name) } }
        for (paciente in pacientes) for (pasta in filhos(paciente)) for (dia in filhos(pasta)) {
            val data = ProtocoloSpeech.dataDaPasta(dia.name) ?: continue
            if (data < inicio) apagarDia(dia) else for (sessao in filhos(dia)) {
                limparTemporarios(sessao, limiteTemporario)
                limparTemporarios(File(sessao, "imagens"), limiteTemporario)
            }
        }
    }

    fun cursor(perfil: PerfilSync): String? = lerCursor(pastaPerfil(perfil))

    fun cursorPaciente(perfil: PerfilSync, nome: String, prontuario: String): String? =
        lerCursor(pastaPaciente(perfil, nome, prontuario))

    private fun lerCursor(pasta: File): String? = File(pasta, ".cursor").takeIf {
        semLink(it) && it.isFile && it.length() == 64L
    }?.let { runCatching { it.readText() }.getOrNull()?.takeIf(HASH::matches) }

    fun avancarCursor(perfil: PerfilSync, chave: String) = gravarCursor(pastaPerfil(perfil), chave)

    fun avancarCursorPaciente(perfil: PerfilSync, nome: String, prontuario: String, chave: String) =
        gravarCursor(pastaPaciente(perfil, nome, prontuario), chave)

    private fun gravarCursor(pasta: File, chave: String) {
        require(HASH.matches(chave))
        garantirDiretorio(pasta)
        val cursor = File(pasta, ".cursor")
        if (!semLink(cursor)) return
        val temporario = File.createTempFile(".cursor-", ".part", pasta)
        try {
            temporario.writeText(chave)
            publicar(temporario, cursor)
        } finally {
            temporario.delete()
        }
    }

    fun registrarConflito(perfil: PerfilSync, prontuario: String, conflito: Boolean) {
        val arquivo = marcaConflito(perfil, prontuario)
        if (!semLink(arquivo)) return
        if (conflito) {
            garantirDiretorio(arquivo.parentFile ?: throw IOException())
            arquivo.createNewFile()
        } else {
            arquivo.delete()
        }
    }

    fun temConflito(perfil: PerfilSync, prontuario: String): Boolean =
        marcaConflito(perfil, prontuario).let { semLink(it) && it.isFile }

    private fun marcaConflito(perfil: PerfilSync, prontuario: String): File =
        File(File(pastaPerfil(perfil), ".conflitos"), digest(PastaPacienteSmb.chaveProntuario(prontuario)))

    private fun atualizado(arquivo: File, entrada: Entrada): Boolean =
        entrada.modificadoEm > 0 && arquivo.isFile && arquivo.length() == entrada.tamanho &&
            arquivo.lastModified() == entrada.modificadoEm

    private fun caminho(perfil: PerfilSync, nome: String, prontuario: String, segmentos: List<String>): File? {
        if (!perfil.usaIntegracaoSpeech() || temConflito(perfil, prontuario) ||
            segmentos.isEmpty() || !segmentos.all(PastaPacienteSmb::segmentoSeguro)) return null
        if (segmentos.size >= 2 && !diaNaJanela(segmentos[1])) return null
        if (!pastaValida(segmentos) && limiteArquivo(segmentos) == 0L) return null
        val candidata = PastaPacienteSmb.Candidata(segmentos.first())
        val decisao = PastaPacienteSmb.resolver(nome, prontuario, listOf(candidata), incluirVariantes = true)
        if (decisao !is PastaPacienteSmb.Resultado.Encontrada) return null
        val alvo = segmentos.fold(pastaPaciente(perfil, nome, prontuario)) { pai, parte -> File(pai, parte) }
        return alvo.takeIf(::semLink)
    }

    private fun pastaPerfil(perfil: PerfilSync): File = File(raiz, digest(perfil.id, perfil.host.trim(),
        perfil.portaEfetiva().toString(), perfil.share.trim(), perfil.caminhoRemoto,
        perfil.protocolo, perfil.usuario.trim(), perfil.dominio.trim()))

    private fun pastaPaciente(perfil: PerfilSync, nome: String, prontuario: String): File = File(pastaPerfil(perfil),
        digest(PastaPacienteSmb.chaveNome(nome), prontuario.trim()))

    private fun temArquivo(pasta: File, segmentos: List<String>): Boolean = filhos(pasta).any { filho ->
        if (filho.isDirectory && filho.name == "imagens") {
            filhos(filho).any { it.isFile && limiteArquivo(segmentos + filho.name + it.name) > 0 }
        } else filho.isFile && limiteArquivo(segmentos + filho.name) > 0
    }

    private fun filhos(pasta: File): List<File> =
        if (semLink(pasta)) pasta.listFiles().orEmpty().filter(::semLink) else emptyList()

    private fun semLink(arquivo: File): Boolean = try {
        arquivo.canonicalFile == arquivo.absoluteFile
    } catch (_: IOException) { false }

    private fun garantirDiretorio(pasta: File) {
        if (!semLink(pasta) || (!pasta.isDirectory && !pasta.mkdirs())) throw IOException()
    }

    private fun apagarDia(pasta: File) {
        for (arquivo in filhos(pasta)) if (arquivo.isDirectory) apagarDia(arquivo) else arquivo.delete()
        if (semLink(pasta)) pasta.delete()
    }

    private fun limparTemporarios(pasta: File, limite: Long) {
        filhos(pasta).filter { it.isFile && it.name.startsWith(".speech-") && it.name.endsWith(".part") &&
            it.lastModified() < limite }.forEach { it.delete() }
    }

    private fun entrada(arquivo: File): Entrada =
        Entrada(arquivo.name, arquivo.isDirectory, arquivo.length(), modificadoEm = arquivo.lastModified())

    companion object {
        private const val MIB = 1024L * 1024
        private const val UUID = "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"
        private val SESSAO = Regex("SESSAO_$UUID")
        private val FOTO = Regex("$UUID\\.jpg")
        private val OCR = Regex("$UUID\\.txt")
        private val PDF = Regex("SPEECH_RT_$UUID\\.pdf")
        private val HASH = Regex("[a-f0-9]{64}")

        fun pastaValida(segmentos: List<String>): Boolean = when (segmentos.size) {
            1 -> true
            2 -> ProtocoloSpeech.dataDaPasta(segmentos[1]) != null
            3 -> ProtocoloSpeech.dataDaPasta(segmentos[1]) != null && SESSAO.matches(segmentos[2])
            4 -> pastaValida(segmentos.take(3)) && segmentos.last() == "imagens"
            else -> false
        }

        fun limiteArquivo(segmentos: List<String>): Long {
            if (segmentos.size !in 4..5 || !segmentos.all(PastaPacienteSmb::segmentoSeguro) ||
                !pastaValida(segmentos.dropLast(1))) return 0
            val nome = segmentos.last()
            return when {
                segmentos.size == 4 && (nome == "transcricao.txt" || nome == "notas.txt") -> 4 * MIB
                segmentos.size == 4 && PDF.matches(nome) -> 64 * MIB
                segmentos.size == 5 && segmentos[3] == "imagens" && FOTO.matches(nome) -> 16 * MIB
                segmentos.size == 5 && segmentos[3] == "imagens" && OCR.matches(nome) -> MIB
                else -> 0
            }
        }

        fun chavePaciente(prontuario: String): String = digest(PastaPacienteSmb.chaveProntuario(prontuario))

        fun chaveDia(pasta: String, dia: String): String = digest(pasta, dia)

        private fun digest(vararg partes: String): String = MessageDigest.getInstance("SHA-256")
            .digest(partes.joinToString("\u0000").toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
