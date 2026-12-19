package com.aaouanouk.luxlockm308

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var meterBridge: LightMeterBridge

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            meterBridge.startCameraInternal()
        } else {
            runOnUiThread {
                webView.evaluateJavascript("if(window.onNativeCamError) window.onNativeCamError('Permission caméra refusée');", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }

        setContentView(webView)

        meterBridge = LightMeterBridge(this, webView) {
            checkAndStartCamera()
        }
        webView.addJavascriptInterface(meterBridge, "AndroidLuxLock")

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun checkAndStartCamera() {
        when {
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> {
                meterBridge.startCameraInternal()
            }
            else -> {
                requestPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        meterBridge.stopCameraInternal()
    }

    override fun onDestroy() {
        meterBridge.stopCameraInternal()
        super.onDestroy()
    }
}
