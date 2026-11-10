package com.radioterapia.ai.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConsultaVozRemotaTest {
    @Test fun `ping exige resposta positiva do modelo exato`() {
        val modelo = JSONObject().put("id", "whisper-large-v3")
        assertTrue(ConsultaVozRemota.modeloDisponivel(200, modelo))
        for (status in listOf(301, 401, 403, 429, 503)) {
            assertFalse(ConsultaVozRemota.modeloDisponivel(status, modelo))
        }
        assertFalse(ConsultaVozRemota.modeloDisponivel(200, JSONObject().put("ok", true)))
        assertFalse(ConsultaVozRemota.modeloDisponivel(200, JSONObject().put("id", "whisper-large-v3-turbo")))
    }

    @Test fun `trechos com silencio nao entram no rascunho`() {
        val resposta = JSONObject("""{
            "text":"Fala de teste. Ruído.",
            "segments":[
                {"text":" Fala de teste.","no_speech_prob":0.1,"avg_logprob":-0.2},
                {"text":" Ruído.","no_speech_prob":0.9},
                {"text":" Outro ruído.","no_speech_prob":0.65,"avg_logprob":-1.4}
            ]
        }""")
        assertEquals("Fala de teste.", ConsultaVozRemota.extrairTranscricao(resposta))
    }

    @Test(expected = IOException::class)
    fun `resposta incompleta nao vira transcricao vazia`() {
        ConsultaVozRemota.extrairTranscricao(JSONObject().put("ok", true))
    }
}
