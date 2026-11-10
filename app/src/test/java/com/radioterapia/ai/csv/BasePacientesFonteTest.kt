package com.radioterapia.ai.csv

import com.radioterapia.ai.sync.PerfilSync
import org.junit.Assert.assertEquals
import org.junit.Test

class BasePacientesFonteTest {
    private val raiz = PerfilSync(
        id = "a",
        nome = "Instituição exemplo",
        host = "smb.exemplo.invalid",
        share = "RT",
        caminhoRemoto = "Acervo/PhotoID",
        protocolo = "SMB3",
        integracaoSpeech = true,
    )

    @Test
    fun `dois perfis da mesma raiz contam como uma fonte`() {
        val mesmaRaiz = raiz.copy(id = "b", host = "SMB.EXEMPLO.INVALID", porta = 445,
            caminhoRemoto = "\\Acervo\\PhotoID\\")
        assertEquals(1, BasePacientesInstitucional.fontes(listOf(raiz, mesmaRaiz)).size)
    }

    @Test
    fun `pasta ou porta diferentes contam como outra fonte`() {
        val outraPasta = raiz.copy(id = "b", caminhoRemoto = "Acervo/Outro")
        val outraPorta = raiz.copy(id = "c", porta = 1445)
        assertEquals(3, BasePacientesInstitucional.fontes(listOf(raiz, outraPasta, outraPorta)).size)
    }

    @Test
    fun `somente destinos ativos SMB3 integrados e utilizaveis sao fonte`() {
        val incompativeis = listOf(
            raiz.copy(ativo = false),
            raiz.copy(integracaoSpeech = false),
            raiz.copy(protocolo = "SMB2"),
            raiz.copy(tipo = PerfilSync.Tipo.FTP),
            raiz.copy(host = ""),
        )
        assertEquals(0, BasePacientesInstitucional.fontes(incompativeis).size)
    }
}
