package com.radioterapia.ai.csv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BasePacientesCsvTest {
    private val cabecalho = "NOME;PRONTUARIO;NASCIMENTO;PASTA_PACIENTE"

    private fun ler(vararg linhas: String): BasePacientesCsv.Geracao? =
        BasePacientesCsv.ler((listOf(cabecalho) + linhas).joinToString("\r\n").toByteArray())

    @Test
    fun `le utf8 com bom e aspas preservando acentos e prontuario textual`() {
        val csv = "\uFEFF$cabecalho\r\n\"Ágata; Exemplo\";00-A/1;;\"AGATA; EXEMPLO - 00-A/1\"\r\n"
        assertNull(BasePacientesCsv.ler(csv.toByteArray()))

        val seguro = csv.replace("00-A/1", "00-A.1").replace(";;", ";2000-02-29;")
        val geracao = BasePacientesCsv.ler(seguro.toByteArray())!!
        assertNull(geracao.buscar("00-a.1"))
        val paciente = geracao.buscarParaRoteamento("00-a.1")!!
        assertEquals("Ágata; Exemplo", paciente.nome)
        assertEquals("00-A.1", paciente.prontuario)
        assertEquals("29/02/2000", paciente.nascimento)
        assertEquals("AGATA; EXEMPLO - 00-A.1", paciente.pasta)
    }

    @Test
    fun `vinculo de pasta pode ficar em branco`() {
        val geracao = ler("Nome Exemplo;001;;", "Outro Nome;02;2000-12-31;")!!
        assertEquals("", geracao.buscar("001")!!.pasta)
        assertEquals("31/12/2000", geracao.buscar("02")!!.nascimento)
    }

    @Test
    fun `homonimos com prontuarios diferentes continuam separados`() {
        val geracao = ler("Nome Exemplo;001;;NOME EXEMPLO - 001", "Nome Exemplo;01;;NOME EXEMPLO - 01")!!
        assertEquals("001", geracao.buscar("001")!!.prontuario)
        assertEquals("01", geracao.buscar("01")!!.prontuario)
        assertNull(geracao.buscar("1"))
    }

    @Test
    fun `rejeita a geracao inteira quando um prontuario aparece duas vezes`() {
        assertNull(ler("Nome Exemplo;00a;;NOME EXEMPLO - 00a", "Outro Nome;00A;;OUTRO NOME - 00A"))
        assertNull(ler("Nome Exemplo;001;;NOME EXEMPLO - 001", "Nome Exemplo;001;;NOME EXEMPLO - 001"))
    }

    @Test
    fun `rejeita pasta divergente reirradiacao e data impossivel`() {
        assertNull(ler("Nome Exemplo;001;;OUTRO NOME - 001"))
        assertNull(ler("Nome Exemplo;001;;NOME EXEMPLO - 01"))
        assertNull(ler("Nome Exemplo;001;;NOME EXEMPLO - 001 NOVA SIMULACAO 1"))
        assertNull(ler("Nome Exemplo;001;1900-02-29;NOME EXEMPLO - 001"))
    }

    @Test
    fun `rejeita utf8 malformado csv incompleto e cabecalho diferente`() {
        assertNull(BasePacientesCsv.ler(("$cabecalho\nNome").toByteArray() + byteArrayOf(0xc3.toByte())))
        assertNull(ler("Nome Exemplo;001;2000-02-29"))
        assertNull(ler("Nome Exemplo;001;;\"NOME EXEMPLO - 001\"x"))
        assertNull(BasePacientesCsv.ler("PRONTUARIO;NOME;NASCIMENTO;PASTA_PACIENTE\n001;Nome;;NOME - 001".toByteArray()))
    }
}
