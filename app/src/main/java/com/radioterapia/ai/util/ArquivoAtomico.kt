package com.radioterapia.ai.util

import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.io.IOException

/** Troca uma cópia clínica inteira; falha de leitura/escrita restaura a anterior. */
object ArquivoAtomico {
    fun copiar(origem: File, destino: File) {
        val esperado = origem.length()
        if (!origem.isFile || esperado <= 0L) throw IOException()
        origem.inputStream().use { copiar(it, destino, esperado) }
    }

    /** A entrada pertence ao chamador; o arquivo de saída só é confirmado ao terminar. */
    internal fun copiar(entrada: InputStream, destino: File, tamanhoEsperado: Long? = null) {
        val arquivo = AtomicFile(destino)
        val saida = arquivo.startWrite()
        try {
            val copiados = entrada.copyTo(saida)
            if (tamanhoEsperado != null && copiados != tamanhoEsperado) throw IOException()
            arquivo.finishWrite(saida)
        } catch (error: Exception) {
            arquivo.failWrite(saida)
            throw error
        }
    }
}
