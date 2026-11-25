package com.radioterapia.ai.ui

import com.radioterapia.ai.patient.PatientCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FonteCartoesHistoricoLocalTest {
    @get:Rule val temporaria = TemporaryFolder()

    private fun paciente(nome: String = "Paciente Teste", id: String = "1001", simulacoes: Int = 1) =
        PatientCache.DadosPaciente(nome, id, "01/01/1980", simulacoes, 1L, equipamento = "Cadastro")

    private fun criar(pasta: File, nome: String, texto: String = "foto sintética", data: Long = 1000L): File =
        File(pasta, nome).apply {
            parentFile!!.mkdirs()
            writeText(texto)
            assertTrue(setLastModified(data))
        }

    private fun timeout(pasta: File, numero: String, equipamento: String, sitio: String) =
        criar(pasta, ".timeout_sim$numero.json",
            """{"ativo":true,"equipamento":"$equipamento","sitio":"$sitio"}""")

    @Test fun `usa simulacao real mais alta e ignora originais e arquivadas`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val pasta = File(base, "PACIENTE TESTE - 1001").apply { mkdirs() }
        timeout(pasta, "1", "Antigo", "Antigo")
        val metadado = timeout(pasta, "3", "Acelerador 3", "Tórax")
        val bytesAntes = metadado.readBytes()
        criar(pasta, "P_T_FSIM_NS2_25_NOV_2026_10_00_00_1.pdf")
        val rosto = criar(pasta, "P_T_ROST_NS2_25_NOV_2026_10_00_00_1.jpg", data = 2000L)
        criar(pasta, "P_T_ROST_NS2_25_NOV_2026_10_00_00_1_ORIGINAL.jpg", data = 5000L)
        criar(pasta, "P_T_ROST_NS2_25_NOV_2026_10_00_00_1_ARQ6000.jpg", data = 6000L)
        val p = paciente(simulacoes = 99)
        val resultado = FonteCartoesHistoricoLocal(base, listOf(p)).carregar(p)
        assertEquals(rosto, resultado.foto)
        assertEquals("Acelerador 3", resultado.equipamento)
        assertEquals("Tórax", resultado.sitio)
        assertArrayEquals(bytesAntes, metadado.readBytes())
    }

    @Test fun `metadado localizado e pasta de reirradiacao entram no numero real`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val pasta = File(base, "PACIENTE TESTE - 1001 NOVA SIMULACAO 3").apply { mkdirs() }
        timeout(pasta, "٤", "Equipamento 4", "Cabeça")
        val rosto = criar(pasta, "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val p = paciente()
        val resultado = FonteCartoesHistoricoLocal(base, listOf(p)).carregar(p)
        assertEquals(rosto, resultado.foto)
        assertEquals("Equipamento 4", resultado.equipamento)
        assertEquals("Cabeça", resultado.sitio)
    }

    @Test fun `nao reutiliza sitio antigo quando ultima simulacao nao tem timeout`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val pasta = File(base, "PACIENTE TESTE - 1001").apply { mkdirs() }
        timeout(pasta, "1", "Equipamento antigo", "Sítio antigo")
        criar(pasta, "P_T_FSIM_NS2_25_NOV_2026_10_00_00_1.pdf")
        val p = paciente()
        val resultado = FonteCartoesHistoricoLocal(base, listOf(p)).carregar(p)
        assertEquals("Cadastro", resultado.equipamento)
        assertEquals("", resultado.sitio)
    }

    @Test fun `homonimos tem fotos distintas e cadastro sem id nao adota nenhuma`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val a = paciente(id = "1001")
        val b = paciente(id = "2002")
        val semId = paciente(id = "")
        val fotoA = criar(File(base, "PACIENTE TESTE - 1001"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val fotoB = criar(File(base, "PACIENTE TESTE - 2002"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        criar(File(base, "PACIENTE TESTE"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg", data = 9000L)
        val fonte = FonteCartoesHistoricoLocal(base, listOf(a, b, semId))
        assertEquals(fotoA, fonte.carregar(a).foto)
        assertEquals(fotoB, fonte.carregar(b).foto)
        assertNull(fonte.carregar(semId).foto)
    }

    @Test fun `cadastro desempata ambiguidade mesmo com apenas pasta antiga no tablet`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        criar(File(base, "PACIENTE TESTE"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val a = paciente(id = "1001")
        val b = paciente(id = "2002")
        val fonte = FonteCartoesHistoricoLocal(base, listOf(a, b))
        assertNull(fonte.carregar(a).foto)
        assertNull(fonte.carregar(b).foto)
    }

    @Test fun `ids que diferem por pontuacao nao compartilham fotos`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val a = paciente(id = "AB-1")
        val b = paciente(id = "AB1")
        val fotoB = criar(File(base, "PACIENTE TESTE - AB1"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val fonte = FonteCartoesHistoricoLocal(base, listOf(a, b))
        assertNull(fonte.carregar(a).foto)
        assertEquals(fotoB, fonte.carregar(b).foto)
        val fotoA = criar(File(base, "PACIENTE TESTE - AB-1"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val novaFonte = FonteCartoesHistoricoLocal(base, listOf(a, b))
        assertEquals(fotoA, novaFonte.carregar(a).foto)
        assertEquals(fotoB, novaFonte.carregar(b).foto)
    }

    @Test fun `localiza pasta legada sem perder apostrofo do cadastro`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val p = paciente(nome = "Maria D'Arc", id = "123")
        val foto = criar(File(base, "MARIA DARC_123"), "M_D_ROST_25_NOV_2026_10_00_00_1.jpg")
        assertEquals(foto, FonteCartoesHistoricoLocal(base, listOf(p)).carregar(p).foto)
    }

    @Test fun `seiscentos cadastros leem raiz uma vez e somente pastas solicitadas`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val pacientes = (1..600).map { paciente(nome = "Paciente $it", id = it.toString()) }
        pacientes.forEach { File(base, "PACIENTE ${it.prontuario} - ${it.prontuario}").mkdirs() }
        val leituras = mutableMapOf<File, Int>()
        val fonte = FonteCartoesHistoricoLocal(base, pacientes, listar = { pasta ->
            leituras[pasta] = (leituras[pasta] ?: 0) + 1
            pasta.listFiles()?.toList().orEmpty()
        })
        val inexistente = paciente(nome = "Ausente", id = "9999")
        repeat(3) {
            assertNull(fonte.carregar(pacientes.first()).foto)
            assertNull(fonte.carregar(pacientes.last()).foto)
            assertNull(fonte.carregar(inexistente).foto)
        }
        assertEquals(1, leituras[base])
        assertEquals(3, leituras.size)
        assertTrue(leituras.values.all { it == 1 })
    }

    @Test fun `resolver nao pode substituir pasta validada pela da homonima`() = runBlocking {
        val base = temporaria.newFolder("PHOTOS")
        val a = paciente(id = "1001")
        val b = paciente(id = "2002")
        criar(File(base, "PACIENTE TESTE - 1001"), "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val outra = File(base, "PACIENTE TESTE - 2002")
        criar(outra, "P_T_ROST_25_NOV_2026_10_00_00_1.jpg")
        val fonte = FonteCartoesHistoricoLocal(base, listOf(a, b), resolver = { _, _, _ -> outra })
        assertNull(fonte.carregar(a).foto)
    }
}
