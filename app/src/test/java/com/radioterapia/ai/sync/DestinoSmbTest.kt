package com.radioterapia.ai.sync

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.common.SMBRuntimeException
import com.radioterapia.ai.sync.destino.DestinoSmb
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketException
import java.util.concurrent.ExecutionException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** Só dados sintéticos e transporte injetado; nenhum endereço clínico é acessado. */
class DestinoSmbTest {
    private fun destino(protocolo: String = "SMB2") = DestinoSmb(
        PerfilSync("teste", "Teste sintético", protocolo = protocolo), "")

    private fun config(destino: DestinoSmb): SmbConfig =
        DestinoSmb::class.java.getDeclaredMethod("configurar").let {
            it.isAccessible = true
            it.invoke(destino) as SmbConfig
        }

    // Exercita a fronteira que envolve abrir/escrever/fechar o arquivo no adaptador.
    private fun enviar(destino: DestinoSmb, transferencia: () -> DestinoSync.Resultado): DestinoSync.Resultado =
        DestinoSmb::class.java.getDeclaredMethod("resultadoEnvio", LogConexao::class.java,
            Boolean::class.javaPrimitiveType, Function0::class.java).let {
            it.isAccessible = true
            it.invoke(destino, null, false, transferencia) as DestinoSync.Resultado
        }

    private fun queda(): Exception = SMBRuntimeException(TransportException(ExecutionException(
        SMBRuntimeException(TransportException(SocketException("Software caused connection abort"))))))

    @Test fun `blocos de rede sao limitados sem desligar assinatura ou cifragem`() {
        val comum = config(destino())
        assertEquals(64 * 1024, comum.writeBufferSize)
        assertEquals(64 * 1024, comum.readBufferSize)
        assertTrue(comum.isSigningRequired)
        assertFalse(comum.isEncryptData)
        val protegido = config(destino("SMB3"))
        assertTrue(protegido.isSigningRequired)
        assertTrue(protegido.isEncryptData)
    }

    @Test fun `queda encapsulada no meio da foto reinicia uma vez desde o byte zero`() {
        val dados = ByteArray(3 * 64 * 1024 + 17) { (it * 31).toByte() }
        val remoto = ByteArrayOutputStream()
        var tentativas = 0
        var confirmacoes = 0
        val adaptador = destino()
        val offsets = mutableListOf<Long>()
        val resultado = enviar(adaptador) {
            tentativas++
            remoto.reset() // FILE_OVERWRITE_IF: retentativa substitui a parte incompleta.
            dados.inputStream().use { entrada ->
                adaptador.copiarBlocos(entrada, dados.size.toLong(), { bloco, offset, quantidade ->
                    offsets.add(offset)
                    assertTrue(quantidade <= 64 * 1024)
                    if (tentativas == 1 && offset >= 64 * 1024) throw queda()
                    remoto.write(bloco, 0, quantidade)
                    quantidade.toLong()
                }, { confirmacoes++ })
            }
            DestinoSync.Resultado.OK
        }
        assertTrue(resultado.erro, resultado.sucesso)
        assertEquals(2, tentativas)
        assertEquals(listOf(0L, 65536L, 0L, 65536L, 131072L, 196608L), offsets)
        assertEquals(1, confirmacoes)
        assertArrayEquals(dados, remoto.toByteArray())
    }

    @Test fun `rede que continua indisponivel nao cria loop e expõe causa raiz`() {
        var tentativas = 0
        val resultado = enviar(destino()) { tentativas++; throw queda() }
        assertFalse(resultado.sucesso)
        assertFalse(resultado.permanente)
        assertTrue(resultado.conexaoInterrompida)
        assertEquals(2, tentativas)
        assertTrue(resultado.erro, resultado.erro.contains("SocketException"))
    }

