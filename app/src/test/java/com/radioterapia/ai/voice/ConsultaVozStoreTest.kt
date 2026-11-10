package com.radioterapia.ai.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConsultaVozStoreTest {
    @get:Rule val pasta = TemporaryFolder()
    private val paciente = IdentidadeConsultaVoz("Ágata Exemplo", "001-A", "01/01/2000")

    @Test
    fun `recupera rascunho em ordem apos reabrir e ignora temporario`() {
        val store = ConsultaVozStore(pasta.root)
        val sessao = store.criar(paciente)
        store.salvarBloco(sessao, "Primeiro trecho")
        store.salvarBloco(sessao, "Segundo trecho")
        pasta.root.walkTopDown().first { it.isDirectory && it.name == "blocos" }
            .resolve(".texto-incompleto.tmp").writeText("Ignorar")

        val aberto = ConsultaVozStore(pasta.root)
        val recuperada = aberto.listar(paciente).single()
        assertEquals(sessao, recuperada)
        assertEquals("Primeiro trecho\n\nSegundo trecho", aberto.lerTexto(recuperada))
        assertFalse(aberto.estaConfirmada(recuperada))
    }

    @Test
    fun `homonimos e prontuarios com zeros ou caixa diferente nao se misturam`() {
        val store = ConsultaVozStore(pasta.root)
        val sessao = store.criar(paciente)
        assertEquals(listOf(sessao), store.listar(paciente.copy(nome = "AGATA EXEMPLO")))
        assertTrue(store.listar(paciente.copy(prontuario = "01-A")).isEmpty())
        assertTrue(store.listar(paciente.copy(prontuario = "001-a")).isEmpty())
        assertTrue(store.listar(paciente.copy(nome = "Outro Nome")).isEmpty())
        assertTrue(store.listar(paciente.copy(nascimento = "02/01/2000")).isEmpty())
    }

    @Test
    fun `confirmacao atomica congela texto e nao cria arquivos de audio`() {
        val store = ConsultaVozStore(pasta.root)
        val sessao = store.criar(paciente)
        assertNull(store.confirmar(sessao))
        store.salvarBloco(sessao, "Texto confirmado")
        assertEquals("Texto confirmado", store.confirmar(sessao))
        assertTrue(store.estaConfirmada(sessao))
        assertEquals("Texto confirmado", ConsultaVozStore(pasta.root).lerTexto(sessao))
        assertTrue(runCatching { store.salvarBloco(sessao, "Não deve entrar") }.isFailure)
        assertEquals("Texto confirmado", store.confirmar(sessao))
        val arquivos = pasta.root.walkTopDown().filter { it.isFile }.toList()
        assertTrue(arquivos.any { it.name == "transcricao.txt" })
        assertTrue(arquivos.all { it.extension in setOf("txt", "json") })
    }
}
