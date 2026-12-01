package com.radioterapia.ai.print

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * A ficha entregue ao serviço de impressão do Android.
 *
 * É por aqui que saem as impressoras Bluetooth, Wi-Fi Direct e USB. Quem
 * descobre a impressora e fala o protocolo dela é o serviço de impressão
 * instalado no tablet (o padrão do Android ou o plugin do fabricante), e não o
 * app: o app só entrega o PDF pronto. Por isso este arquivo não tem rede nem
 * Bluetooth, e o manifest não pede permissão nenhuma para isso. Protocolo
 * Bluetooth próprio foi avaliado e recusado: alto risco, baixo retorno.
 *
 * O PDF vai inteiro, como está. Quando o operador escolhe um intervalo de
 * páginas no diálogo do sistema, quem recorta é o próprio serviço de impressão,
 * a partir do documento completo.
 */
class AdaptadorImpressaoPdf(
    private val pdf: File,
    private val nomeTrabalho: String,
    private val paginas: Int,
) : PrintDocumentAdapter() {

    override fun onLayout(antigos: PrintAttributes?, novos: PrintAttributes,
                          cancelamento: CancellationSignal?, retorno: LayoutResultCallback,
                          extras: Bundle?) {
        if (cancelamento?.isCanceled == true) {
            retorno.onLayoutCancelled()
            return
        }
        val info = PrintDocumentInfo.Builder("$nomeTrabalho.pdf")
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(if (paginas > 0) paginas else PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
            .build()
        // O conteúdo não depende do papel escolhido; reescrever quando os
        // atributos mudam só custa uma cópia do arquivo.
        retorno.onLayoutFinished(info, antigos != novos)
    }

    override fun onWrite(paginasPedidas: Array<out PageRange>, destino: ParcelFileDescriptor,
                         cancelamento: CancellationSignal?, retorno: WriteResultCallback) {
        // Fora da thread principal: a ficha com fotos passa de alguns MB, e o
        // diálogo do sistema congelaria durante a cópia.
        Thread {
            var completo = false
            var erro: Exception? = null
            try {
                FileInputStream(pdf).use { entrada ->
                    // GUARDA: o FileOutputStream NÃO é fechado. O descritor
                    // pertence ao ParcelFileDescriptor, e fechá-lo por fora é
                    // fechamento duplo, que o fdsan do Android 10+ acusa. Quem
                    // fecha é o dono, logo abaixo.
                    completo = copiarComCancelamento(entrada, FileOutputStream(destino.fileDescriptor)) {
                        cancelamento?.isCanceled == true
                    }
                }
            } catch (e: Exception) {
                erro = e
            } finally {
                try { destino.close() } catch (_: Exception) { }
            }
            when {
                erro != null -> retorno.onWriteFailed(erro.message ?: erro.javaClass.simpleName)
                completo -> retorno.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                else -> retorno.onWriteCancelled()
            }
        }.start()
    }

    companion object {
        /**
         * O nome do trabalho na fila e no visor da impressora: o nome de
         * entrega da ficha (nome completo em ASCII), sem a extensão.
         */
        fun nomeDoTrabalho(nomeEntrega: String?, arquivo: File): String =
            (nomeEntrega?.takeIf { it.isNotBlank() } ?: arquivo.name)
                .trim()
                .removeSuffix(".pdf").removeSuffix(".PDF")
                .ifBlank { "PhotoID_RT" }

        /**
         * Copia em blocos e para no primeiro bloco depois do cancelamento.
         * Devolve falso quando foi cancelada, verdadeiro quando copiou tudo.
         */
        fun copiarComCancelamento(entrada: InputStream, saida: OutputStream,
                                  cancelado: () -> Boolean): Boolean {
            val bloco = ByteArray(64 * 1024)
            while (true) {
                if (cancelado()) return false
                val lidos = entrada.read(bloco)
                if (lidos < 0) break
                saida.write(bloco, 0, lidos)
            }
            saida.flush()
            return true
        }
    }
}