    @Test fun `permissao negada nao gera retentativa`() {
        var tentativas = 0
        val resultado = enviar(destino()) {
            tentativas++
            throw SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value,
                SMB2MessageCommandCode.SMB2_CREATE, null)
        }
        assertFalse(resultado.sucesso)
        assertTrue(resultado.permanente)
        assertEquals(1, tentativas)
    }

    @Test fun `falha de arquivo local nao e repetida como falha de rede`() {
        var tentativas = 0
        val resultado = enviar(destino()) { tentativas++; throw IOException("arquivo local indisponível") }
        assertFalse(resultado.sucesso)
        assertEquals(1, tentativas)
    }

    @Test fun `ack parcial nao confirma arquivo nem avanca para bloco seguinte`() {
        val adaptador = destino()
        var gravacoes = 0
        var confirmou = false
        val resultado = enviar(adaptador) {
            adaptador.copiarBlocos(ByteArray(100000).inputStream(), 100000, { _, _, qtd ->
                gravacoes++
                qtd.toLong() - 1
            }, { confirmou = true })
            DestinoSync.Resultado.OK
        }
        assertFalse(resultado.sucesso)
        assertEquals(1, gravacoes)
        assertFalse(confirmou)
        assertTrue(resultado.erro, resultado.erro.contains("bytes=0/100000"))
    }

    @Test fun `mudanca no tamanho da fonte nao confirma arquivo`() {
        for ((real, esperado) in listOf(20 to 21, 22 to 21)) {
            var confirmou = false
            val adaptador = destino()
            val resultado = enviar(adaptador) {
                adaptador.copiarBlocos(ByteArray(real).inputStream(), esperado.toLong(),
                    { _, _, qtd -> qtd.toLong() }, { confirmou = true })
                DestinoSync.Resultado.OK
            }
            assertFalse(resultado.sucesso)
            assertFalse(confirmou)
        }
    }

    @Test fun `flush recusado nao confirma envio`() {
        val adaptador = destino()
        val resultado = enviar(adaptador) {
            adaptador.copiarBlocos(ByteArray(21).inputStream(), 21,
                { _, _, qtd -> qtd.toLong() }, { throw IOException("flush recusado") })
            DestinoSync.Resultado.OK
        }
        assertFalse(resultado.sucesso)
        assertTrue(resultado.erro, resultado.erro.contains("confirmação da gravação"))
    }

    @Test fun `prova detecta conteudo alterado truncado e com cauda extra`() {
        val original = ByteArray(196625) { (it * 31 + 7).toByte() }
        val adaptador = destino()
        adaptador.conferirProva(original.inputStream(), original)
        val diferente = original.copyOf().also { it[66000] = (it[66000] + 1).toByte() }
        for (invalido in listOf(diferente, original.copyOf(original.size - 1), original + byteArrayOf(1))) {
            assertThrows(IOException::class.java) { adaptador.conferirProva(invalido.inputStream(), original) }
        }
    }

    @Test fun `desligar durante falha impede reconexao e preserva pendencia sem erro`() {
        var ligado = true
        var tentativas = 0
        val adaptador = DestinoSmb(PerfilSync("teste", "Sintético"), "", continuar = { ligado })
        val resultado = enviar(adaptador) { tentativas++; ligado = false; throw queda() }
        assertFalse(resultado.sucesso)
        assertEquals("", resultado.erro)
        assertEquals(1, tentativas)
    }

    @Test fun `cancelamento encapsulado nao dispara reconexao`() {
        var tentativas = 0
        val resultado = enviar(destino()) {
            tentativas++
            throw SMBRuntimeException(TransportException(CancellationException()))
        }
        assertFalse(resultado.sucesso)
        assertEquals("", resultado.erro)
        assertEquals(1, tentativas)
    }

    @Test fun `desligar durante escrita para antes do proximo bloco e do flush`() {
        var ligado = true
        var gravacoes = 0
        val adaptador = DestinoSmb(PerfilSync("teste", "Sintético"), "", continuar = { ligado })
        val resultado = enviar(adaptador) {
            adaptador.copiarBlocos(ByteArray(100000).inputStream(), 100000, { _, _, qtd ->
                gravacoes++
                ligado = false
                qtd.toLong()
            }, { fail("Não pode confirmar após desligamento") })
            DestinoSync.Resultado.OK
        }
        assertFalse(resultado.sucesso)
        assertEquals("", resultado.erro)
        assertEquals(1, gravacoes)
    }

    @Test fun `diagnostico nao inclui nome de paciente ou caminho da excecao`() {
        val resultado = enviar(destino()) { throw IOException("PACIENTE INVENTADO - 123/foto.jpg") }
        assertFalse(resultado.erro.contains("PACIENTE"))
        assertFalse(resultado.erro.contains("123"))
        assertFalse(resultado.erro.contains("foto.jpg"))
        assertTrue(resultado.erro.contains("IOException"))
    }
}
