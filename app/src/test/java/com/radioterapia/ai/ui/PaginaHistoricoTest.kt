package com.radioterapia.ai.ui

import org.junit.Assert.*
import org.junit.Test

class PaginaHistoricoTest {
    @Test fun `primeira pagina limita desenho mas preserva todos os resultados`() {
        val pagina = PaginaHistorico((1..605).toList())
        assertEquals(20, pagina.quantidadeVisivel)
        assertEquals(605, pagina.resultados.size)
        assertEquals((1..20).toList(), (0 until pagina.quantidadeVisivel).map(pagina::get))
        assertTrue(pagina.carregarMais())
        assertEquals(40, pagina.quantidadeVisivel)
    }

    @Test fun `busca encontra paciente alem da primeira pagina e limpar restaura ordem`() {
        val pagina = PaginaHistorico((1..605).toList())
        pagina.filtrar { it == 599 }
        assertEquals(listOf(599), pagina.resultados)
        assertEquals(1, pagina.quantidadeVisivel)
        assertFalse(pagina.carregarMais())
        pagina.filtrar { true }
        assertEquals(20, pagina.quantidadeVisivel)
        assertEquals((1..605).toList(), pagina.resultados)
    }

    @Test fun `selecao de todos usa resultado filtrado completo e nao apenas pagina`() {
        val pagina = PaginaHistorico((1..605).toList())
        pagina.filtrar { it % 2 == 0 }
        val selecionados = pagina.resultados.toSet()
        assertEquals(302, selecionados.size)
        assertTrue(604 in selecionados)
        assertEquals(20, pagina.quantidadeVisivel)
    }

    @Test fun `rolagem restaura quantidade em paginas e para exatamente no fim`() {
        val pagina = PaginaHistorico((1..65).toList())
        pagina.garantirQuantidadeVisivel(45)
        assertEquals(60, pagina.quantidadeVisivel)
        pagina.garantirQuantidadeVisivel(5)
        assertEquals(60, pagina.quantidadeVisivel)
        assertTrue(pagina.carregarMais())
        assertEquals(65, pagina.quantidadeVisivel)
        assertFalse(pagina.carregarMais())
        pagina.garantirQuantidadeVisivel(Int.MAX_VALUE)
        assertEquals(65, pagina.quantidadeVisivel)
    }

    @Test fun `busca vazia nao inventa pagina nem deixa resultado antigo`() {
        val pagina = PaginaHistorico((1..25).toList())
        pagina.carregarMais()
        pagina.filtrar { false }
        assertTrue(pagina.resultados.isEmpty())
        assertEquals(0, pagina.quantidadeVisivel)
        assertFalse(pagina.carregarMais())
        pagina.garantirQuantidadeVisivel(100)
        assertEquals(0, pagina.quantidadeVisivel)
    }
}
