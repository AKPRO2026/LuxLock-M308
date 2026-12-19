package com.aaouanouk.luxlockm308

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.ln
import kotlin.math.max

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var webView: WebView
    private lateinit var cameraPreview: PreviewView
    private lateinit var sensorManager: SensorManager
    private var lightSensor: Sensor? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var cameraActive = false
    @Volatile private var meteringMode = "SPOT" // SPOT (5 deg) or REFL (40 deg)
    @Volatile private var latestLux = 250.0
    @Volatile private var latestEv100 = 6.6
    private var lastPushMs = 0L

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                bindCameraX()
            } else {
                sendJs("window.onNativeCameraError && window.onNativeCameraError('Autorisation caméra refusée');")
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraPreview = findViewById(R.id.cameraPreview)
        webView = findViewById(R.id.webView)

        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(LightMeterBridge(this), "AndroidLuxLock")
        webView.loadUrl("file:///android_asset/index.html")

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
    }

    override fun onResume() {
        super.onResume()
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_LIGHT && !cameraActive) {
            val lux = max(0.1, event.values[0].toDouble())
            latestLux = lux
            // EV100 = log2(Lux / 2.5)
            latestEv100 = ln(lux / 2.5) / ln(2.0)
            pushMeterToWeb(lux, latestEv100, "INCIDENT")
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun setMeteringMode(mode: String) {
        meteringMode = mode.uppercase(Locale.US)
    }

    fun enableCameraMeter(mode: String) {
        meteringMode = mode.uppercase(Locale.US)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            bindCameraX()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    fun disableCameraMeter() {
        cameraActive = false
        cameraProvider?.unbindAll()
        cameraPreview.visibility = View.GONE
        sendJs("window.onNativeCameraState && window.onNativeCameraState(false);")
    }

    fun measureNow() {
        pushMeterToWeb(latestLux, latestEv100, if (cameraActive) meteringMode else "INCIDENT", true)
    }

    private fun bindCameraX() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(cameraPreview.surfaceProvider)
                }

                val analyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(cameraExecutor) { image ->
                            analyzeLuminance(image)
                        }
                    }

                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analyzer
                )
                cameraActive = true
                cameraPreview.visibility = View.VISIBLE
                sendJs("window.onNativeCameraState && window.onNativeCameraState(true);")
            } catch (e: Exception) {
                sendJs("window.onNativeCameraError && window.onNativeCameraError('Erreur caméra');")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeLuminance(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height

            // SPOT 5 deg = central 12% box; REFL 40 deg = central 65% box
            val ratio = if (meteringMode == "SPOT") 0.12 else 0.65
            val startX = ((1.0 - ratio) * 0.5 * w).toInt()
            val endX = ((1.0 + ratio) * 0.5 * w).toInt()
            val startY = ((1.0 - ratio) * 0.5 * h).toInt()
            val endY = ((1.0 + ratio) * 0.5 * h).toInt()

            var sum = 0L
            var count = 0L
            for (y in startY until endY step 4) {
                val rowOffset = y * rowStride
                for (x in startX until endX step 4) {
                    val idx = rowOffset + x * pixelStride
                    if (idx < buffer.limit()) {
                        sum += (buffer.get(idx).toInt() and 0xFF)
                        count++
                    }
                }
            }

            if (count > 0) {
                val avgLuma = max(1.0, sum.toDouble() / count.toDouble()) // 1..255
                // Calibrated luminance mapping to EV100 & Lux
                val ev = (ln(avgLuma / 128.0) / ln(2.0)) + 8.5
                val lux = 2.5 * Math.pow(2.0, ev)
                latestEv100 = ev
                latestLux = lux

                val now = System.currentTimeMillis()
                if (now - lastPushMs > 180) {
                    lastPushMs = now
                    pushMeterToWeb(lux, ev, meteringMode)
                }
            }
        } finally {
            image.close()
        }
    }

    private fun pushMeterToWeb(lux: Double, ev100: Double, source: String, locked: Boolean = false) {
        val js = String.format(
            Locale.US,
            "window.onNativeMeterReading && window.onNativeMeterReading(%.2f, %.2f, '%s', %b);",
            lux, ev100, source, locked
        )
        sendJs(js)
    }

    private fun sendJs(script: String) {
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
