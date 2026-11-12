package com.radioterapia.ai.ui

import com.radioterapia.ai.util.NomeArquivo
import org.junit.Assert.assertEquals
import org.junit.Test

class NomesRegravacaoTest {
    private val novo = "P_E_POS_12_NOV_2026_13_00_00_1.jpg"
    private val antigo = "P_E_POS_12_NOV_2026_12_00_00_1.jpg"

    @Test fun reabrirERecortarMantemIdentidadeDaMesmaFoto() {
        repeat(3) {
            assertEquals(antigo, RegrasFinalizacao.nomeAoRegravar(novo, antigo,
                NomeArquivo.Tipo.POSICIONAMENTO, 1, true))
        }
    }

    @Test fun fotoNovaOuOrigemDeOutraCategoriaNaoReutilizaNome() {
        assertEquals(novo, RegrasFinalizacao.nomeAoRegravar(novo, antigo, NomeArquivo.Tipo.POSICIONAMENTO, 1, false))
        assertEquals(novo, RegrasFinalizacao.nomeAoRegravar(novo, antigo, NomeArquivo.Tipo.ROSTO, 1, true))
        assertEquals(novo, RegrasFinalizacao.nomeAoRegravar(novo, null, NomeArquivo.Tipo.POSICIONAMENTO, 1, true))
    }

    @Test fun outraSimulacaoOriginalArquivadaECaminhosNaoSaoReutilizados() {
        for (origem in listOf("P_E_POS_NS1_12_NOV_2026_12_00_00_1.jpg",
            "P_E_POS_12_NOV_2026_12_00_00_1_ORIGINAL.jpg", ".oculta.jpg",
            "P_E_POS_12_NOV_2026_12_00_00_1_ARQ123.jpg", "../$antigo", "..\\$antigo")) {
            assertEquals(origem, novo, RegrasFinalizacao.nomeAoRegravar(novo, origem, NomeArquivo.Tipo.POSICIONAMENTO, 1, true))
        }
    }
}
