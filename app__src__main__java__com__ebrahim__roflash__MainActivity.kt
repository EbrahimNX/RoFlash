package com.ebrahim.roflash

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var wv: WebView
    private var cb: ValueCallback<Array<Uri>>? = null
    private var pending = ""
    private var rec: MediaRecorder? = null
    private var recFile: File? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendSpeak: (() -> Unit)? = null

    companion object { @Volatile var visible = false }
    override fun onResume() {
        super.onResume(); visible = true
        if (::wv.isInitialized) wv.evaluateJavascript("typeof mergeResults=='function'&&mergeResults()", null)
    }
    override fun onPause() {
        visible = false
        if (::wv.isInitialized) wv.evaluateJavascript("typeof hush=='function'&&hush()", null)
        micQuiet(); try { tts?.stop() } catch (_: Exception) {}
        super.onPause()
    }

    override fun onDestroy() {
        micQuiet(); try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun talkEnded() {
        runOnUiThread { wv.evaluateJavascript("typeof ttsDone=='function'&&ttsDone()", null) }
    }

    // speaks a list of (language, text) pieces one after another, "ro" or "en"
    private fun say(parts: List<Pair<String, String>>, rate: Float, pitch: Float) {
        runOnUiThread {
            if (tts == null) {
                pendSpeak = { play(parts, rate, pitch) }
                tts = TextToSpeech(applicationContext) { st ->
                    runOnUiThread {
                        if (st == TextToSpeech.SUCCESS) {
                            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {}
                                override fun onDone(utteranceId: String?) { if (utteranceId == "end") talkEnded() }
                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) { talkEnded() }
                            })
                            ttsReady = true
                            pendSpeak?.invoke()
                        } else talkEnded()
                        pendSpeak = null
                    }
                }
            } else if (ttsReady) play(parts, rate, pitch)
            else pendSpeak = { play(parts, rate, pitch) }
        }
    }

    private fun play(parts: List<Pair<String, String>>, rate: Float, pitch: Float) {
        val t = tts ?: return
        t.stop()
        t.setSpeechRate(rate)
        t.setPitch(pitch)
        var warned = false
        var mode = TextToSpeech.QUEUE_FLUSH
        val english = Locale.US
        val romanian = Locale("ro", "RO")
        for (i in parts.indices) {
            val lang = parts[i].first
            var voice = romanian
            if (lang == "en") voice = english
            val result = t.setLanguage(voice)
            var id = "p" + i
            if (i == parts.size - 1) id = "end"
            if (result >= 0) {
                t.speak(parts[i].second, mode, null, id)
                mode = TextToSpeech.QUEUE_ADD
            } else if (lang != "en" && !warned) {
                warned = true
                wv.evaluateJavascript("toast('Romanian voice is not installed. Add it in your phone text-to-speech settings.',4500)", null)
            }
        }
    }

    private fun micQuiet() {
        val r = rec; rec = null
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 9) {
            val ok = res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED
            wv.evaluateJavascript("micPerm($ok)", null)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        paintBars("#2547E8")
        if (android.os.Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        wv = WebView(this); wv.setBackgroundColor(android.graphics.Color.parseColor("#2547E8")); setContentView(wv)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.mediaPlaybackRequiresUserGesture = false // lets the AI voice play when it arrives
        wv.settings.textZoom = 100           // keep the designed sizes, whatever the phone font size is
        wv.settings.useWideViewPort = true
        wv.settings.loadWithOverviewMode = true
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(w: WebView?, c: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
                cb?.onReceiveValue(null); cb = c
                val i = Intent(Intent.ACTION_GET_CONTENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = if (p?.acceptTypes?.any { it.contains("text") } == true) "text/plain" else "image/*" }
                startActivityForResult(i, 7)
                return true
            }
        }
        wv.addJavascriptInterface(Bridge(), "Android")
        wv.loadUrl("file:///android_asset/index.html")
    }

    private fun paintBars(hex: String) {
        val c = runCatching { android.graphics.Color.parseColor(hex) }.getOrNull() ?: return
        window.statusBarColor = c
        window.navigationBarColor = c
        // dark system icons on light backgrounds, white icons on dark ones
        window.decorView.systemUiVisibility = if (android.graphics.Color.luminance(c) > 0.5f) 0x2010 else 0
    }

    @Deprecated("old api")
    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        if (r == 7) {
            val u = d?.data
            cb?.onReceiveValue(if (c == RESULT_OK && u != null) arrayOf(u) else null)
            cb = null
        } else if (r == 8) {
            val u = d?.data
            if (c == RESULT_OK && u != null) {
                val ok = runCatching { contentResolver.openOutputStream(u)?.use { it.write(pending.toByteArray(Charsets.UTF_8)) } }.isSuccess
                wv.evaluateJavascript(if (ok) "toast('Saved')" else "toast('Could not save the file')", null)
            }
        } else super.onActivityResult(r, c, d)
    }

    @Deprecated("old api")
    override fun onBackPressed() {
        wv.evaluateJavascript("back()") { if (it != "true") finish() }
    }

    inner class Bridge {
        @JavascriptInterface fun bars(hex: String) { runOnUiThread { paintBars(hex) } }
        @JavascriptInterface fun exportTxt(name: String, text: String) {
            pending = text
            runOnUiThread {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"; putExtra(Intent.EXTRA_TITLE, name)
                }, 8)
            }
        }
        @JavascriptInterface fun batteryOk() =
            getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        @JavascriptInterface fun askBattery() {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        @JavascriptInterface fun ai(id: String, url: String, key: String, body: String) {
            Thread {
                var status: Int
                var text: String
                try {
                    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 60000
                    c.setRequestProperty("x-goog-api-key", key)
                    if (body.isNotEmpty()) {
                        c.requestMethod = "POST"; c.doOutput = true
                        c.setRequestProperty("Content-Type", "application/json")
                        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                    status = c.responseCode
                    val st = if (status < 400) c.inputStream else c.errorStream
                    text = st?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (e: Exception) { status = -1; text = e.message ?: "network error" }
                val js = "aiDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(text) + ")"
                runOnUiThread { wv.evaluateJavascript(js, null) }
            }.start()
        }
        @JavascriptInterface fun qaStatus(): String {
            val n = runCatching { org.json.JSONArray(java.io.File(filesDir, "qa_queue.json").readText()).length() }.getOrDefault(0)
            val e = getSharedPreferences("p", 0).getString("qa_err", "") ?: ""
            return JSONObject().put("n", n).put("err", e).toString()
        }
        @JavascriptInterface fun qaTake(n: Int): String = QaPopup(applicationContext).take(n)
        @JavascriptInterface fun qaEnsure() { QaPopup(applicationContext).prefill(true) }
        @JavascriptInterface fun qaRefill() { QaPopup(applicationContext).refillNow() }
        @JavascriptInterface fun qaTest() { sendBroadcast(Intent("com.ebrahim.roflash.TEST").setPackage(packageName)) }
        @JavascriptInterface fun pullResults(): String {
            val f = java.io.File(filesDir, "qa_results.json")
            if (!f.exists()) return "[]"
            val t = runCatching { f.readText() }.getOrDefault("[]")
            f.delete()
            return t
        }
        @JavascriptInterface fun micStart(): String {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9) }
                return "perm"
            }
            return try {
                micQuiet()
                val f = File(cacheDir, "answer.aac")
                val r = MediaRecorder()
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(16000)
                r.setAudioEncodingBitRate(48000)
                r.setAudioChannels(1)
                r.setOutputFile(f.absolutePath)
                r.prepare(); r.start()
                rec = r; recFile = f
                "ok"
            } catch (e: Exception) { rec = null; "err:" + (e.message ?: "") }
        }
        @JavascriptInterface fun micStop(): String {
            val r = rec ?: return ""
            rec = null
            return try {
                r.stop(); r.release()
                val b = recFile?.readBytes() ?: ByteArray(0)
                if (b.size < 800) "" else android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
            } catch (e: Exception) { try { r.release() } catch (_: Exception) {}; "" }
        }
        @JavascriptInterface fun micCancel() { micQuiet() }
        @JavascriptInterface fun speak(text: String) { say(listOf("ro" to text), 1f, 1f) }
        @JavascriptInterface fun speakParts(json: String, rate: Float, pitch: Float) {
            val parts = runCatching {
                val a = org.json.JSONArray(json)
                (0 until a.length()).map { i -> a.getJSONObject(i).let { it.getString("l") to it.getString("t") } }
            }.getOrDefault(emptyList())
            if (parts.isNotEmpty()) say(parts, rate, pitch)
        }
        @JavascriptInterface fun stopSpeak() { runOnUiThread { try { tts?.stop() } catch (_: Exception) {} } }
        @JavascriptInterface fun canOverlay() = Settings.canDrawOverlays(this@MainActivity)
        @JavascriptInterface fun askOverlay() {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        @JavascriptInterface fun apps(): String {
            val pm = packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val arr = org.json.JSONArray()
            pm.queryIntentActivities(i, 0).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .distinctBy { it.first }.filter { it.first != packageName }.sortedBy { it.second.lowercase() }
                .forEach { arr.put(JSONObject().put("p", it.first).put("n", it.second)) }
            return arr.toString()
        }
        @JavascriptInterface fun hasUsage(): Boolean {
            val ao = getSystemService(android.app.AppOpsManager::class.java)
            return ao.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
        }
        @JavascriptInterface fun askUsage() { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        @JavascriptInterface fun load(): String {
            for (n in listOf("data.json", "data.bak")) {
                val f = java.io.File(filesDir, n)
                if (f.exists()) {
                    val t = runCatching { f.readText() }.getOrDefault("")
                    if (t.startsWith("{")) return t
                }
            }
            return ""
        }
        @JavascriptInterface fun save(full: String, lite: String) {
            val f = java.io.File(filesDir, "data.json")
            val tmp = java.io.File(filesDir, "data.tmp")
            runCatching {
                tmp.writeText(full)
                if (f.exists()) f.copyTo(java.io.File(filesDir, "data.bak"), overwrite = true)
                tmp.renameTo(f)
            }
            getSharedPreferences("p", 0).edit().putString("data", lite).commit()
            val on = JSONObject(lite).optJSONObject("cfg")?.optBoolean("on") ?: false
            val i = Intent(this@MainActivity, OverlayService::class.java)
            if (on && Settings.canDrawOverlays(this@MainActivity)) startForegroundService(i) else stopService(i)
        }
    }
}
