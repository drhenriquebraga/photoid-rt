package com.radioterapia.ai.protocolo

import com.radioterapia.ai.protocolo.ProtocoloStore.Pagina
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class OrdemPreviaTest {
    private fun face(nome: String, indice: Int = 0) = FacePrevia(File(nome), indice, null, nome)
    private fun ordem(abertura: Int, vararg grupos: GrupoPrevia) =
        OrdemPrevia(List(abertura) { face("ficha", it) }, grupos.toList(), "manual", "auto")

    @Test fun recalculaPrimeiroAnexoConformeTamanhoDaFicha() {
        val anexo = GrupoPrevia(listOf(face("termo")), Pagina("termo"))
        for (paginas in 0..8) {
            val previa = ordem(paginas, anexo)
            assertEquals(paginas + 1, previa.faces().size)
            previa.iniciarNaFrente(0, true)
            val faces = previa.faces()
            assertEquals(paginas + 1 + paginas % 2, faces.size)
            assertEquals(1, faces.size % 2)
            assertEquals("termo", faces.last().nome)
            if (paginas % 2 == 1) assertEquals("auto", faces[paginas].nome)
            previa.iniciarNaFrente(0, false)
            assertEquals(paginas + 1, previa.faces().size)
        }
        assertFalse(anexo.anexo!!.iniciarNaFrente)
    }

    @Test fun moverPreservaPdfInteiroEVersoERecalculaPosicao() {
        val a = GrupoPrevia(listOf(face("a1"), face("a2"), face("a3")), Pagina("a"))
        val b = GrupoPrevia(listOf(face("b"), face("c")), Pagina("b", verso = "c"))
        val previa = ordem(0, a, b)
        assertEquals(listOf("a1", "a2", "a3", "auto", "b", "c"), previa.faces().map { it.nome })
        previa.mover(1, -1)
        assertEquals(listOf("b", "c", "a1", "a2", "a3"), previa.faces().map { it.nome })
        assertEquals(listOf(0, 0, 1, 1, 1), previa.faces().map { it.alvo })
        previa.alternarBranco(0)
        assertEquals("manual", previa.faces().first().nome)
        previa.mover(0, 1)
        assertEquals(listOf("a1", "a2", "a3", "manual", "b", "c"), previa.faces().map { it.nome })
        previa.iniciarNaFrente(1, true)
        assertEquals("auto", previa.faces()[3].nome)
        assertFalse(previa.itens[1].anexo!!.brancoAntes)
    }

    @Test fun contagemDoProtocoloIncluiApenasBrancoFixoDeArquivoLegivel() {
        val paginas = listOf(Pagina("a", brancoAntes = true), Pagina("b", iniciarNaFrente = true),
            Pagina("ausente", brancoAntes = true))
        assertEquals(3, ProtocoloStore.totalPaginas(paginas) { if (it == "ausente") 0 else 1 })
    }

    @Test fun variosBrancosAvulsosMantemReferenciaAosNumerosDoOriginal() {
        val previa = ordem(0, *Array(5) { GrupoPrevia(listOf(face("p$it", it))) })
        previa.alternarBranco(3)
        previa.alternarBranco(0)
        assertEquals(setOf(1, 4), previa.brancosParaImpressao())
        assertEquals(listOf("manual", "p0", "p1", "p2", "manual", "p3", "p4"),
            previa.faces().map { it.nome })
        previa.alternarBranco(0)
        assertEquals(setOf(4), previa.brancosParaImpressao())
        assertEquals(listOf(0, 1, 2, 3, 3, 4), previa.faces().map { it.alvo })
    }
}
