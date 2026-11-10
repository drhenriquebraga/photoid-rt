package com.radioterapia.ai.sync

import com.radioterapia.ai.sync.destino.DestinoSmb.Entrada
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AcervoSpeechTest {
    @get:Rule val temporaria = TemporaryFolder()
    private val perfil = PerfilSync("p", "Perfil", host = "host", share = "share", protocolo = "SMB3",
        integracaoSpeech = true)
    private val pasta = "ANA EXEMPLO - RT-001"
    private val sessao = "SESSAO_9d42b152-6b5f-4262-8a0a-069428a1a36a"
    private val dia = "SPEECH [2026-05-07]"
    private val caminho = listOf(pasta, dia, sessao, "transcricao.txt")

    @Test fun `janela inclui o primeiro e o ultimo dia e recusa datas fora dela`() {
        val acervo = novo()
        assertTrue(acervo.diaNaJanela(dia))
        assertTrue(acervo.diaNaJanela("SPEECH [2026-11-07]"))
        assertFalse(acervo.diaNaJanela("SPEECH [2026-05-06]"))
        assertFalse(acervo.diaNaJanela("SPEECH [2026-11-08]"))
        assertFalse(acervo.diaNaJanela("SPEECH [2026-09-31]"))
    }

    @Test fun `somente arquivos canonicos entram no acervo`() {
        assertTrue(AcervoSpeech.limiteArquivo(caminho) > 0)
        assertEquals(0L, AcervoSpeech.limiteArquivo(caminho.dropLast(1) + listOf("audio", "audio_000001.wav")))
        assertTrue(AcervoSpeech.limiteArquivo(caminho.dropLast(1) +
            "SPEECH_RT_9d42b152-6b5f-4262-8a0a-069428a1a36a.pdf") > 0)
        assertEquals(0L, AcervoSpeech.limiteArquivo(caminho.dropLast(1) + ".speech-rascunho.tmp"))
        assertEquals(0L, AcervoSpeech.limiteArquivo(caminho.dropLast(1) + "../../transcricao.txt"))
        assertEquals(0L, AcervoSpeech.limiteArquivo(caminho.dropLast(1) + listOf("audio", "audio_1.wav")))
    }

    @Test fun `a copia nao cruza prontuarios nem destinos de um perfil editado`() {
        val acervo = novo()
        assertTrue(guardar(acervo, "consulta"))
        assertArrayEquals("consulta".toByteArray(), acervo.lerArquivo(perfil, "Ana Exemplo", "RT-001", caminho, 32))
        assertNull(acervo.arquivo(perfil, "Ana Exemplo", "rt-001", caminho))
        assertNull(acervo.arquivo(perfil, "Ana Exemplo", "RT-002", caminho))
        assertNull(acervo.arquivo(perfil, "Alice Exemplo", "RT-001", caminho))
        assertNull(acervo.arquivo(perfil.copy(caminhoRemoto = "outra"), "Ana Exemplo", "RT-001", caminho))
        assertNull(acervo.arquivo(perfil.copy(id = "p2"), "Ana Exemplo", "RT-001", caminho))
        assertEquals(listOf(sessao), acervo.listarSessoes(perfil, "Ana Exemplo", "RT-001").map { it.pasta })
    }

    @Test fun `falha na transferencia mantem a copia completa anterior`() {
        val acervo = novo()
        assertTrue(guardar(acervo, "anterior"))
        val nova = Entrada("transcricao.txt", false, 6L, modificadoEm = 4000L)
        val resultado = runCatching {
            acervo.guardar(perfil, "Ana Exemplo", "RT-001", caminho, nova) { saida ->
                saida.write("no".toByteArray())
                throw IOException()
            }
        }
        assertTrue(resultado.isFailure)
        assertArrayEquals("anterior".toByteArray(), acervo.lerArquivo(perfil, "Ana Exemplo", "RT-001", caminho, 32))
        assertEquals(listOf("transcricao.txt"), acervo.listarPasta(perfil, "Ana Exemplo", "RT-001",
            caminho.dropLast(1)).map { it.nome })

        assertTrue(acervo.guardar(perfil, "Ana Exemplo", "RT-001", caminho, nova) { saida ->
            saida.write("atual!".toByteArray())
            6L
        })
        assertArrayEquals("atual!".toByteArray(), acervo.lerArquivo(perfil, "Ana Exemplo", "RT-001", caminho, 32))
    }

    @Test fun `cursor alterna o primeiro paciente e volta ao inicio no fim`() {
        val pacientes = listOf("001", "002", "003").map { ReceberSpeech.Paciente("Paciente $it", it) }
        val ordenados = ReceberSpeech.ordemGlobal(pacientes, null)
        val primeiro = AcervoSpeech.chavePaciente(ordenados.first().prontuario)
        assertEquals(ordenados.drop(1) + ordenados.first(), ReceberSpeech.ordemGlobal(pacientes, primeiro))
        val ultimo = AcervoSpeech.chavePaciente(ordenados.last().prontuario)
        assertEquals(ordenados, ReceberSpeech.ordemGlobal(pacientes, ultimo))
    }

    @Test fun `cursor do paciente distingue pasta e dia e depois completa a volta`() {
        val hoje = pasta to dia
        val novaSim = "${pasta} NOVA SIMULACAO 1" to dia
        val depois = pasta to "SPEECH [2026-06-07]"
        val dias = listOf(hoje, novaSim, depois)
        val cursor = AcervoSpeech.chaveDia(novaSim.first, novaSim.second)
        assertEquals(listOf(depois, hoje, novaSim), ReceberSpeech.ordemDias(dias, cursor))
    }

    private fun novo(): AcervoSpeech = AcervoSpeech(temporaria.newFolder("speech"), {
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse("2026-11-07")!!.time
    }, reservaBytes = 0, publicar = { origem, destino ->
        Files.move(origem.toPath(), destino.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    })

    private fun guardar(acervo: AcervoSpeech, texto: String): Boolean {
        val dados = texto.toByteArray()
        return acervo.guardar(perfil, "Ana Exemplo", "RT-001", caminho,
            Entrada("transcricao.txt", false, dados.size.toLong(), modificadoEm = 2000L)) { saida ->
            saida.write(dados)
            dados.size.toLong()
        }
    }
}
