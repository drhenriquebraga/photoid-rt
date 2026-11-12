package com.radioterapia.ai.treatment

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegrasMaterializacaoEdicaoTest {
    private fun foto(nome: String, tipo: TreatmentPhotoFetcher.TipoFoto = TreatmentPhotoFetcher.TipoFoto.POSICIONAMENTO,
                     cacheNome: String = nome) = TreatmentPhotoFetcher.FotoInfo(File(cacheNome), nome, tipo, 0)

    @Test fun copiaMantemNomeTipoESimulacaoExatosDoSnapshot() {
        assertTrue(RegrasMaterializacaoEdicao.nomeFotoValido(foto("P_T_POS_12_NOV_2026_13_00_00_1.jpg"), 1))
        assertTrue(RegrasMaterializacaoEdicao.nomeFotoValido(foto("P_T_POS_NS1_12_NOV_2026_13_00_00_1.jpg"), 2))
        assertTrue(RegrasMaterializacaoEdicao.nomeFotoValido(foto("PACIENTE_TESTE_POSICIONAMENTO_123.jpg"), 1))
    }

    @Test fun numeroSomenteNaPastaLegadaNaoTransformaArquivoDaSimulacaoUmEmDois() {
        assertFalse(RegrasMaterializacaoEdicao.nomeFotoValido(foto("PACIENTE_TESTE_POSICIONAMENTO_123.jpg"), 2))
        assertFalse(RegrasMaterializacaoEdicao.nomeFotoValido(foto("P_T_POS_NS1_12_NOV_2026_13_00_00_1.jpg"), 1))
    }

    @Test fun arquivoDeCacheDivergenteOuCategoriaDesconhecidaNaoPodeVirarBaseLocal() {
        val nome = "P_T_POS_12_NOV_2026_13_00_00_1.jpg"
        assertFalse(RegrasMaterializacaoEdicao.nomeFotoValido(foto(nome, cacheNome = "OUTRO_POS_123.jpg"), 1))
        assertFalse(RegrasMaterializacaoEdicao.nomeFotoValido(foto(nome, TreatmentPhotoFetcher.TipoFoto.ROSTO), 1))
        assertFalse(RegrasMaterializacaoEdicao.nomeFotoValido(foto("foto.jpg", TreatmentPhotoFetcher.TipoFoto.DESCONHECIDO), 1))
    }

    @Test fun originaisArquivadasECaminhosNaoSaoFotosAtivasDoSnapshot() {
        listOf("P_T_POS_12_NOV_2026_13_00_00_1_ORIGINAL.jpg", "P_T_POS_12_NOV_2026_13_00_00_1_ARQ123.jpg",
            "../P_T_POS_12_NOV_2026_13_00_00_1.jpg", "..\\P_T_POS_12_NOV_2026_13_00_00_1.jpg",
            ".oculta.jpg").forEach { assertFalse(it, RegrasMaterializacaoEdicao.nomeFotoValido(foto(it), 1)) }
    }
}
