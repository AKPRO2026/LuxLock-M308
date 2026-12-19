package com.aaouanouk.luxlockm308

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Base64
import android.util.Size
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

class LightMeterBridge(
    private val activity: AppCompatActivity,
    private val webView: WebView,
    private val onRequestStart: () -> Unit
) {
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var isRunning = false
    @Volatile private var angleMode = "SPOT"
    private var lastFramePushMs = 0L

    @JavascriptInterface
    fun startCamera() {
        activity.runOnUiThread {
            onRequestStart()
        }
    }

    @JavascriptInterface
    fun stopCamera() {
        activity.runOnUiThread {
            stopCameraInternal()
        }
    }

    @JavascriptInterface
    fun setAngleMode(mode: String) {
        angleMode = if (mode == "WIDE") "WIDE" else "SPOT"
    }

    fun startCameraInternal() {
        if (isRunning) return
        val cameraProviderFuture = ProcessCameraProvider.getInstance(activity)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                val imageAnalyzer = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                imageAnalyzer.setAnalyzer(cameraExecutor) { imageProxy ->
                    processImageProxy(imageProxy)
                }

                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(activity, cameraSelector, imageAnalyzer)
                isRunning = true

                activity.runOnUiThread {
                    webView.evaluateJavascript("if(window.onNativeCamStarted) window.onNativeCamStarted();", null)
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    val msg = (e.message ?: "Erreur CameraX").replace("'", "")
                    webView.evaluateJavascript("if(window.onNativeCamError) window.onNativeCamError('$msg');", null)
                }
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    fun stopCameraInternal() {
        isRunning = false
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {}
        activity.runOnUiThread {
            webView.evaluateJavascript("if(window.onNativeCamStopped) window.onNativeCamStopped();", null)
        }
    }

    private fun processImageProxy(image: ImageProxy) {
        try {
            if (!isRunning) {
                image.close()
                return
            }

            val yPlane = image.planes[0]
            val yBuffer = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            val width = image.width
            val height = image.height

            val startX: Int
            val endX: Int
            val startY: Int
            val endY: Int

            if (angleMode == "SPOT") {
                startX = (width * 0.40).toInt()
                endX = (width * 0.60).toInt()
                startY = (height * 0.40).toInt()
                endY = (height * 0.60).toInt()
            } else {
                startX = 0
                endX = width
                startY = 0
                endY = height
            }

            var sumLuma = 0L
            var count = 0L
            for (y in startY until endY step 2) {
                val rowOffset = y * yRowStride
                for (x in startX until endX step 2) {
                    val idx = rowOffset + x * yPixelStride
                    if (idx < yBuffer.limit()) {
                        val luma = yBuffer.get(idx).toInt() and 0xFF
                        sumLuma += luma
                        count++
                    }
                }
            }

            val avgLuma = max(1.0, sumLuma.toDouble() / max(1L, count).toDouble())
            val log2Luma = ln(avgLuma) / ln(2.0)
            val rawEv100 = ((3.0 + (log2Luma / 8.0) * 12.5) * 10.0).roundToInt() / 10.0

            val now = System.currentTimeMillis()
            var base64Preview = ""
            if (now - lastFramePushMs >= 110L) {
                lastFramePushMs = now
                base64Preview = yuvToRotatedJpegBase64(image)
            }

            activity.runOnUiThread {
                if (isRunning) {
                    if (base64Preview.isNotEmpty()) {
                        webView.evaluateJavascript(
                            "if(window.onNativeCamFrame) window.onNativeCamFrame($rawEv100, 'data:image/jpeg;base64,$base64Preview');",
                            null
                        )
                    } else {
                        webView.evaluateJavascript(
                            "if(window.onNativeCamFrame) window.onNativeCamFrame($rawEv100, null);",
                            null
                        )
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun yuvToRotatedJpegBase64(image: ImageProxy): String {
        return try {
            val yBuffer = image.planes[0].buffer
            val uBuffer = image.planes[1].buffer
            val vBuffer = image.planes[2].buffer

            val ySize = yBuffer.remaining()
            val uSize = uBuffer.remaining()
            val vSize = vBuffer.remaining()

            val nv21 = ByteArray(ySize + uSize + vSize)
            yBuffer.get(nv21, 0, ySize)
            vBuffer.get(nv21, ySize, vSize)
            uBuffer.get(nv21, ySize + vSize, uSize)

            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 55, out)
            val jpegBytes = out.toByteArray()

            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            val rotation = image.imageInfo.rotationDegrees.toFloat()
            val rotatedBmp = if (rotation != 0f && bmp != null) {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            } else {
                bmp
            }

            val finalOut = ByteArrayOutputStream()
            rotatedBmp?.compress(Bitmap.CompressFormat.JPEG, 55, finalOut)
            Base64.encodeToString(finalOut.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }
}
