package es.neuroos.noxferionradio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var continuousListening = false
    private var isSpeaking = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val REQ_AUDIO = 1001
    private val REQ_LOCATION = 1002
    private val ALLOWED_HOSTS = setOf("neuro-os.es", "www.neuro-os.es", "radio.neuro-os.es")

    private fun isTrustedOrigin(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(rawUrl)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host?.lowercase(Locale.ROOT) in ALLOWED_HOSTS
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tts = TextToSpeech(this, this)

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Cache normal para que los mapas vectoriales MapLibre no se descarguen de cero cada vez
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setGeolocationEnabled(true)
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = 100
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.userAgentString = "${settings.userAgentString} NoxferionRadio/1.6"
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            setInitialScale(0)
            WebView.setWebContentsDebuggingEnabled(false)
            addJavascriptInterface(NativeVoiceBridge(), "NoxferionNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return true
                    val host = uri.host?.lowercase(Locale.ROOT)
                    if (uri.scheme.equals("https", ignoreCase = true) && host in ALLOWED_HOSTS) {
                        return false
                    }
                    // Bloquea navegaciones externas dentro del WebView con puente JS privilegiado
                    if (uri.scheme.equals("https", ignoreCase = true)) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {}
                    }
                    return true
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    // Recuperacion segura si Android mata el renderer WebGL del mapa por RAM
                    mainHandler.post {
                        try { view?.reload() } catch (_: Exception) {}
                    }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    val hasLoc =
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    val allowed = hasLoc && isTrustedOrigin(origin)
                    callback?.invoke(origin, allowed, allowed)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null || !isTrustedOrigin(request.origin?.toString())) {
                        request?.deny()
                        return
                    }
                    val safeResources = request.resources.filter {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                            it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }.toTypedArray()
                    if (safeResources.isNotEmpty()) request.grant(safeResources) else request.deny()
                }
            }
            loadUrl("https://neuro-os.es/coche.html")
        }

        setContentView(webView)
        enableImmersiveFullscreen()
        ensureLocationPermission()
    }

    private fun ensureLocationPermission() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
        }
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveFullscreen()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            var res = tts?.setLanguage(Locale("es", "ES"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                res = tts?.setLanguage(Locale("es"))
            }
            ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
            if (ttsReady) {
                // Priorizar la voz neuronal / de mayor calidad en español (es-ES)
                val bestVoice = tts?.voices
                    ?.filter { it.locale.language == "es" && it.locale.country.equals("ES", ignoreCase = true) }
                    ?.sortedByDescending { it.quality }
                    ?.firstOrNull { !it.name.contains("legacy", ignoreCase = true) }
                    ?: tts?.voices?.firstOrNull { it.locale.language == "es" }
                if (bestVoice != null) tts?.voice = bestVoice
                tts?.setSpeechRate(0.96f)
                tts?.setPitch(1.02f)
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSpeaking = true
                }

                override fun onDone(utteranceId: String?) {
                    isSpeaking = false
                    if (continuousListening) {
                        mainHandler.postDelayed({ beginRecognizer() }, 300)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isSpeaking = false
                    if (continuousListening) {
                        mainHandler.postDelayed({ beginRecognizer() }, 350)
                    }
                }
            })
        }
    }

    private fun ensureAudioPermission(): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        }
        return granted
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (continuousListening) beginRecognizer()
        } else if (requestCode == REQ_AUDIO) {
            notifyJs("onNativeVoiceState", "denied")
        } else if (requestCode == REQ_LOCATION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            webView.reload()
        }
    }

    private fun resetRecognizer() {
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun beginRecognizer() {
        mainHandler.post {
            if (!continuousListening || isSpeaking) return@post
            if (speechRecognizer == null) {
                try {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                        setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) {
                                notifyJs("onNativeVoiceState", "listening")
                            }
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() {}
                            override fun onPartialResults(partialResults: Bundle?) {
                                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                val txt = list?.firstOrNull()
                                if (!txt.isNullOrBlank()) notifyJs("onNativeVoicePartial", txt)
                            }
                            override fun onEvent(eventType: Int, params: Bundle?) {}
                            override fun onError(error: Int) {
                                if (!continuousListening || isSpeaking) return
                                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                    error == SpeechRecognizer.ERROR_CLIENT) {
                                    resetRecognizer()
                                    mainHandler.postDelayed({ beginRecognizer() }, 700)
                                } else {
                                    mainHandler.postDelayed({ beginRecognizer() }, 400)
                                }
                            }
                            override fun onResults(results: Bundle?) {
                                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                val txt = list?.firstOrNull()
                                if (!txt.isNullOrBlank()) notifyJs("onNativeVoiceResult", txt)
                                if (continuousListening && !isSpeaking) {
                                    mainHandler.postDelayed({ beginRecognizer() }, 350)
                                }
                            }
                        })
                    }
                } catch (_: Exception) {
                    notifyJs("onNativeVoiceState", "unavailable")
                    return@post
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            try {
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                resetRecognizer()
                if (continuousListening) mainHandler.postDelayed({ beginRecognizer() }, 700)
            }
        }
    }

    private fun stopRecognizer() {
        mainHandler.post {
            continuousListening = false
            try { speechRecognizer?.stopListening() } catch (_: Exception) {}
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            notifyJs("onNativeVoiceState", "stopped")
        }
    }

    private fun notifyJs(fnName: String, value: String) {
        val safe = JSONObject.quote(value)
        mainHandler.post {
            webView.evaluateJavascript("if (window.$fnName) window.$fnName($safe);", null)
        }
    }

    inner class NativeVoiceBridge {
        @JavascriptInterface
        fun startListening() {
            continuousListening = true
            mainHandler.post {
                if (ensureAudioPermission()) beginRecognizer()
            }
        }

        @JavascriptInterface
        fun stopListening() {
            stopRecognizer()
        }

        @JavascriptInterface
        fun speak(text: String) {
            if (!ttsReady || text.isBlank()) return
            mainHandler.post {
                isSpeaking = true
                try { speechRecognizer?.stopListening() } catch (_: Exception) {}
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nox_${System.currentTimeMillis()}")
            }
        }
    }

    override fun onDestroy() {
        continuousListening = false
        mainHandler.removeCallbacksAndMessages(null)
        resetRecognizer()
        try { tts?.setOnUtteranceProgressListener(null) } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("NoxferionNative")
            webView.loadUrl("about:blank")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
