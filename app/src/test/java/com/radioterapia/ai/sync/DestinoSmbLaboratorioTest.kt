package com.radioterapia.ai.sync

import com.radioterapia.ai.sync.destino.DestinoSmb
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Opt-in: listener TCP sintético no loopback encerra duas negociações com RST. */
class DestinoSmbLaboratorioTest {
    @get:Rule val arquivos = TemporaryFolder()

    @Test fun `SMBJ real abandona socket interrompido e faz so uma reconexao`() {
        assumeTrue(System.getenv("PHOTOID_SMB_RESET_LAB") == "1")
        val adaptador = DestinoSmb(PerfilSync(
            id = "laboratorio", nome = "Laboratório sintético", host = "127.0.0.1",
            porta = 14475, share = "LAB", usuario = "photoidtest", protocolo = "SMB2"), "synth473")
        val log = LogConexao()
        val local = arquivos.newFile("foto-sintetica.bin").apply { writeBytes(ByteArray(196625)) }
        try {
            val resultado = adaptador.enviar(local, "sintetico", "foto.bin", log)
            assertFalse(resultado.sucesso)
            assertFalse(resultado.permanente)
            assertTrue(resultado.erro + "\n" + log.texto(), resultado.conexaoInterrompida)
            assertTrue(resultado.erro, resultado.erro.contains("tentativa=2/2"))
            assertTrue(resultado.erro, resultado.erro.contains("SocketException"))
            assertEquals(log.texto(), 1, "reconexão".toRegex().findAll(log.texto()).count())
        } finally { adaptador.fechar() }
    }
}
