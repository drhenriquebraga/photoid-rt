package com.radioterapia.ai.camera

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.treatment.AddPhotoInTreatmentActivity
import com.radioterapia.ai.treatment.TreatmentPhotoFetcher
import com.radioterapia.ai.util.EdicaoFotosLocais
import com.radioterapia.ai.util.NomeArquivo
import com.radioterapia.ai.util.StorageLocal
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException

/** Exercises real materialization and rollback with synthetic cached files; no SMB connection. */
object SnapshotRemotoInstrumentation {
    fun verificar(runner: Instrumentation): String {
        check(Process.myUid() / 100000 >= 10) { "Remote snapshot test requires an isolated secondary user" }
        val context = runner.targetContext
        val config = AppConfig(context)
        check(!SyncConfig(context).ativo && config.obterDestinosAtivos().none { it.valido() })
        check(config.pastaFotosUri.isBlank())
        val nonce = System.nanoTime()
        val root = File(context.filesDir, "snapshot-materialization-$nonce").apply { check(mkdirs()) }
        val cache = File(context.cacheDir, "snapshot-source-$nonce").apply { check(mkdirs()) }
        val oldRoot = config.pastaBaseCustom
        val name = "Pessoa Exemplo Remota"
        val record = "DEMO-SNAPSHOT-$nonce"
        var activity: AddPhotoInTreatmentActivity? = null
        try {
            config.pastaBaseCustom = root.absolutePath
            val target = File(StorageLocal.photos(context), StorageLocal.nomePastaPaciente(name, record)).apply { check(mkdirs()) }
            val sources = (1..2).map { number ->
                File(cache, NomeArquivo.montar(name, NomeArquivo.Tipo.POSICIONAMENTO, 1,
                    1794470400000L + number * 1000, number, "jpg")).also { file ->
                    val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(if (number == 1) Color.GRAY else Color.BLUE)
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    bitmap.recycle()
                }
            }
            val bytes = sources.associate { it.name to it.readBytes() }
            val snapshot = TreatmentPhotoFetcher.Simulacao(name, target.name, 1, 1794470400000L,
                sources.map { TreatmentPhotoFetcher.FotoInfo(it, it.name,
                    TreatmentPhotoFetcher.TipoFoto.POSICIONAMENTO, 1794470400000L) },
                TreatmentPhotoFetcher.Origem.SERVIDOR)
            activity = runner.startActivitySync(Intent(context, AddPhotoInTreatmentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(AddPhotoInTreatmentActivity.EXTRA_NOME, name)
                putExtra(AddPhotoInTreatmentActivity.EXTRA_PRONTUARIO, record)
                putExtra(AddPhotoInTreatmentActivity.EXTRA_PASTA, target.name)
                putExtra(AddPhotoInTreatmentActivity.EXTRA_NUM_SIMULACAO, 1)
                putExtra(AddPhotoInTreatmentActivity.EXTRA_EDITAR_FOTOS, true)
            }) as AddPhotoInTreatmentActivity
            val screen = checkNotNull(activity)
            // Reflection is restricted to injecting a remote snapshot without a live institutional server.
            val targetType = Class.forName("com.radioterapia.ai.treatment.AddPhotoInTreatmentActivity\$PastaAlvo")
            val fileTargetType = Class.forName("com.radioterapia.ai.treatment.AddPhotoInTreatmentActivity\$PastaAlvo\$Arquivo")
            val fileTarget = fileTargetType.getDeclaredConstructor(File::class.java).apply { isAccessible = true }.newInstance(target)
            val materialize = AddPhotoInTreatmentActivity::class.java.getDeclaredMethod(
                "materializarSnapshotRemoto", TreatmentPhotoFetcher.Simulacao::class.java, targetType).apply { isAccessible = true }
            val pending = AddPhotoInTreatmentActivity::class.java.getDeclaredMethod("materializacaoPendente").apply { isAccessible = true }

            materialize.invoke(screen, snapshot, fileTarget)
            check(sources.all { File(target, it.name).readBytes().contentEquals(bytes.getValue(it.name)) }) {
                "Materialization did not preserve every snapshot photo"
            }
            check(sources.all { it.readBytes().contentEquals(bytes.getValue(it.name)) }) { "Materialization changed cached sources" }
            check(pending.invoke(screen) == false) { "Complete snapshot remained pending" }
            check(!EdicaoFotosLocais.foiEditada(context, target.name, 1)) { "Copy-only snapshot was marked edited" }
            check(target.listFiles().orEmpty().none { it.extension == "pdf" }) { "Materialization generated a PDF before editing" }

            sources.forEach { check(File(target, it.name).delete()) }
            val conflict = File(target, sources.last().name).apply { writeBytes(byteArrayOf(3, 1, 4, 1, 5, 9)) }
            val conflictBytes = conflict.readBytes()
            val failure = runCatching { materialize.invoke(screen, snapshot, fileTarget) }.exceptionOrNull()
            check(failure is InvocationTargetException && failure.targetException is IOException) { "Conflicting snapshot was accepted: $failure" }
            check(!File(target, sources.first().name).exists()) { "Rollback left a new partial snapshot copy" }
            check(conflict.readBytes().contentEquals(conflictBytes)) { "Rollback changed a pre-existing conflicting file" }
            check(sources.all { it.readBytes().contentEquals(bytes.getValue(it.name)) }) { "Rollback damaged source photos" }
            check(pending.invoke(screen) == true) { "Partial snapshot lost its retry marker" }
            check(!EdicaoFotosLocais.foiEditada(context, target.name, 1)) { "Failed snapshot was marked edited" }
            check(target.listFiles().orEmpty().none { it.extension == "pdf" }) { "Failed snapshot published a PDF" }
            val edited = AddPhotoInTreatmentActivity::class.java.getDeclaredField("houveEdicao").apply { isAccessible = true }
            check(!edited.getBoolean(screen))
            return "Remote snapshot copies all generated cached photos with identical bytes. Conflict rolls back only new copies, preserves pre-existing/source bytes, keeps retry marker, publishes no PDF or edit marker. No SMB used."
        } finally {
            activity?.let { screen ->
                AddPhotoInTreatmentActivity::class.java.getDeclaredMethod("marcarMaterializacao", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(screen, false)
                runner.runOnMainSync { screen.finish() }
            }
            config.pastaBaseCustom = oldRoot
            check(root.parentFile.canonicalFile == context.filesDir.canonicalFile && root.name == "snapshot-materialization-$nonce")
            check(root.deleteRecursively())
            check(cache.parentFile.canonicalFile == context.cacheDir.canonicalFile && cache.name == "snapshot-source-$nonce")
            check(cache.deleteRecursively())
        }
    }
}
