package com.radioterapia.ai.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAV de transporte, montado em memória. O app nunca cria um arquivo de áudio. */
internal object AudioConsultaPcm {
    const val TAXA = 16_000
    const val MAX_SEGUNDOS = 25

    fun wav(amostras: ShortArray): ByteArray {
        require(amostras.size in 1..TAXA * MAX_SEGUNDOS)
        val bytesPcm = amostras.size * Short.SIZE_BYTES
        return ByteBuffer.allocate(44 + bytesPcm).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + bytesPcm)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(TAXA)
            putInt(TAXA * Short.SIZE_BYTES)
            putShort(Short.SIZE_BYTES.toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(bytesPcm)
            asShortBuffer().put(amostras)
        }.array()
    }
}
