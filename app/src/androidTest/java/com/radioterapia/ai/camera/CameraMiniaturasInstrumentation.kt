package com.radioterapia.ai.camera

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.radioterapia.ai.R
import com.radioterapia.ai.AppConfig
import com.radioterapia.ai.MainActivity
import com.radioterapia.ai.SimulationHomeActivity
import com.radioterapia.ai.session.SessionManager
import com.radioterapia.ai.sync.SyncConfig
import com.radioterapia.ai.session.SessionManager.Category
import com.radioterapia.ai.session.SessionManager.FotoCategorizada
import com.radioterapia.ai.ui.ThumbAdapter
import java.io.File
import java.util.Locale

/** Measures production camera views and dispatches touches using synthetic photos only. */
class CameraMiniaturasInstrumentation : Instrumentation() {
    private var cameraFlow = false
    private var editFlow = false
    private var galleryFlow = false
    private var safFlow = false
    private var finalizationFailureFlow = false
    private var remoteSnapshotFlow = false
    private var historyFlow = false
    private var fractionsFlow = false
    private var historyPerformanceFlow = false
    private var retiredMicrophoneFlow = false
    private var remoteDestinationsFlow = false
    private var androidPrintFlow = false
    private var argumentos: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        cameraFlow = arguments?.getString("cameraFlow") == "true"
        editFlow = arguments?.getString("editFlow") == "true"
        galleryFlow = arguments?.getString("galleryFlow") == "true"
        safFlow = arguments?.getString("safFlow") == "true"
        finalizationFailureFlow = arguments?.getString("finalizationFailureFlow") == "true"
        remoteSnapshotFlow = arguments?.getString("remoteSnapshotFlow") == "true"
        historyFlow = arguments?.getString("historyFlow") == "true"
        fractionsFlow = arguments?.getString("fractionsFlow") == "true"
        historyPerformanceFlow = arguments?.getString("historyPerformanceFlow") == "true"
        retiredMicrophoneFlow = arguments?.getString("retiredMicrophoneFlow") == "true"
        remoteDestinationsFlow = arguments?.getString("remoteDestinationsFlow") == "true"
        androidPrintFlow = arguments?.getString("androidPrintFlow") == "true"
        argumentos = arguments
        start()
    }

    override fun onStart() {
        val result = Bundle().apply { putInt("sdk", Build.VERSION.SDK_INT) }
        if (argumentos?.getString("previaProtocoloFlow") == "true") {
            val code = try {
                result.putString("previa_protocolo_flow",
                    com.radioterapia.ai.pdf.PreviaProtocoloInstrumentation(this).run(argumentos))
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        if (androidPrintFlow) {
            val code = try {
                result.putString("android_print_flow",
                    com.radioterapia.ai.print.ImpressaoAndroidInstrumentation(this).run())
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        if (remoteDestinationsFlow) {
            val code = try {
                result.putString("remote_destinations_flow",
                    com.radioterapia.ai.sync.DestinosServidorRealInstrumentation(this).run(argumentos))
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        if (retiredMicrophoneFlow) {
            val code = try {
                result.putString("retired_microphone_flow", RetiradaMicrofoneInstrumentation(this).run())
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        if (historyPerformanceFlow) {
            val code = try {
                result.putString("history_performance_flow", HistoricoPerformanceInstrumentation(this).run())
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        // This opt-in path resolves view ids from the installed app. It can
        // therefore run against the previous APK as a negative control too.
        if (fractionsFlow) {
            val code = try {
                result.putString("fractions_flow", EdicaoFracoesInstrumentation(this).run())
                Activity.RESULT_OK
            } catch (error: Throwable) {
                result.putString("error", Log.getStackTraceString(error))
                Activity.RESULT_CANCELED
            }
            finish(code, result)
            return
        }
        val photo = File.createTempFile("camera-layout-", ".png", targetContext.cacheDir)
        val code = try {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.GRAY)
            photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            var failure: Throwable? = null
            var cases = 0
            runOnMainSync {
                try {
                    for ((width, height) in listOf(360 to 740, 740 to 360, 800 to 1280, 1280 to 800)) {
                        for (fontScale in listOf(1f, 2f)) {
                            verifyLayout(width, height, fontScale, photo)
                            cases++
                        }
                    }
                    verifyLegacyOverlap(photo)
                } catch (error: Throwable) {
                    failure = error
                }
            }
            failure?.let { throw it }
            result.putInt("layout_cases", cases)
            result.putString("miniaturas", "Full thumbnail visibility and touch delivery, category access, empty strip, hint and legacy negative control verified")
            if (cameraFlow) result.putString("camera_flow", verifyCameraFlow(photo))
            if (editFlow) result.putString("edit_flow", EdicaoFotosConcluidasRegression(this).run())
            if (safFlow) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    result.putString("saf_flow", EdicaoFotosConcluidasRegression(this, useSaf = true).run())
                } else error("safFlow requires Android 8 or later")
            }
            if (galleryFlow) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    result.putString("gallery_flow", GaleriaFotosInstrumentation.verificar(targetContext))
                } else error("galleryFlow requires Android 10 or later")
            }
            if (finalizationFailureFlow) {
                result.putString("finalization_failure_flow", FinalizacaoFalhaInstrumentation.verificar(this))
            }
            if (remoteSnapshotFlow) {
                result.putString("remote_snapshot_flow", SnapshotRemotoInstrumentation.verificar(this))
            }
            if (historyFlow) {
                result.putString("history_flow", HistoricoDuplicadosInstrumentation.verificar(this))
            }
            Activity.RESULT_OK
        } catch (error: Throwable) {
            result.putString("error", Log.getStackTraceString(error))
            Activity.RESULT_CANCELED
        } finally {
            photo.delete()
        }
        finish(code, result)
    }

    private fun inflate(width: Int, height: Int, fontScale: Float): ViewGroup {
        val configuration = Configuration(targetContext.resources.configuration).apply {
            densityDpi = 160
            screenWidthDp = width
            screenHeightDp = height
            smallestScreenWidthDp = minOf(width, height)
            orientation = if (width > height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            this.fontScale = fontScale
            setLocale(Locale("pt", "BR"))
        }
        val themed = ContextThemeWrapper(targetContext.createConfigurationContext(configuration), R.style.Theme_Radioterapia)
        return LayoutInflater.from(themed).inflate(R.layout.activity_main, null) as ViewGroup
    }

    private fun bindPhotos(root: ViewGroup, photo: File): RecyclerView {
        val strip = root.findViewById<RecyclerView>(R.id.recyclerThumbs)
        val entries = mutableListOf(
            FotoCategorizada(photo, Category.FACE, 1),
            FotoCategorizada(photo, Category.POSITIONING, 2)
        )
        strip.layoutManager = LinearLayoutManager(root.context, LinearLayoutManager.HORIZONTAL, false)
        strip.adapter = ThumbAdapter(entries, onClick = {}, onRemover = {})
        strip.visibility = View.VISIBLE
        return strip
    }

    private fun measure(root: ViewGroup, width: Int, height: Int) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
    }

    private fun bounds(root: ViewGroup, view: View): Rect = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    private fun touch(root: ViewGroup, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, x, y, 0)
        try {
            root.dispatchTouchEvent(down)
            root.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun verifyLayout(width: Int, height: Int, fontScale: Float, photo: File) {
        val label = "${width}x$height font=$fontScale"
        val root = inflate(width, height, fontScale)
        val strip = bindPhotos(root, photo)
        val tabs = root.findViewById<ViewGroup>(R.id.tabsCategoria)
        val hint = root.findViewById<View>(R.id.avisoEncaixar)
        hint.visibility = View.VISIBLE
        measure(root, width, height)
        val tabsBounds = bounds(root, tabs)
        val stripBounds = bounds(root, strip)
        val beforeHintChange = geometry(root, strip, tabs, hint)
        check(!Rect.intersects(stripBounds, tabsBounds)) { "$label thumbnail strip overlaps categories" }
        check(bounds(root, hint).bottom <= stripBounds.top) { "$label hint overlaps thumbnails" }
        val first = strip.getChildAt(0) ?: error("$label first thumbnail was not laid out")
        val firstBounds = bounds(root, first)
        val visible = Rect()
        check(first.getGlobalVisibleRect(visible) && visible.height() == first.height && visible.width() == first.width) {
            "$label thumbnail clipped, full=$firstBounds visible=$visible"
        }
        var photoTouches = 0
        first.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) photoTouches++
            false
        }
        touch(root, firstBounds.exactCenterX(), firstBounds.top + firstBounds.height() * 0.8f)
        check(photoTouches == 1) { "$label thumbnail touch intercepted" }
        var categoryTouches = 0
        val category = tabs.getChildAt(0)
        category.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) categoryTouches++
            false
        }
        val categoryBounds = bounds(root, category)
        touch(root, categoryBounds.exactCenterX(), categoryBounds.exactCenterY())
        check(categoryTouches == 1) { "$label category inaccessible" }
        hint.visibility = View.GONE
        measure(root, width, height)
        check(bounds(root, strip) == stripBounds && bounds(root, tabs) == tabsBounds) {
            "$label fading hint moves controls; before=$beforeHintChange after=${geometry(root, strip, tabs, hint)}"
        }
        strip.visibility = View.GONE
        measure(root, width, height)
        check(bounds(root, tabs) == tabsBounds) { "$label empty photo strip moves categories" }
        strip.adapter = null
    }

    private fun geometry(root: ViewGroup, strip: View, tabs: View, hint: View): String {
        val column = strip.parent as View
        val overlay = column.parent as View
        val preview = root.findViewById<View>(R.id.viewFinder).parent as View
        return "strip=${bounds(root, strip)}, tabs=${bounds(root, tabs)}, hint=${bounds(root, hint)}, " +
            "column=${bounds(root, column)} measured=${column.measuredWidth}x${column.measuredHeight}, " +
            "overlay=${bounds(root, overlay)} measured=${overlay.measuredWidth}x${overlay.measuredHeight}, " +
            "preview=${bounds(root, preview)} measured=${preview.measuredWidth}x${preview.measuredHeight}"
    }

    /** Recreates the former bottom-aligned siblings in memory, without changing the app layout. */
    private fun verifyLegacyOverlap(photo: File) {
        val root = inflate(360, 740, 1f)
        val strip = bindPhotos(root, photo)
        val column = strip.parent as ViewGroup
        val preview = root.findViewById<View>(R.id.viewFinder).parent as FrameLayout
        var overlay: View = column
        while (overlay.parent !== preview) overlay = overlay.parent as View
        column.removeView(strip)
        preview.addView(strip, preview.indexOfChild(overlay), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 68, Gravity.BOTTOM
        ).apply { marginStart = 62 })
        measure(root, 360, 740)
        val tabs = root.findViewById<View>(R.id.tabsCategoria)
        check(Rect.intersects(bounds(root, strip), bounds(root, tabs))) { "Legacy negative control did not reproduce overlap" }
        val first = strip.getChildAt(0) ?: error("Legacy thumbnail absent")
        var received = false
        first.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) received = true
            false
        }
        val rect = bounds(root, first)
        touch(root, rect.exactCenterX(), rect.top + rect.height() * 0.8f)
        check(!received) { "Legacy negative control did not reproduce intercepted touch" }
        strip.adapter = null
    }

    /** Only runs in a dedicated secondary Android user with an empty simulation session. */
    private fun verifyCameraFlow(photo: File): String {
        check(Process.myUid() / 100000 >= 10) { "cameraFlow requires a dedicated secondary Android user" }
        val sessionDirectory = File(targetContext.filesDir, "sessao_atual")
        check(sessionDirectory.listFiles().isNullOrEmpty()) { "cameraFlow refuses an existing session" }
        check(!SyncConfig(targetContext).ativo) { "cameraFlow requires synchronization disabled" }
        val session = SessionManager(targetContext)
        check(!session.temRascunho()) { "cameraFlow refuses an existing draft" }
        AppConfig(targetContext).allFilesSolicitado = true
        session.nomePaciente = "Pessoa Exemplo"
        session.prontuario = "DEMO-CAMERA"
        session.dataNascimento = "01/01/1970"
        session.idSimulacao = "camera-hotfix-regression"
        session.marcarInicio()
        session.categoriaAtiva = Category.POSITIONING
        val stored = session.adicionarFoto(photo, Category.POSITIONING)
        val originalBytes = stored.readBytes()
        var activity: Activity? = null
        try {
            activity = startActivitySync(Intent(targetContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(SimulationHomeActivity.EXTRA_NOVA_SIMULACAO, false)
            })
            val screen = activity
            awaitUi("camera and thumbnail") {
                screen.hasWindowFocus() && screen.findViewById<RecyclerView>(R.id.recyclerThumbs).childCount > 0
            }
            val strip = screen.findViewById<RecyclerView>(R.id.recyclerThumbs)
            screenshot("01-camera")
            tapOnScreen(strip.getChildAt(0))
            awaitUi("photo editor") {
                screen.findViewById<View>(R.id.cropPreview).visibility == View.VISIBLE &&
                    screen.findViewById<View>(R.id.btnSalvar).isShown &&
                    screen.findViewById<View>(R.id.btnSalvar).isEnabled
            }
            screenshot("02-editor")
            tapOnScreen(screen.findViewById(R.id.btnSalvar))
            awaitUi("camera after save") {
                screen.findViewById<View>(R.id.cropPreview).visibility == View.GONE &&
                    screen.findViewById<View>(R.id.viewFinder).isShown
            }
            check(stored.isFile && stored.length() > 0 && !originalBytes.contentEquals(stored.readBytes())) {
                "Edited photo was not persisted"
            }
            val decoded = BitmapFactory.decodeFile(stored.absolutePath)
            check(decoded != null) { "Saved photo is not a valid image" }
            decoded.recycle()
            val restored = SessionManager(targetContext)
            check(restored.fotos.size == 1 && restored.fotos.single().arquivo == stored) {
                "Editing changed the session photo identity or count"
            }
            screenshot("03-saved")
            return "Thumbnail opened the real MainActivity editor; Save rewrote a valid image, preserved the session item and returned to the camera"
        } finally {
            activity?.let { screen -> runOnMainSync { screen.finish() } }
            check(session.idSimulacao == "camera-hotfix-regression")
            check(session.limparSessao()) { "Synthetic test session cleanup failed" }
        }
    }

    private fun awaitUi(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15000
        do {
            var ready = false
            runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for $description")
    }

    private fun tapOnScreen(view: View) {
        val position = IntArray(2)
        var x = 0f
        var y = 0f
        runOnMainSync {
            check(view.isShown && view.isEnabled) { "Tap target is unavailable" }
            view.getLocationOnScreen(position)
            x = position[0] + view.width / 2f
            y = position[1] + view.height / 2f
        }
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0)
        try {
            sendPointerSync(down)
            sendPointerSync(up)
            waitForIdleSync()
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun screenshot(name: String) {
        val directory = File(targetContext.filesDir, "camera-hotfix-evidence").apply { mkdirs() }
        val bitmap = uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        try {
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }
}
