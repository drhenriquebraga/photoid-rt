package com.radioterapia.ai.treatment

import com.radioterapia.ai.sync.destino.DestinoSmb.Entrada
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocoloSpeechTest {
    private val idA = "83407b95-fc61-4126-a276-15214eecb9b2"
    private val idB = "a77488b6-ec8e-48fc-82a6-e43d922d1f84"

    @Test fun `aceita data existente somente na pasta publicada pelo Microfone`() {
        assertEquals("2028-02-29", ProtocoloSpeech.dataDaPasta("SPEECH [2028-02-29]"))
        listOf("SPEECH [2026-02-29]", "SPEECH 2026-11-07", "SPEECH [0000-01-01]",
            "..\\SPEECH [2026-11-07]", "SPEECH [2026-11-07].tmp").forEach {
            assertNull(ProtocoloSpeech.dataDaPasta(it))
        }
    }

    @Test fun `sessoes validas sao ordenadas pela data e criacao mais recentes`() {
        val dia = "SPEECH [2026-11-07]"
        val base = "PACIENTE EXEMPLO - 123"
        val nova = "$base NOVA SIMULACAO 1"
        val sessoes = listOfNotNull(
            ProtocoloSpeech.sessao(base, dia, Entrada("SESSAO_$idA", true, 0, criadoEm = 100)),
            ProtocoloSpeech.sessao(nova, dia, Entrada("SESSAO_$idB", true, 0, criadoEm = 200)),
            ProtocoloSpeech.sessao(base, "SPEECH [2026-11-06]", Entrada("SESSAO_$idB", true, 0, criadoEm = 500)),
            ProtocoloSpeech.sessao(base, dia, Entrada("SESSAO_$idA.tmp", true, 0)),
            ProtocoloSpeech.sessao(base, dia, Entrada("SESSAO_$idA", false, 100)),
            ProtocoloSpeech.sessao(base, dia, Entrada("SESSAO_1-2-3-4-5", true, 0)),
        ).sortedWith(ProtocoloSpeech.ordemSessoes)

        assertEquals(listOf(idB, idA, idB), sessoes.map { it.id })
        assertEquals(listOf("2026-11-07", "2026-11-07", "2026-11-06"), sessoes.map { it.dia })
        assertEquals(listOf(nova, base, base), sessoes.map { it.pastaPaciente })
    }

    @Test fun `associa apenas OCR da mesma imagem e ignora temporarios e caminhos`() {
        val imagens = ProtocoloSpeech.imagens(listOf(
            Entrada("$idA.jpg", false, 100),
            Entrada("$idA.txt", false, 100),
            Entrada("$idB.txt", false, 100),
            Entrada("$idB.jpg.tmp", false, 100),
            Entrada("$idB.jpg", true, 0),
            Entrada(".tmp-$idB.jpg", false, 100),
            Entrada("../$idB.jpg", false, 100),
        ))

        assertEquals(listOf("$idA.jpg" to "$idA.txt"), imagens.map { it.foto.nome to it.ocr?.nome })
    }
}
