package com.radioterapia.ai.util

import com.radioterapia.ai.treatment.TreatmentPhotoFetcher.FotoInfo
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher.Origem
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher.Simulacao
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher.TipoFoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

class EdicaoFotosLocaisTest {
    private val pasta = "PESSOA EXEMPLO - DEMO-1"
    private fun simulacao(pasta: String = this.pasta, numero: Int = 1,
                         local: Boolean = false, fotos: Int = 1): Simulacao =
        Simulacao("Pessoa Exemplo", pasta, numero, if (local) 200L else 100L,
            (1..fotos).map { FotoInfo(File("sintetica-$it.jpg"), "sintetica-$it.jpg", TipoFoto.POSICIONAMENTO, it.toLong()) },
            if (local) Origem.LOCAL_TABLET else Origem.SERVIDOR, File("sintetica.pdf"))

    @Test fun semMarcaMantemConsultaInclusiveOrdemEAlternativaRemota() {
        val consulta = listOf(simulacao(numero = 2), simulacao())
        val local = listOf(simulacao(local = true))
        assertSame(consulta, EdicaoFotosLocais.conciliar(consulta, local, emptySet()))
    }

    @Test fun edicaoExataSubstituiBackupAntigoSemDuplicar() {
        val remoto = simulacao(fotos = 3)
        val local = simulacao(local = true, fotos = 2)
        assertEquals(listOf(local), EdicaoFotosLocais.conciliar(listOf(remoto), listOf(local), setOf(pasta to 1)))
    }

    @Test fun mesmoNumeroEmOutraPastaNaoSubstituiPaciente() {
        val outro = simulacao(pasta = "PESSOA EXEMPLO - DEMO-2")
        val remoto = simulacao()
        val local = simulacao(local = true)
        assertEquals(listOf(outro, local), EdicaoFotosLocais.conciliar(listOf(outro, remoto), listOf(local), setOf(pasta to 1)))
    }

    @Test fun outraSimulacaoDaMesmaPastaNaoMuda() {
        val outra = simulacao(numero = 2)
        val local = simulacao(local = true)
        assertEquals(listOf(outra, local), EdicaoFotosLocais.conciliar(listOf(outra), listOf(local), setOf(pasta to 1)))
    }

    @Test fun ultimaFotoExcluidaPreservaSimulacaoVaziaComPdf() {
        val vazio = simulacao(local = true, fotos = 0)
        val marcadas = setOf(pasta to 1)
        assertEquals(listOf(vazio), EdicaoFotosLocais.conciliar(listOf(simulacao()), listOf(vazio), marcadas))
        assertEquals(listOf(vazio), EdicaoFotosLocais.conciliar(emptyList(), listOf(vazio), marcadas))
    }

    @Test fun semLocalExataNaoEscondeBackupNemConfundePastas() {
        val remoto = simulacao()
        val localOutraPasta = simulacao(pasta = "PESSOA EXEMPLO - DEMO-2", local = true)
        assertEquals(listOf(remoto), EdicaoFotosLocais.conciliar(listOf(remoto), listOf(localOutraPasta), setOf(pasta to 1)))
    }

    @Test fun origemMaterializadaEmPastaDiferenteNaoDuplicaSimulacao() {
        val remoto = simulacao(pasta = "PESSOA EXEMPLO POSICIONAMENTO", fotos = 3)
        val local = simulacao(local = true, fotos = 2)
        val origens = mapOf((remoto.nomePastaCompleto to 1) to pasta)
        assertEquals(listOf(local), EdicaoFotosLocais.conciliar(
            listOf(remoto, local), listOf(local), setOf(pasta to 1), origens))
    }

    @Test fun vinculoDeOrigemSemEdicaoNaoAlteraConsultaNemOutraSimulacao() {
        val remoto = simulacao(pasta = "PESSOA EXEMPLO POSICIONAMENTO")
        val outra = remoto.copy(numeroSimulacao = 2)
        val local = simulacao(local = true)
        val origens = mapOf((remoto.nomePastaCompleto to 1) to pasta)
        assertEquals(listOf(remoto), EdicaoFotosLocais.conciliar(
            listOf(remoto), listOf(local), emptySet(), origens))
        assertEquals(listOf(outra, local), EdicaoFotosLocais.conciliar(
            listOf(outra), listOf(local), setOf(pasta to 1), origens))
    }
}
