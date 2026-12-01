package com.radioterapia.ai.sync

import com.radioterapia.ai.servidores.ServidorWebDav
import com.radioterapia.ai.sync.ServidoresDeTeste.NOME_FOTO
import com.radioterapia.ai.sync.ServidoresDeTeste.PASTA_PACIENTE
import com.radioterapia.ai.sync.ServidoresDeTeste.SENHA
import com.radioterapia.ai.sync.ServidoresDeTeste.USUARIO
import com.radioterapia.ai.sync.ServidoresDeTeste.fotoSintetica
import com.radioterapia.ai.sync.ServidoresDeTeste.gravar
import com.radioterapia.ai.sync.ServidoresDeTeste.sobrasDeProva
import com.radioterapia.ai.sync.destino.DestinoWebDav
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * O adaptador WebDAV contra um servidor WebDAV de verdade (o WebdavServlet do
 * Tomcat) no loopback, com autenticação Basic, por HTTP e por HTTPS.
 */
class DestinoWebDavServidorTest {
    @get:Rule val pasta = TemporaryFolder()

    private lateinit var raiz: File
    private var servidor: ServidorWebDav? = null
    private var fabricaOriginal: SSLSocketFactory? = null

    /** Sobe o servidor e faz o cliente confiar no certificado dele, e só nele. */
    private fun subir(nomeNoCertificado: String = "127.0.0.1"): ServidorWebDav {
        val s = ServidorWebDav.subir(raiz, pasta.newFolder(), "127.0.0.1", 0, 0, nomeNoCertificado,
            USUARIO, SENHA)
        servidor = s
        if (fabricaOriginal == null) fabricaOriginal = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(s.fabricaQueConfia())
        return s
    }

    @Before fun preparar() {
        raiz = pasta.newFolder("raiz-dav")
    }

    @After fun descer() {
        servidor?.close()
        fabricaOriginal?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
    }

    private fun destino(url: String, caminho: String = "photoid/rt", senha: String = SENHA) = DestinoWebDav(
        PerfilSync(id = "dav-teste", nome = "WebDAV sintético", tipo = PerfilSync.Tipo.WEBDAV,
            urlBase = url, usuario = USUARIO, caminhoRemoto = caminho), senha)

    private fun http(s: ServidorWebDav) = "http://127.0.0.1:${s.porta()}/dav/"
    private fun https(s: ServidorWebDav) = "https://127.0.0.1:${s.portaTls()}/dav/"

    private fun enviar(d: DestinoWebDav, conteudo: ByteArray, nome: String = NOME_FOTO): DestinoSync.Resultado {
        val local = gravar(pasta.newFolder(), nome, conteudo)
        return d.enviar(local, PASTA_PACIENTE, nome)
    }

    @Test fun `teste de conexao cria a pasta remota e nao deixa arquivo de prova`() {
        val s = subir()
        val log = LogConexao()
        assertTrue(log.texto(), destino(http(s)).testar(log))
        assertTrue(File(raiz, "photoid/rt").isDirectory)
        assertEquals(emptyList<File>(), sobrasDeProva(raiz))
    }

    @Test fun `foto vai para pasta de paciente nova com os mesmos bytes`() {
        val s = subir()
        val foto = fotoSintetica()
        val r = enviar(destino(http(s)), foto)
        assertTrue(r.erro, r.sucesso)
        assertArrayEquals(foto, File(raiz, "photoid/rt/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `por https a pasta nova tambem e criada`() {
        val s = subir()
        val foto = fotoSintetica(tamanho = 70_001)
        val d = destino(https(s))
        val log = LogConexao()
        assertTrue(log.texto(), d.testar(log))
        val r = enviar(d, foto)
        assertTrue(r.erro, r.sucesso)
        assertArrayEquals(foto, File(raiz, "photoid/rt/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `certificado de outro nome e recusado`() {
        val s = subir(nomeNoCertificado = "outro.servidor.sintetico")
        val r = enviar(destino(https(s)), fotoSintetica(tamanho = 100))
        assertFalse("certificado emitido para outro nome não pode ser aceito", r.sucesso)
        assertFalse(File(raiz, "photoid").exists())
    }

    @Test fun `segundo arquivo na mesma pasta e sobrescrita do mesmo nome`() {
        val s = subir()
        val d = destino(http(s))
        val primeira = fotoSintetica(semente = 1)
        val segunda = fotoSintetica(tamanho = 120_001, semente = 2)
        assertTrue(enviar(d, primeira).sucesso)
        assertTrue(enviar(d, primeira, nome = "M_S_S_POS_04_OUT_2026_14_06_30_1.jpg").sucesso)
        assertTrue(enviar(d, segunda).sucesso)
        assertEquals(segunda.size.toLong(), d.tamanhoRemoto(PASTA_PACIENTE, NOME_FOTO))
        assertEquals(-1L, d.tamanhoRemoto(PASTA_PACIENTE, "nao_existe.jpg"))
        assertArrayEquals(segunda, File(raiz, "photoid/rt/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `senha recusada e recusa permanente`() {
        val s = subir()
        val r = enviar(destino(http(s), senha = "senha-errada"), fotoSintetica(tamanho = 10))
        assertFalse(r.sucesso)
        assertTrue(r.erro, r.permanente)
    }

    @Test fun `pasta remota com acento e espaco chega com o nome certo`() {
        val s = subir()
        val foto = fotoSintetica(tamanho = 2_000)
        val r = enviar(destino(http(s), caminho = "Fotografias de posição"), foto)
        assertTrue(r.erro, r.sucesso)
        assertArrayEquals(foto,
            File(raiz, "Fotografias de posição/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `servidor fora do ar pausa a rodada sem recusa permanente`() {
        val livre = ServidoresDeTeste.portaLivre()
        val r = enviar(destino("http://127.0.0.1:$livre/dav/"), fotoSintetica(tamanho = 10))
        assertFalse(r.sucesso)
        assertFalse(r.permanente)
        assertTrue("servidor inalcançável precisa pausar a rodada: ${r.erro}", r.conexaoInterrompida)
    }

    @Test fun `nada que ja estava no destino e apagado`() {
        val s = subir()
        val existente = File(raiz, "photoid/rt/$PASTA_PACIENTE").apply { mkdirs() }
        val alheio = gravar(existente, "LEIA-ME.txt", "arquivo da instituição".toByteArray())
        val d = destino(http(s))
        assertTrue(d.testar(LogConexao()))
        assertTrue(enviar(d, fotoSintetica(tamanho = 50)).sucesso)
        assertEquals("arquivo da instituição", alheio.readText())
    }
}
