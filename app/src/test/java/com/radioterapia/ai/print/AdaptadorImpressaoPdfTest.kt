package com.radioterapia.ai.print

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** As partes do envio ao serviço de impressão do Android que rodam sem aparelho. */
class AdaptadorImpressaoPdfTest {

    @Test fun `trabalho leva o nome de entrega sem a extensao`() {
        assertEquals("MARIA_DA_SILVA_SINTETICA_FSIM_04_OUT_2026_14_10_00_1",
            AdaptadorImpressaoPdf.nomeDoTrabalho("MARIA_DA_SILVA_SINTETICA_FSIM_04_OUT_2026_14_10_00_1.pdf",
                File("M_S_S_FSIM_04_OUT_2026_14_10_00_1.pdf")))
    }

    @Test fun `sem nome de entrega usa o nome do arquivo`() {
        val arquivo = File("LOTE_20261201_1930.pdf")
        assertEquals("LOTE_20261201_1930", AdaptadorImpressaoPdf.nomeDoTrabalho(null, arquivo))
        assertEquals("LOTE_20261201_1930", AdaptadorImpressaoPdf.nomeDoTrabalho("  ", arquivo))
    }

    @Test fun `nome vazio nunca chega ao servico de impressao`() {
        assertEquals("PhotoID_RT", AdaptadorImpressaoPdf.nomeDoTrabalho(".pdf", File(".pdf")))
    }

    @Test fun `copia o pdf inteiro byte a byte`() {
        val pdf = ByteArray(200_003) { (it * 7 + 3).toByte() }
        val saida = ByteArrayOutputStream()
        assertTrue(AdaptadorImpressaoPdf.copiarComCancelamento(ByteArrayInputStream(pdf), saida) { false })
        assertArrayEquals(pdf, saida.toByteArray())
    }

    @Test fun `cancelamento para no bloco seguinte e avisa`() {
        val pdf = ByteArray(300_000)
        val saida = ByteArrayOutputStream()
        var consultas = 0
        val completo = AdaptadorImpressaoPdf.copiarComCancelamento(ByteArrayInputStream(pdf), saida) {
            consultas++ > 0
        }
        assertFalse(completo)
        assertEquals(64 * 1024, saida.size())
    }
}
