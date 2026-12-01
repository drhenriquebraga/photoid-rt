package com.radioterapia.ai.sync

import android.app.Instrumentation
import android.os.Bundle
import com.radioterapia.ai.sync.destino.Destinos
import java.io.File
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.security.MessageDigest

/**
 * Os destinos FTP, SFTP e WebDAV rodando DENTRO do app, no Android, contra
 * servidores de teste no computador (servidores-teste, tarefa `abrir`), que o
 * emulador enxerga em 10.0.2.2. Usuário, senha, pasta e foto são sintéticos.
 *
 * Devolve uma linha por destino com o SHA-256 do que foi enviado, para a
 * conferência no computador, byte a byte.
 */
class DestinosServidorRealInstrumentation(private val instrumentation: Instrumentation) {

    fun run(argumentos: Bundle?): String {
        val host = argumentos?.getString("destinosHost") ?: "10.0.2.2"
        val ctx = instrumentation.targetContext
        val pasta = File(ctx.cacheDir, "e2e_destinos").apply { deleteRecursively(); mkdirs() }
        val linhas = mutableListOf<String>()

        // O verbo que o adaptador antigo pedia ao HttpURLConnection do Android.
        linhas += "mkcol_httpurlconnection=" + try {
            (URL("http://$host:8088/dav/").openConnection() as HttpURLConnection).requestMethod = "MKCOL"
            "aceito"
        } catch (e: ProtocolException) {
            "recusado (${e.message})"
        }

        for ((tipo, perfil) in perfis(host)) {
            val destino = Destinos.criar(ctx, perfil, SENHA)
            try {
                val log = LogConexao()
                check(destino.testar(log)) { "$tipo: teste de conexão falhou\n${log.texto()}" }
                val conteudo = fotoSintetica(perfil.tipo.ordinal + 3)
                val local = File(pasta, "${tipo}_$NOME_FOTO").apply { writeBytes(conteudo) }
                val r = destino.enviar(local, PASTA_PACIENTE, NOME_FOTO, LogConexao())
                check(r.sucesso) { "$tipo: envio falhou — ${r.erro}" }
                val remoto = destino.tamanhoRemoto(PASTA_PACIENTE, NOME_FOTO)
                check(remoto == conteudo.size.toLong()) { "$tipo: tamanho remoto $remoto" }
                linhas += "$tipo=ok bytes=${conteudo.size} sha256=${sha256(conteudo)}"
            } finally {
                destino.fechar()
            }
        }

        // Servidor fora do ar: porta sem ninguém. A rodada precisa pausar.
        for ((tipo, perfil) in perfis(host, portaMorta = true)) {
            val destino = Destinos.criar(ctx, perfil, SENHA)
            try {
                val local = File(pasta, "fora_$tipo.jpg").apply { writeBytes(ByteArray(16)) }
                val r = destino.enviar(local, PASTA_PACIENTE, "fora.jpg", null)
                check(!r.sucesso && !r.permanente && r.conexaoInterrompida) {
                    "$tipo fora do ar: sucesso=${r.sucesso} permanente=${r.permanente} " +
                        "interrompida=${r.conexaoInterrompida} erro=${r.erro}"
                }
                linhas += "${tipo}_fora_do_ar=pausa"
            } finally {
                destino.fechar()
            }
        }
        pasta.deleteRecursively()
        return linhas.joinToString("; ")
    }

    private fun perfis(host: String, portaMorta: Boolean = false): List<Pair<String, PerfilSync>> {
        val morta = 2999
        return listOf(
            "ftp" to PerfilSync(id = "e2e-ftp", nome = "FTP sintético", tipo = PerfilSync.Tipo.FTP,
                host = host, porta = if (portaMorta) morta else 2121, usuario = USUARIO,
                caminhoRemoto = "e2e/ftp"),
            "sftp" to PerfilSync(id = "e2e-sftp", nome = "SFTP sintético", tipo = PerfilSync.Tipo.SFTP,
                host = host, porta = if (portaMorta) morta else 2222, usuario = USUARIO,
                caminhoRemoto = "/e2e/sftp"),
            "webdav" to PerfilSync(id = "e2e-dav", nome = "WebDAV sintético", tipo = PerfilSync.Tipo.WEBDAV,
                urlBase = "http://$host:${if (portaMorta) morta else 8088}/dav/", usuario = USUARIO,
                caminhoRemoto = "e2e/webdav"),
        )
    }

    private fun fotoSintetica(semente: Int, tamanho: Int = 300_007): ByteArray =
        ByteArray(tamanho) { i ->
            when ((i + semente) % 9) {
                0 -> 0x0D
                1 -> 0x0A
                2 -> 0x00
                3 -> 0x1A
                4 -> 0xFF.toByte()
                else -> ((i * 31 + semente) and 0xFF).toByte()
            }
        }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    private fun sha256(dados: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(dados).joinToString("") { "%02x".format(it) }

    private companion object {
        const val USUARIO = "photoid-teste"
        const val SENHA = "senha-sintetica-1"
        const val PASTA_PACIENTE = "PHOTOS/MARIA DA SILVA SINTETICA - 900001"
        const val NOME_FOTO = "M_S_S_ROST_04_OUT_2026_14_05_09_1.jpg"
    }
}
