package com.radioterapia.ai.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException

/**
 * Uma publicação por foto no álbum do Android. O acervo clínico conserva o
 * recorte e o quadro cheio; só o recorte é publicado em Pictures/PhotoID_RT.
 * Inserir outra linha a cada salvamento fazia a Galeria mostrar duplicatas.
 */
object GaleriaFotos {
    internal const val CAMINHO = "Pictures/PhotoID_RT/"

    /** Chamado em IO. Serializa consulta + gravação de duas telas do app. */
    @Synchronized
    fun salvar(context: Context, origem: File, nome: String) {
        require(nome == File(nome).name && !nome.contains('\\') && !nome.startsWith('.'))
        require(!NomeArquivo.ehOriginal(nome)) { "Original não é publicação de galeria" }
        if (!origem.isFile || origem.length() == 0L) throw IOException("Foto não disponível")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            salvarMediaStore(context, origem, nome)
        } else {
            @Suppress("DEPRECATION")
            val pasta = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PhotoID_RT")
            pasta.mkdirs()
            val destino = File(pasta, nome)
            origem.copyTo(destino, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(destino.absolutePath), arrayOf("image/jpeg"), null)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun salvarMediaStore(context: Context, origem: File, nome: String) {
        val resolver = context.contentResolver
        val colecao = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        // Só atualiza publicação DESTE app, neste álbum, com o mesmo nome.
        // Falha de consulta não vira INSERT: isso recriaria a duplicação.
        val cursor = resolver.query(colecao, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
            arrayOf(nome, CAMINHO, context.packageName), "${MediaStore.Images.Media._ID} DESC")
            ?: throw IOException("Falha ao consultar álbum")
        val existente = cursor.use {
            if (it.moveToFirst()) ContentUris.withAppendedId(colecao, it.getLong(0)) else null
        }
        val nova = existente == null
        val uri = existente ?: resolver.insert(colecao, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, nome)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, CAMINHO)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("Falha ao publicar foto")
        try {
            resolver.openOutputStream(uri, "wt")?.use { saida ->
                origem.inputStream().use { it.copyTo(saida) }
            } ?: throw IOException("Falha ao gravar foto publicada")
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000)
            }, null, null)
        } catch (error: Exception) {
            // Só remove a publicação nova incompleta desta chamada. Nunca a
            // foto clínica, o original ou uma imagem preexistente do usuário.
            if (nova) try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw error
        }
    }

    /**
     * Esconde o acervo estruturado do scanner, sem mover/apagar uma foto.
     * A primeira criação também pede nova varredura: entradas de instalações
     * anteriores precisam deixar de ser imagens no índice do Android.
     */
    fun protegerAcervo(context: Context, pasta: File) {
        try {
            pasta.mkdirs()
            if (File(pasta, ".nomedia").createNewFile()) {
                MediaScannerConnection.scanFile(context, arrayOf(pasta.absolutePath), null, null)
            }
        } catch (_: Exception) { /* A pasta clínica continua sendo a fonte. */ }
    }

    /** Mesma separação para a pasta de documentos escolhida pelo usuário. */
    fun protegerAcervo(context: Context, pasta: DocumentFile) {
        try {
            if (pasta.uri.authority == "com.android.externalstorage.documents") {
                val partes = DocumentsContract.getDocumentId(pasta.uri).split(':', limit = 2)
                if (partes.size == 2) {
                    val volume = if (partes[0].equals("primary", true))
                        Environment.getExternalStorageDirectory() else File("/storage", partes[0])
                    val local = File(volume, partes[1])
                    if (local.isDirectory && local.canWrite()) {
                        protegerAcervo(context, local)
                        return
                    }
                }
            }
            if (pasta.findFile(".nomedia") == null) pasta.createFile("application/octet-stream", ".nomedia")
        } catch (_: Exception) { /* Provedor remoto pode não ter galeria local. */ }
    }
}
