package com.radioterapia.ai.sync

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Peças comuns aos testes dos destinos contra servidor real.
 *
 * Tudo sintético: usuário, senha, nome de pasta e conteúdo de foto são
 * inventados, e os servidores escutam só no loopback, em porta livre.
 */
internal object ServidoresDeTeste {
    const val USUARIO = "photoid-teste"
    const val SENHA = "senha-sintetica-1"

    /** Pasta de paciente no formato do app: nome normalizado e prontuário. */
    const val PASTA_PACIENTE = "PHOTOS/MARIA DA SILVA SINTETICA - 900001"
    const val NOME_FOTO = "M_S_S_ROST_04_OUT_2026_14_05_09_1.jpg"

    /**
     * Conteúdo de foto que denuncia transferência em modo texto: começa como
     * JPEG e repete CR, LF, CR LF e NUL ao longo de vários blocos de 64 KiB.
     */
    fun fotoSintetica(tamanho: Int = 300_007, semente: Int = 7): ByteArray =
        ByteArray(tamanho) { i ->
            when ((i + semente) % 9) {
                0 -> 0x0D
                1 -> 0x0A
                2 -> 0x00
                3 -> 0x1A
                4 -> 0xFF.toByte()
                else -> ((i * 31 + semente) and 0xFF).toByte()
            }
        }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    /** Só no loopback: sem endereço, o firewall do Windows pergunta pelo Java. */
    fun portaLivre(): Int = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }

    fun gravar(pasta: File, nome: String, conteudo: ByteArray): File =
        File(pasta, nome).apply { writeBytes(conteudo) }

    /** Arquivos de prova do teste de conexão que tenham ficado para trás. */
    fun sobrasDeProva(raiz: File): List<File> =
        raiz.walkTopDown().filter { it.isFile && it.name.startsWith(".photoid_teste_") }.toList()
}
