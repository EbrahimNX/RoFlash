package com.ebrahim.roflash

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import java.io.File

// Invisible screen that records the spoken answer while the popup stays on top.
// An activity that is really on screen is the one place Android reliably allows the microphone.
class VoiceActivity : Activity() {
    private var rec: MediaRecorder? = null
    private var file: File? = null
    private var done = false
    private val h = Handler(Looper.getMainLooper())

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == "com.ebrahim.roflash.VOICE_STOP") finishRec(0) else finishRec(1)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val f = IntentFilter("com.ebrahim.roflash.VOICE_STOP")
        f.addAction("com.ebrahim.roflash.VOICE_CANCEL")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(rx, f)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) start() else fail("perm")
    }

    private fun start() {
        try {
            val f = File(cacheDir, "voice_answer.aac")
            val r = MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16000)
            r.setAudioEncodingBitRate(48000)
            r.setAudioChannels(1)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            rec = r; file = f
            sendBroadcast(Intent("com.ebrahim.roflash.VOICE_STARTED").setPackage(packageName))
            h.postDelayed({ finishRec(0) }, 60000)
        } catch (e: Exception) { fail(e.message ?: "could not record") }
    }

    private fun fail(msg: String) {
        if (done) return
        done = true
        sendBroadcast(Intent("com.ebrahim.roflash.VOICE_DONE").setPackage(packageName).putExtra("err", msg))
        finish()
    }

    // mode 0 = stop and send, 1 = cancel quietly (the popup already knows)
    private fun finishRec(mode: Int) {
        if (done) return
        done = true
        h.removeCallbacksAndMessages(null)
        val r = rec; rec = null
        var ok = mode == 0
        try { r?.stop() } catch (_: Exception) { ok = false }
        try { r?.release() } catch (_: Exception) {}
        if (mode == 0) {
            val i = Intent("com.ebrahim.roflash.VOICE_DONE").setPackage(packageName)
            val f = file
            if (ok && f != null) i.putExtra("path", f.absolutePath) else i.putExtra("err", "too short")
            sendBroadcast(i)
        }
        finish()
    }

    @Deprecated("old api")
    override fun onBackPressed() {
        if (!done) {
            done = true
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            rec = null
            sendBroadcast(Intent("com.ebrahim.roflash.VOICE_DONE").setPackage(packageName).putExtra("err", "cancelled"))
        }
        finish()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        try { unregisterReceiver(rx) } catch (_: Exception) {}
        try { rec?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
