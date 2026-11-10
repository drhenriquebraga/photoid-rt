package com.radioterapia.ai.sync

import com.radioterapia.ai.sync.PastaPacienteSmb.Candidata
import com.radioterapia.ai.sync.PastaPacienteSmb.Resultado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PastaPacienteSmbTest {

    @Test fun `reusa grafia do servidor quando nome e prontuario batem`() {
        val pasta = "José Exemplo - RT-001"
        assertEquals(Resultado.Encontrada(pasta), resolver("José Exemplo", "RT-001", pasta))
    }

    @Test fun `diferenca apenas de caixa e colisao e nao confirma identidade`() {
        assertEquals(Resultado.Conflito, resolver("Ana Exemplo", "RT-001", "ANA EXEMPLO - rt-001"))
    }

    @Test fun `homonimo de outro prontuario nunca e reutilizado`() {
        assertEquals(Resultado.Ausente, resolver("Ana Exemplo", "001", "ANA EXEMPLO - 002"))
        assertEquals(Resultado.Encontrada("ANA EXEMPLO - 001"),
            resolver("Ana Exemplo", "001", "ANA EXEMPLO - 002", "ANA EXEMPLO - 001"))
    }

    @Test fun `prontuario preserva pontuacao e zeros a esquerda`() {
        assertEquals(Resultado.Ausente, resolver("Ana Exemplo", "RT-001", "ANA EXEMPLO - RT001"))
        assertEquals(Resultado.Ausente, resolver("Ana Exemplo", "001", "ANA EXEMPLO - 1"))
    }

    @Test fun `outro nome ou mais de uma pasta para o mesmo prontuario bloqueia`() {
        assertEquals(Resultado.Conflito, resolver("Ana Exemplo", "001", "ALICE EXEMPLO - 001"))
        assertEquals(Resultado.Conflito,
            resolver("Ana Exemplo", "001", "ANA EXEMPLO - 001", "Ana Exemplo - 001"))
        assertEquals(Resultado.Conflito,
            resolver("Ana Exemplo", "001", "ANA EXEMPLO - 001", "ALICE EXEMPLO - 001"))
    }

    @Test fun `pasta sem prontuario e sem prova de identidade nao e adotada`() {
        assertEquals(Resultado.Conflito, resolver("Ana Exemplo", "", "ANA EXEMPLO"))
        assertEquals(Resultado.Ausente, resolver("Ana Exemplo", "001", "ANA EXEMPLO"))
    }

    @Test fun `reirradiacao permanece uma pasta irma e nao vira a pasta SPEECH`() {
        val base = "ANA EXEMPLO - 001"
        val nova = "ANA EXEMPLO - 001 NOVA SIMULACAO 1"
        val candidatas = listOf(Candidata(base), Candidata(nova))
        assertEquals(Resultado.Encontrada(base), PastaPacienteSmb.resolver("Ana Exemplo", "001", candidatas))
        assertEquals(Resultado.Ausente, resolver("Ana Exemplo", "001", nova))
        assertEquals(Resultado.Encontrada(nova),
            PastaPacienteSmb.resolver("Ana Exemplo", "001", candidatas, novaSimulacao = 1))
    }

    @Test fun `nome de outra pessoa em uma reirradiacao evidencia conflito`() {
        assertEquals(Resultado.Conflito, resolver("Ana Exemplo", "001",
            "ANA EXEMPLO - 001", "ALICE EXEMPLO - 001 NOVA SIMULACAO 1"))
    }

    @Test fun `leitura pode reunir a base e suas variantes na ordem de simulacao`() {
        val base = "ANA EXEMPLO - 001"
        val nova1 = "ANA EXEMPLO - 001 NOVA SIMULACAO 1"
        val nova2 = "ANA EXEMPLO - 001 NOVA SIMULACAO 2"
        assertEquals(Resultado.Encontrada(base, listOf(nova1, nova2)),
            PastaPacienteSmb.resolver("Ana Exemplo", "001",
                listOf(Candidata(nova2), Candidata(base), Candidata(nova1)), incluirVariantes = true))
        assertEquals(Resultado.Encontrada(nova1, listOf(nova2)),
            PastaPacienteSmb.resolver("Ana Exemplo", "001",
                listOf(Candidata(nova2), Candidata(nova1)), incluirVariantes = true))
    }

    @Test fun `arquivo e reparse point com nome de paciente bloqueiam destino`() {
        assertEquals(Resultado.Conflito, PastaPacienteSmb.resolver("Ana Exemplo", "001",
            listOf(Candidata("ANA EXEMPLO - 001", pastaRegular = false))))
    }

    @Test fun `duplo separador nao permite adotar nem duplicar uma pasta ambigua`() {
        val ambigua = "ANA - EXEMPLO - 001"
        assertEquals(null, PastaPacienteSmb.identificar(ambigua))
        assertEquals(Resultado.Conflito, resolver("Ana - Exemplo", "001", ambigua))
        assertEquals(Resultado.Conflito, resolver("Ana", "EXEMPLO - 001", ambigua))
    }

    @Test fun `segmentos aceitam o contrato e recusam escapes de caminho`() {
        assertTrue(PastaPacienteSmb.segmentoSeguro("SPEECH [2026-11-07]"))
        assertTrue(PastaPacienteSmb.segmentoSeguro("ANA EXEMPLO - 001"))
        listOf("", ".", "..", "../OUTRO", "OUTRO\\PACIENTE", "C:ARQUIVO", "nome.", "nome ", "x\u0000")
            .forEach { assertFalse(it, PastaPacienteSmb.segmentoSeguro(it)) }
    }

    private fun resolver(nome: String, prontuario: String, vararg pastas: String): Resultado =
        PastaPacienteSmb.resolver(nome, prontuario, pastas.map { Candidata(it) })
}
