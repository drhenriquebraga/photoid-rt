package com.radioterapia.ai.sync

import com.radioterapia.ai.sync.PublicarConsultaVoz.Decisao
import com.radioterapia.ai.sync.PublicarConsultaVoz.Sessao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicarConsultaVozTest {
    @Test fun `sessao exige UUID canonico data fixa e prontuario sem ambiguidade`() {
        val valida = Sessao("Ana Exemplo", "RT-001", "2026-11-07", "9d42b152-6b5f-4262-8a0a-069428a1a36a")
        assertTrue(PublicarConsultaVoz.sessaoValida(valida))
        assertFalse(PublicarConsultaVoz.sessaoValida(valida.copy(dia = "2026-02-30")))
        assertFalse(PublicarConsultaVoz.sessaoValida(valida.copy(id = "../" + valida.id)))
        assertFalse(PublicarConsultaVoz.sessaoValida(valida.copy(prontuario = "")))
        assertFalse(PublicarConsultaVoz.sessaoValida(valida.copy(prontuario = "RT - 001")))
    }

    @Test fun `reenvio idempotente e nova revisao nao sobrescrevem versao alheia`() {
        val anterior = PublicarConsultaVoz.hash("versão anterior".toByteArray())
        val revisada = PublicarConsultaVoz.hash("versão revisada".toByteArray())
        val externa = PublicarConsultaVoz.hash("versão de outra origem".toByteArray())

        assertEquals(Decisao.ESCREVER, PublicarConsultaVoz.decidirEnvio(null, null, revisada))
        assertEquals(Decisao.JA_PUBLICADA, PublicarConsultaVoz.decidirEnvio(revisada, null, revisada))
        assertEquals(Decisao.ESCREVER, PublicarConsultaVoz.decidirEnvio(anterior, anterior, revisada))
        assertEquals(Decisao.CONFLITO, PublicarConsultaVoz.decidirEnvio(anterior, null, revisada))
        assertEquals(Decisao.CONFLITO, PublicarConsultaVoz.decidirEnvio(externa, anterior, revisada))
    }
}
