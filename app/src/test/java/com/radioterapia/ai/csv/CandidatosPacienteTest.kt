package com.radioterapia.ai.csv

import com.radioterapia.ai.csv.CandidatosPaciente.Campo
import com.radioterapia.ai.csv.CandidatosPaciente.Identidade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidatosPacienteTest {
    @Test fun `OCR encontra nome completo ou nascimento ou prontuario independentemente`() {
        val etiqueta = Identidade("Ana Érica de Teste", "02/07/1982", "0012")
        val nome = Identidade("ANA   ERICA DE TESTE", "03/07/1982", "834")
        val nascimento = Identidade("Beatriz Fictícia", "1982-07-02", "835")
        val prontuario = Identidade("Célia Fictícia", "10/02/1979", "0012")
        val excluidos = listOf(
            Identidade("Ana Érica", "02/07", "12"),
            Identidade("Outra pessoa", "02/07/1983", "00012"),
        )
        val candidatos = CandidatosPaciente.buscar(etiqueta, listOf(nome, nascimento, prontuario) + excluidos)

        assertEquals(mapOf("834" to setOf(Campo.NOME), "835" to setOf(Campo.NASCIMENTO),
            "0012" to setOf(Campo.PRONTUARIO)), candidatos.associate { it.identidade.prontuario to it.coincide })
    }

    @Test fun `datas invalidas e campos vazios nao confirmam identidade`() {
        val vazio = Identidade("", "31/02/1982", "")
        assertTrue(CandidatosPaciente.buscar(vazio, listOf(vazio)).isEmpty())
        assertTrue(CandidatosPaciente.buscar(Identidade("", "", "abc"),
            listOf(Identidade("Paciente fictício", "", "ABC"))).isEmpty())
    }

    @Test fun `une dados compativeis e preserva homonimos e datas conflitantes`() {
        val etiqueta = Identidade("Pessoa Exemplo", "", "")
        val pacientes = listOf(
            Identidade("Pessoa Exemplo", "", "10"),
            Identidade("Pessoa Exemplo", "01/02/1970", "10"),
            Identidade("Pessoa Exemplo", "01/02/1970", "11"),
            Identidade("Pessoa Exemplo", "01/02/1971", "11"),
        )
        val candidatos = CandidatosPaciente.buscar(etiqueta, pacientes)
        assertEquals(setOf("10" to "01/02/1970", "11" to "01/02/1970", "11" to "01/02/1971"),
            candidatos.map { it.identidade.prontuario to it.identidade.nascimento }.toSet())
    }

    @Test fun `campo nao lido nao gera divergencia mas identificadores diferentes pedem revisao`() {
        val cadastro = Identidade("Paciente Exemplo", "01/02/1970", "008")
        assertTrue(CandidatosPaciente.divergencias(Identidade("", "", "008"), cadastro).isEmpty())
        assertEquals(setOf(Campo.PRONTUARIO), CandidatosPaciente.divergencias(
            Identidade("Paciente Exemplo", "1970-02-01", "8"), cadastro))
    }
}
