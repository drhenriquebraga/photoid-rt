package com.radioterapia.ai.patient

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Exercita o cache de produção em disco com pacientes e pastas inteiramente fictícios. */
class PatientCacheHistoricoTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun arquivo() = File(tmp.root, "pacientes_cache.json")
    private fun cache() = PatientCache(arquivo())
    private fun photos() = File(tmp.root, "PHOTOS").apply { mkdirs() }
    private fun pasta(nome: String, foto: String = "P_E_POS_12_NOV_2026_10_00_00_1.jpg"): File =
        File(photos(), nome).apply {
            mkdirs()
            File(this, foto).writeText("foto sintetica")
        }

    @Test fun `abrir os dois historicos nao duplica cadastro nem perde nascimento`() {
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
        pasta("PESSOA EXEMPLO - DEMO-100")

        assertEquals(0, cache.sincronizarComPastas(photos()))
        assertEquals(0, cache.sincronizarComPastas(photos()))
        val pacientes = cache().dadosCadastrados()
        assertEquals(1, pacientes.size)
        assertEquals("01/02/1980", pacientes.single().nascimento)
        assertEquals(1, pacientes.single().simulacoes)
    }

    @Test fun `atualizacao concilia duplicata existente com backup e campos completos`() {
        val original = """{
          "__schema__":{"versao":2},
          "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":2,"ultima_simulacao":200,"sexo":"F","medico_assistente":"Medico Exemplo"},
          "PESSOA EXEMPLO":{"prontuario":"DEMO-100","nascimento":"","simulacoes":3,"ultima_simulacao":300,"equipamento":"Equipamento Exemplo"}
        }"""
        arquivo().writeText(original)
        val pacientes = cache().dadosCadastrados()
        assertEquals(1, pacientes.size)
        val paciente = pacientes.single()
        assertEquals("01/02/1980", paciente.nascimento)
        assertEquals("F", paciente.sexo)
        assertEquals("Medico Exemplo", paciente.medicoAssistente)
        assertEquals("Equipamento Exemplo", paciente.equipamento)
        assertEquals(3, paciente.simulacoes)
        assertEquals(300L, paciente.ultimaSimulacao)
        assertEquals(original, File(tmp.root, "pacientes_cache.v2.bak").readText())
        assertEquals(1, cache().totalPacientes())
    }

    @Test fun `reirradiacao importada pertence ao mesmo paciente e usa maior numero`() {
        pasta("PESSOA EXEMPLO - DEMO-100")
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_11_00_00_1.jpg")
        val cache = cache()
        assertEquals(1, cache.sincronizarComPastas(photos()))
        val paciente = cache.dadosCadastrados().single()
        assertEquals("DEMO-100", paciente.prontuario)
        assertEquals(2, paciente.simulacoes)
        assertEquals(0, cache.sincronizarComPastas(photos()))
        assertEquals(2, cache().dadosCadastrados().single().simulacoes)
    }

    @Test fun `homonimos continuam separados ao importar pastas`() {
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-200", "03/04/1990")
        pasta("PESSOA EXEMPLO - DEMO-100")
        pasta("PESSOA EXEMPLO - DEMO-200")
        cache.sincronizarComPastas(photos())
        assertEquals(mapOf("DEMO-100" to "01/02/1980", "DEMO-200" to "03/04/1990"),
            cache().dadosCadastrados().associate { it.prontuario to it.nascimento })
        assertEquals(2, cache().totalPacientes())
    }

    @Test fun `reconciliacao nao mistura prontuarios distintos nem nascimento conflitante`() {
        arquivo().writeText("""{
          "__schema__":{"versao":2},
          "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":1},
          "PESSOA EXEMPLO":{"prontuario":"DEMO-200","nascimento":"03/04/1990","simulacoes":4},
          "OUTRA PESSOA | 300":{"prontuario":"300","nascimento":"05/06/1980"},
          "OUTRA PESSOA":{"prontuario":"300","nascimento":"07/08/1990"}
        }""")
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
        assertEquals(4, cache.totalPacientes())
        assertEquals(2, cache.obterContagemSimulacoes("Pessoa Exemplo", "DEMO-100"))
        assertEquals(4, cache.obterContagemSimulacoes("Pessoa Exemplo", "DEMO-200"))
    }

    @Test fun `backup de ida e volta nao incorpora prontuario no nome nem duplica`() {
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
        val texto = cache.exportarCsv()
        assertEquals(1, cache.importarCsv(texto))
        assertEquals(1, cache.totalPacientes())
        assertEquals("PESSOA EXEMPLO", cache.dadosCadastrados().single().nome)
        assertEquals(1, cache.obterContagemSimulacoes("Pessoa Exemplo", "DEMO-100"))
    }

    @Test fun `importacao de backup legado com chave composta conserva identidade`() {
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "DEMO-100", "01/02/1980")
        cache.importarCsv("NOME;PRONTUARIO;NASCIMENTO;SIMULACOES;ULTIMA_SIMULACAO\nPESSOA EXEMPLO | DEMO100;DEMO-100;01/02/1980;2;")
        assertEquals(1, cache.totalPacientes())
        assertEquals(2, cache.dadosCadastrados().single().simulacoes)
        assertEquals("PESSOA EXEMPLO", cache.dadosCadastrados().single().nome)
    }

    @Test fun `falha no backup impede conciliacao e mantem arquivo original inteiro`() {
        val original = """{"__schema__":{"versao":2},"PESSOA EXEMPLO | 100":{"prontuario":"100","nascimento":"01/02/1980"},"PESSOA EXEMPLO":{"prontuario":"100"}}"""
        arquivo().writeText(original)
        File(tmp.root, "pacientes_cache.v2.bak").mkdirs()
        val cache = cache()
        assertEquals(2, cache.totalPacientes())
        pasta("PESSOA EXEMPLO - 100")
        cache.sincronizarComPastas(photos())
        assertEquals(original, arquivo().readText())
    }

    @Test fun `backup anterior nunca e sobrescrito ao retomar migracao`() {
        val original = """{"__schema__":{"versao":2},"PESSOA EXEMPLO | 100":{"prontuario":"100"},"PESSOA EXEMPLO":{"prontuario":"100"}}"""
        arquivo().writeText(original)
        File(tmp.root, "pacientes_cache.v2.bak").writeText("backup anterior")
        assertEquals(1, cache().totalPacientes())
        assertEquals("backup anterior", File(tmp.root, "pacientes_cache.v2.bak").readText())
        assertTrue(tmp.root.listFiles()!!.any { it.extension == "bak" && it.readText() == original })
    }

    @Test fun `pastas reservadas e legado sem prontuario nao criam cards fantasmas`() {
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "100", "01/02/1980")
        cache.registrarSimulacao("Pessoa Exemplo", "200", "03/04/1990")
        pasta("PESSOA EXEMPLO")
        pasta("_QUARENTENA_ARQUIVADAS")
        pasta("_CONFIG_PHOTOID_RT")
        pasta("BACKUP_ATUALIZACAO")
        assertEquals(0, cache.sincronizarComPastas(photos()))
        assertEquals(2, cache.totalPacientes())
    }

    @Test fun `duplicata antiga de reirradiacao e corrigida somente com evidencia da pasta`() {
        arquivo().writeText("""{
          "__schema__":{"versao":2},
          "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":2},
          "PESSOA EXEMPLO":{"prontuario":"DEMO-100 NOVA SIMULACAO 1","nascimento":"","simulacoes":2,"ultima_simulacao":300}
        }""")
        val cache = cache()
        assertEquals(2, cache.totalPacientes())
        pasta("PESSOA EXEMPLO - DEMO-100 NOVA SIMULACAO 1", "P_E_POS_NS1_12_NOV_2026_11_00_00_1.jpg")
        assertEquals(0, cache.sincronizarComPastas(photos()))
        assertEquals(1, cache().totalPacientes())
        val paciente = cache().dadosCadastrados().single()
        assertEquals("DEMO-100", paciente.prontuario)
        assertEquals("01/02/1980", paciente.nascimento)
        assertEquals(2, paciente.simulacoes)
    }

    @Test fun `pontuacao diferente do prontuario nao autoriza fusao automatica`() {
        arquivo().writeText("""{
          "__schema__":{"versao":2},
          "PESSOA EXEMPLO | DEMO100":{"prontuario":"DEMO-100","nascimento":"01/02/1980","simulacoes":1},
          "PESSOA EXEMPLO":{"prontuario":"DEMO100","nascimento":"03/04/1990","simulacoes":4}
        }""")
        val cache = cache()
        pasta("PESSOA EXEMPLO - DEMO100")
        cache.sincronizarComPastas(photos())
        assertEquals(2, cache.totalPacientes())
        assertEquals(setOf("DEMO-100", "DEMO100"), cache.dadosCadastrados().map { it.prontuario }.toSet())
        assertEquals("01/02/1980", cache.dadosCadastrados().single { it.prontuario == "DEMO-100" }.nascimento)
        assertEquals("03/04/1990", cache.obterDadosPaciente("Pessoa Exemplo", "DEMO100")?.nascimento)
        assertEquals("01/02/1980", cache.obterDadosPaciente("Pessoa Exemplo", "DEMO-100")?.nascimento)
        cache.tocarUltimaSimulacao("Pessoa Exemplo", "DEMO100")
        assertEquals(4, cache.obterContagemSimulacoes("Pessoa Exemplo", "DEMO100"))
        assertEquals(1, cache.obterContagemSimulacoes("Pessoa Exemplo", "DEMO-100"))
    }

    @Test fun `registro sem prontuario nao e unido por nome com cadastro completo`() {
        arquivo().writeText("""{
          "__schema__":{"versao":3},
          "PESSOA EXEMPLO | 100":{"prontuario":"100","nascimento":"01/02/1980","simulacoes":1},
          "PESSOA EXEMPLO":{"prontuario":"","nascimento":"","simulacoes":4}
        }""")
        val cache = cache()
        cache.registrarSimulacao("Pessoa Exemplo", "100", "01/02/1980")
        assertEquals(2, cache.totalPacientes())
        assertEquals(2, cache.obterContagemSimulacoes("Pessoa Exemplo", "100"))
    }
}
