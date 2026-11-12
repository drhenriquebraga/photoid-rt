package com.radioterapia.ai.camera

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.radioterapia.ai.session.SessionManager
import com.radioterapia.ai.ui.RegrasFinalizacao
import com.radioterapia.ai.util.GaleriaFotos
import com.radioterapia.ai.util.NomeArquivo
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Android index, isolated user and generated images only. */
object GaleriaFotosInstrumentation {
    @RequiresApi(29)
    fun verificar(context: Context): String {
        check(Process.myUid() / 100000 >= 10) { "Requires isolated Android test user" }
        check(Build.VERSION.SDK_INT >= 29) { "MediaStore regression requires API 29+" }
        val suffix = System.nanoTime().toString()
        val root = File(Environment.getExternalStorageDirectory(), "PhotoID_GalleryRegression_$suffix")
        val source = File(context.cacheDir, "gallery-regression-$suffix.jpg")
        val albumName = "DEMO_POS_12_NOV_2026_12_00_00_$suffix.jpg"
        try {
            escreverImagem(source, Color.RED)
            GaleriaFotos.salvar(context, source, albumName)
            val first = idsDoAlbum(context, albumName)
            check(first.size == 1) { "Expected one initial publication: ${first.size}" }
            escreverImagem(source, Color.GREEN)
            GaleriaFotos.salvar(context, source, albumName)
            val second = idsDoAlbum(context, albumName)
            check(second == first) { "Repeated save inserted another row" }
            val published = context.contentResolver.openInputStream(ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, second.single()))!!.use { it.readBytes() }
            check(published.contentEquals(source.readBytes())) { "Gallery did not update existing image" }
            check(runCatching { GaleriaFotos.salvar(context, source, NomeArquivo.nomeOriginal(albumName)) }.isFailure)
            check(idsDoAlbum(context, NomeArquivo.nomeOriginal(albumName)).isEmpty()) { "Full-frame original leaked into gallery" }

            val photos = File(root, "PHOTOS")
            val patient = File(photos, "PESSOA EXEMPLO - DEMO-GALLERY").apply { check(mkdirs()) }
            val crop = File(patient, "P_E_POS_12_NOV_2026_12_00_00_1.jpg")
            val original = File(patient, NomeArquivo.nomeOriginal(crop.name))
            source.copyTo(crop)
            escreverImagem(original, Color.BLUE)
            val originalBytes = original.readBytes()
            val cropBytes = crop.readBytes()
            scan(context, arrayOf(crop.absolutePath, original.absolutePath))
            check(imagensPorCaminho(context, crop, original) == 2) { "Legacy negative control was not indexed" }
            GaleriaFotos.protegerAcervo(context, photos)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (imagensPorCaminho(context, crop, original) != 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100)
            }
            check(imagensPorCaminho(context, crop, original) == 0) { "Acervo still appears in image index" }
            check(original.readBytes().contentEquals(originalBytes)) { "Original changed during index migration" }
            check(crop.readBytes().contentEquals(cropBytes)) { "Crop changed during index migration" }
            verificarReconstrucao(context, patient, crop, originalBytes)
            return "Gallery save twice: same row, latest bytes. Legacy acervo index: 2 -> 0; both files preserved. Reopened session keeps identity, crop and original."
        } finally {
            // Delete only unique synthetic records/files created in this test.
            idsDoAlbum(context, albumName).forEach { id ->
                context.contentResolver.delete(ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id), null, null)
            }
            source.delete()
            if (root.name == "PhotoID_GalleryRegression_$suffix" && root.parentFile == Environment.getExternalStorageDirectory()) {
                root.deleteRecursively()
                scan(context, arrayOf(root.absolutePath))
            }
        }
    }

    private fun verificarReconstrucao(context: Context, patient: File, crop: File, originalBytes: ByteArray) {
        val session = SessionManager(context)
        check(!session.temRascunho()) { "Test will not replace an existing session" }
        try {
            session.editandoNomePasta = patient.name
            session.editandoNumSim = 1
            val inSession = checkNotNull(session.adicionarDaPasta(crop, SessionManager.Category.POSITIONING))
            val resumed = SessionManager(context)
            check(resumed.nomeDeOrigem(inSession) == crop.name) { "Reconstructed name did not survive restart" }
            escreverImagem(inSession, Color.YELLOW)
            repeat(2) {
                val name = RegrasFinalizacao.nomeAoRegravar("NEW_POS_12_NOV_2026_13_00_00_1.jpg",
                    resumed.nomeDeOrigem(inSession), NomeArquivo.Tipo.POSICIONAMENTO, 1, true)
                check(name == crop.name)
                inSession.copyTo(File(patient, name), overwrite = true)
                checkNotNull(resumed.originalDe(inSession)).copyTo(File(patient, NomeArquivo.nomeOriginal(name)), overwrite = true)
            }
            check(patient.listFiles()!!.count { it.extension == "jpg" } == 2) { "Refinalization created duplicate files" }
            check(File(patient, NomeArquivo.nomeOriginal(crop.name)).readBytes().contentEquals(originalBytes))
            resumed.editandoNomePasta = "OUTRA PESSOA - OUTRO-ID"
            check(resumed.nomeDeOrigem(inSession) == null) { "Origin crossed patient folder" }
            resumed.editandoNomePasta = patient.name
            resumed.editandoNumSim = 2
            check(resumed.nomeDeOrigem(inSession) == null) { "Origin crossed simulation" }
            resumed.editandoNumSim = 1
            val face = File(patient, "P_E_ROST_12_NOV_2026_12_00_00_1.jpg")
            escreverImagem(face, Color.GRAY)
            val inSessionFace = checkNotNull(resumed.adicionarDaPasta(face, SessionManager.Category.FACE))
            check(resumed.nomeDeOrigem(inSessionFace) == face.name)
            val replacement = File(context.cacheDir, "gallery-face-replacement.jpg")
            escreverImagem(replacement, Color.WHITE)
            val newFace = resumed.adicionarFoto(replacement, SessionManager.Category.FACE)
            check(resumed.nomeDeOrigem(newFace) == null) { "New capture retained old photo identity" }
        } finally {
            SessionManager(context).limparSessao()
        }
    }

    private fun escreverImagem(file: File, color: Int) {
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
    }

    @RequiresApi(29)
    private fun idsDoAlbum(context: Context, name: String): List<Long> =
        context.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
            arrayOf(name, GaleriaFotos.CAMINHO, context.packageName), null)!!.use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }

    @Suppress("DEPRECATION")
    private fun imagensPorCaminho(context: Context, vararg files: File): Int = files.sumOf { file ->
        context.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID), "${MediaStore.MediaColumns.DATA} = ?",
            arrayOf(file.absolutePath), null)!!.use { it.count }
    }

    private fun scan(context: Context, paths: Array<String>) {
        val latch = CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(context, paths, null) { _, _ -> latch.countDown() }
        check(latch.await(15, TimeUnit.SECONDS)) { "Media scanner timed out" }
    }
}
