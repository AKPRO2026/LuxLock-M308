package com.aaouanouk.luxlockm308

import android.webkit.JavascriptInterface

class LightMeterBridge(private val activity: MainActivity) {

    @JavascriptInterface
    fun startCameraMeter(mode: String) {
        activity.runOnUiThread {
            activity.enableCameraMeter(mode)
        }
    }

    @JavascriptInterface
    fun stopCameraMeter() {
        activity.runOnUiThread {
            activity.disableCameraMeter()
        }
    }

    @JavascriptInterface
    fun setMeterMode(mode: String) {
        activity.setMeteringMode(mode)
    }

    @JavascriptInterface
    fun triggerSingleMeasure() {
        activity.runOnUiThread {
            activity.measureNow()
        }
    }
}
