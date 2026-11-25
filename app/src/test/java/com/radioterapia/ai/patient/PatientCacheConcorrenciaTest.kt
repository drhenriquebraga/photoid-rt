package com.radioterapia.ai.patient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Duas telas podem manter snapshots anteriores enquanto o histórico varre PHOTOS. */
class PatientCacheConcorrenciaTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun arquivo() = File(tmp.root, "pacientes_cache.json")
    private fun cache() = PatientCache(arquivo())
    private fun cadastrar() {
        cache().registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
    }
    private fun photos() = File(tmp.root, "PHOTOS").apply { mkdirs() }
    private fun pasta(nome: String, foto: String) {
        File(photos(), nome).apply {
            mkdirs()
            File(this, foto).writeText("foto sintetica")
        }
    }

    @Test fun `salvar tela antiga preserva paciente descoberto pelo scan`() {
        cadastrar()
        val tela = cache()
        val scanner = cache()
        pasta("OUTRA PESSOA - DEMO-200", "O_P_POS_12_NOV_2026_10_00_00_1.jpg")
        assertEquals(1, scanner.sincronizarComPastas(photos()))

        tela.atualizarEquipamento("Pessoa Exemplo", "Equipamento B", "DEMO-100")

        val pacientes = cache().dadosCadastrados()
        assertEquals(setOf("DEMO-100", "DEMO-200"), pacientes.map { it.prontuario }.toSet())
        assertEquals("Equipamento B", pacientes.single { it.prontuario == "DEMO-100" }.equipamento)
        assertEquals(2, tela.totalPacientes())
    }

    @Test fun `scan iniciado antes da edicao preserva nascimento e equipamento novos`() {
        cadastrar()
        val scanner = cache()
        val tela = cache()
        tela.editarPaciente("Pessoa Exemplo", "Pessoa Exemplo", "03/04/1981", "DEMO-100")
        tela.atualizarEquipamento("Pessoa Exemplo", "Equipamento B", "DEMO-100")
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_10_00_00_1.jpg")

        scanner.sincronizarComPastas(photos())

        val paciente = cache().dadosCadastrados().single()
        assertEquals("03/04/1981", paciente.nascimento)
        assertEquals("Equipamento B", paciente.equipamento)
        assertEquals(2, paciente.simulacoes)
        assertEquals("03/04/1981", scanner.dadosCadastrados().single().nascimento)
    }

    @Test fun `edicao iniciada antes do scan preserva contagem descoberta`() {
        cadastrar()
        val tela = cache()
        val scanner = cache()
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_10_00_00_1.jpg")
        scanner.sincronizarComPastas(photos())

        tela.editarPaciente("Pessoa Exemplo", "Pessoa Exemplo", "03/04/1981", "DEMO-100")

        val paciente = cache().dadosCadastrados().single()
        assertEquals("03/04/1981", paciente.nascimento)
        assertEquals(2, paciente.simulacoes)
    }

    @Test fun `edicao parcial antiga nao ressuscita paciente excluido`() {
        cadastrar()
        val tela = cache()
        cache().remover("Pessoa Exemplo", "DEMO-100")

        tela.atualizarEquipamento("Pessoa Exemplo", "Equipamento B", "DEMO-100")

        assertEquals(0, cache().totalPacientes())
        assertEquals(0, tela.totalPacientes())
    }

    @Test fun `exclusao explicita antiga preserva novo paciente criado em outra tela`() {
        cadastrar()
        val tela = cache()
        cache().registrarSimulacao("Outra Pessoa", "DEMO-200", "05/06/1990")

        tela.remover("Pessoa Exemplo", "DEMO-100")

        val pacientes = cache().dadosCadastrados()
        assertEquals(1, pacientes.size)
        assertEquals("DEMO-200", pacientes.single().prontuario)
    }

    @Test fun `segunda gravacao da mesma instancia parte da base mesclada`() {
        cadastrar()
        val tela = cache()
        val outra = cache()
        outra.atualizarEquipamento("Pessoa Exemplo", "Equipamento B", "DEMO-100")
        tela.atualizarSexoMedico("Pessoa Exemplo", "F", "Medico Exemplo", "DEMO-100")
        outra.editarPaciente("Pessoa Exemplo", "Pessoa Exemplo", "03/04/1981", "DEMO-100")

        tela.salvarCaminhoFotoRosto("Pessoa Exemplo", "/sintetico/rosto.jpg", "DEMO-100")

        val salvo = cache()
        val paciente = salvo.dadosCadastrados().single()
        assertEquals("03/04/1981", paciente.nascimento)
        assertEquals("Equipamento B", paciente.equipamento)
        assertEquals("F", paciente.sexo)
        assertEquals("Medico Exemplo", paciente.medicoAssistente)
        assertEquals("/sintetico/rosto.jpg", salvo.obterCaminhoFotoRosto("Pessoa Exemplo", "DEMO-100"))
        assertTrue(arquivo().isFile)
        assertFalse(File(tmp.root, "pacientes_cache.json.tmp").exists())
    }

    @Test fun `renomear em tela antiga transporta contagem descoberta pelo scan`() {
        cadastrar()
        val tela = cache()
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_10_00_00_1.jpg")
        cache().sincronizarComPastas(photos())

        tela.editarPaciente("Pessoa Exemplo", "Pessoa Corrigida", "03/04/1981", "DEMO-100")

        val paciente = cache().dadosCadastrados().single()
        assertEquals("PESSOA CORRIGIDA", paciente.nome)
        assertEquals("03/04/1981", paciente.nascimento)
        assertEquals(2, paciente.simulacoes)
    }

    @Test fun `scan antigo nao reduz numero de simulacoes ja atualizado`() {
        cadastrar()
        val scanner = cache()
        val tela = cache()
        tela.registrarSimulacao("Pessoa Exemplo", "DEMO-100")
        tela.registrarSimulacao("Pessoa Exemplo", "DEMO-100")
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_10_00_00_1.jpg")

        scanner.sincronizarComPastas(photos())

        assertEquals(3, cache().dadosCadastrados().single().simulacoes)
    }

    @Test fun `scan iniciado vazio preserva identificacao cadastrada durante leitura das pastas`() {
        val scanner = cache()
        cadastrar()
        cache().atualizarEquipamento("Pessoa Exemplo", "Equipamento B", "DEMO-100")
        pasta("PESSOA EXEMPLO - DEMO-100", "P_E_POS_12_NOV_2026_10_00_00_1.jpg")

        scanner.sincronizarComPastas(photos())

        val paciente = cache().dadosCadastrados().single()
        assertEquals("01/02/1980", paciente.nascimento)
        assertEquals("Equipamento B", paciente.equipamento)
        assertEquals(1, paciente.simulacoes)
    }

    @Test fun `scan revalida alias antes de fundir nascimento editado em outra tela`() {
        arquivo().writeText("""{
          "__schema__":{"versao":3},
          "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":2},
          "PESSOA EXEMPLO | DEMO100NOVASIMULACAO1":{"prontuario":"DEMO-100 NOVA SIMULACAO 1","nascimento":"","simulacoes":2}
        }""")
        val scanner = cache()
        cache().tocarUltimaSimulacao("Pessoa Exemplo", "DEMO-100 NOVA SIMULACAO 1", "03/04/1990")
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_10_00_00_1.jpg")

        scanner.sincronizarComPastas(photos())

        val pacientes = cache().dadosCadastrados()
        assertEquals(2, pacientes.size)
        assertEquals("01/02/1980", pacientes.single { it.prontuario == "DEMO-100" }.nascimento)
        assertEquals("03/04/1990", pacientes.single { it.prontuario == "DEMO-100 NOVA SIMULACAO 1" }.nascimento)
    }

    @Test fun `scan iniciado vazio nao mistura prontuarios distintos que geram a mesma chave`() {
        val scanner = cache()
        cache().registrarSimulacao("Pessoa Exemplo", "AB1", "01/02/1980")
        pasta("PESSOA EXEMPLO - AB-1", "P_E_POS_12_NOV_2026_10_00_00_1.jpg")

        scanner.sincronizarComPastas(photos())

        val paciente = cache().dadosCadastrados().single()
        assertEquals("AB1", paciente.prontuario)
        assertEquals("01/02/1980", paciente.nascimento)
        assertEquals(1, paciente.simulacoes)
        assertEquals("AB1", scanner.dadosCadastrados().single().prontuario)
    }
}
