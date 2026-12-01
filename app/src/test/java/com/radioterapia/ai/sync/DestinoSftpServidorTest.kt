package com.radioterapia.ai.sync

import com.radioterapia.ai.servidores.ServidorSftp
import com.radioterapia.ai.sync.ServidoresDeTeste.NOME_FOTO
import com.radioterapia.ai.sync.ServidoresDeTeste.PASTA_PACIENTE
import com.radioterapia.ai.sync.ServidoresDeTeste.SENHA
import com.radioterapia.ai.sync.ServidoresDeTeste.USUARIO
import com.radioterapia.ai.sync.ServidoresDeTeste.fotoSintetica
import com.radioterapia.ai.sync.ServidoresDeTeste.gravar
import com.radioterapia.ai.sync.ServidoresDeTeste.sobrasDeProva
import com.radioterapia.ai.sync.destino.DestinoSftp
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

/**
 * O adaptador SFTP contra um servidor SSH de verdade (Apache MINA SSHD) no
 * loopback, com autenticação por senha e o subsistema SFTP.
 */
class DestinoSftpServidorTest {
    @get:Rule val pasta = TemporaryFolder()

    private lateinit var raiz: File
    private var servidor: ServidorSftp? = null
    private var porta = 0

    private fun subir() {
        servidor = ServidorSftp.subir(raiz, File(pasta.root, "chave-servidor.ser"), "127.0.0.1", porta,
            USUARIO, SENHA)
    }

    @Before fun preparar() {
        raiz = pasta.newFolder("raiz-sftp")
        porta = ServidoresDeTeste.portaLivre()
    }

    @After fun descer() {
        servidor?.close()
    }

    private fun destino(caminho: String = "photoid/rt", senha: String = SENHA) = DestinoSftp(
        PerfilSync(id = "sftp-teste", nome = "SFTP sintético", tipo = PerfilSync.Tipo.SFTP,
            host = "127.0.0.1", porta = porta, usuario = USUARIO, caminhoRemoto = caminho), senha)

    private fun enviar(d: DestinoSftp, conteudo: ByteArray, nome: String = NOME_FOTO): DestinoSync.Resultado {
        val local = gravar(pasta.newFolder(), nome, conteudo)
        return d.enviar(local, PASTA_PACIENTE, nome)
    }

    @Test fun `teste de conexao cria a pasta remota e nao deixa arquivo de prova`() {
        subir()
        val d = destino()
        val log = LogConexao()
        try {
            assertTrue(log.texto(), d.testar(log))
        } finally { d.fechar() }
        assertTrue(File(raiz, "photoid/rt").isDirectory)
        assertEquals(emptyList<File>(), sobrasDeProva(raiz))
    }

    @Test fun `foto vai para pasta de paciente nova com os mesmos bytes`() {
        subir()
        val d = destino()
        val foto = fotoSintetica()
        try {
            val r = enviar(d, foto)
            assertTrue(r.erro, r.sucesso)
        } finally { d.fechar() }
        assertArrayEquals(foto, File(raiz, "photoid/rt/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `segundo arquivo na mesma pasta e sobrescrita do mesmo nome`() {
        subir()
        val d = destino()
        val primeira = fotoSintetica(semente = 1)
        val segunda = fotoSintetica(tamanho = 120_001, semente = 2)
        try {
            assertTrue(enviar(d, primeira).sucesso)
            assertTrue(enviar(d, primeira, nome = "M_S_S_POS_04_OUT_2026_14_06_30_1.jpg").sucesso)
            assertTrue(enviar(d, segunda).sucesso)
            assertEquals(segunda.size.toLong(), d.tamanhoRemoto(PASTA_PACIENTE, NOME_FOTO))
            assertEquals(-1L, d.tamanhoRemoto(PASTA_PACIENTE, "nao_existe.jpg"))
        } finally { d.fechar() }
        assertArrayEquals(segunda, File(raiz, "photoid/rt/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `senha recusada e recusa permanente`() {
        subir()
        val d = destino(senha = "senha-errada")
        try {
            val r = enviar(d, fotoSintetica(tamanho = 10))
            assertFalse(r.sucesso)
            assertTrue(r.erro, r.permanente)
        } finally { d.fechar() }
    }

    @Test fun `pasta remota com acento chega com o nome certo`() {
        subir()
        val d = destino(caminho = "Fotografias de posição")
        val foto = fotoSintetica(tamanho = 2_000)
        try {
            val r = enviar(d, foto)
            assertTrue(r.erro, r.sucesso)
        } finally { d.fechar() }
        assertArrayEquals(foto,
            File(raiz, "Fotografias de posição/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `caminho que comeca com barra e absoluto no servidor`() {
        subir()
        val d = destino(caminho = "/dados/photoid")
        try {
            val r = enviar(d, fotoSintetica(tamanho = 500))
            assertTrue(r.erro, r.sucesso)
        } finally { d.fechar() }
        assertTrue(File(raiz, "dados/photoid/$PASTA_PACIENTE/$NOME_FOTO").isFile)
    }

    @Test fun `servidor reiniciado entre dois envios reconecta`() {
        subir()
        val d = destino()
        try {
            assertTrue(enviar(d, fotoSintetica(tamanho = 900)).sucesso)
            servidor?.close()
            subir()
            val r = enviar(d, fotoSintetica(tamanho = 901), nome = "M_S_S_POS_04_OUT_2026_14_06_31_1.jpg")
            assertTrue("o servidor reiniciou; o envio seguinte precisa reconectar: ${r.erro}", r.sucesso)
        } finally { d.fechar() }
    }

    @Test fun `servidor fora do ar pausa a rodada sem recusa permanente`() {
        val d = destino()
        try {
            val r = enviar(d, fotoSintetica(tamanho = 10))
            assertFalse(r.sucesso)
            assertFalse(r.permanente)
            assertTrue("servidor inalcançável precisa pausar a rodada: ${r.erro}", r.conexaoInterrompida)
        } finally { d.fechar() }
    }

    @Test fun `paciente novo debaixo de pasta que o teste de conexao ja criou`() {
        subir()
        val d = destino(caminho = "/dados/photoid")
        val foto = fotoSintetica(tamanho = 4_000)
        try {
            assertTrue(d.testar(LogConexao()))
            val r = enviar(d, foto)
            assertTrue("mkdir em nível que já existe não pode derrubar o envio: ${r.erro}", r.sucesso)
        } finally { d.fechar() }
        assertArrayEquals(foto, File(raiz, "dados/photoid/$PASTA_PACIENTE/$NOME_FOTO").readBytes())
    }

    @Test fun `nada que ja estava no destino e apagado`() {
        subir()
        val existente = File(raiz, "photoid/rt/$PASTA_PACIENTE").apply { mkdirs() }
        val alheio = gravar(existente, "LEIA-ME.txt", "arquivo da instituição".toByteArray())
        val d = destino()
        try {
            assertTrue(d.testar(LogConexao()))
            assertTrue(enviar(d, fotoSintetica(tamanho = 50)).sucesso)
        } finally { d.fechar() }
        assertEquals("arquivo da instituição", alheio.readText())
    }
}
