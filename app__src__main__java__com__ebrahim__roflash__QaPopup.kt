package com.ebrahim.roflash

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.random.Random

class QaPopup(private val ctx: Context) {
    companion object {
        private val lock = Any()
        private val refilling = AtomicBoolean(false)
        private const val TARGET = 8
    }

    private class Q(val q: String, val en: String, val words: List<String>)

    private class MaxScroll(c: Context, val maxH: Int) : ScrollView(c) {
        override fun onMeasure(w: Int, h: Int) {
            super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }
    }

    private val INK = 0xFF1E1B3A.toInt()
    private val MUTED = 0xFF6B6890.toInt()
    private val VIOLET = 0xFF4B3FD6.toInt()
    private val FILL = 0xFF6C5CE7.toInt()
    private val GREEN = 0xFF14976F.toInt()
    private val CORAL = 0xFFD92D50.toInt()

    private val h = Handler(Looper.getMainLooper())
    private val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
    private val d: Float = ctx.resources.displayMetrics.density
    private val sw: Int get() = ctx.resources.displayMetrics.widthPixels
    private val sh: Int get() = ctx.resources.displayMetrics.heightPixels
    private val tf: Typeface? = runCatching { Typeface.createFromAsset(ctx.assets, "fonts/ma.ttf") }.getOrNull()

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeak: String? = null
    private var cur: View? = null
    private var anim: ValueAnimator? = null
    @Volatile private var lastErr = ""
    private var lastPrefill = 0L

    var active = false
        private set

    // session
    private var q: Q? = null
    private var hintOn = false
    private var sending = false
    private var showAns = false
    private var typed = ""
    private var sendId = 0
    private var lastFb: JSONObject? = null
    private var lastType = ""
    private var lastA = ""
    private var lastOk = false
    private var lastDk = false
    private var lesson: JSONObject? = null
    private var lessonBusy = false
    private var recorded = false
    private var edit: EditText? = null
    private var fbBox: LinearLayout? = null
    private var sendB: TextView? = null
    private var bubbleSub: TextView? = null
    // word selection
    private var selView: TextView? = null
    private var selA = -1
    private var selB = -1
    private var selText = ""
    private var selCtx = ""
    private var xpBox: LinearLayout? = null
    private var xpSel: TextView? = null
    private var xpRes: TextView? = null
    // voice answer
    private var recording = false
    private var recStarted = false
    private var lastVoice = false
    private var micB: TextView? = null
    private var voiceRx: BroadcastReceiver? = null

    private fun dp(v: Int) = (v * d).toInt()

    // ---------------------------------------------------------------- data
    private fun data(): JSONObject = runCatching { JSONObject(File(ctx.filesDir, "data.json").readText()) }.getOrElse { JSONObject() }
    private fun cfg(): JSONObject = data().optJSONObject("cfg") ?: JSONObject()
    private fun strs(a: JSONArray?): List<String> =
        if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    private fun qFile() = File(ctx.filesDir, "qa_queue.json")
    private fun hFile() = File(ctx.filesDir, "qa_hist.json")
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun readQ(): MutableList<Q> {
        val out = ArrayList<Q>()
        runCatching {
            val a = JSONArray(qFile().readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Q(o.getString("q"), o.optString("en"), strs(o.optJSONArray("words"))))
            }
        }
        return out
    }

    private fun writeQ(l: List<Q>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("q", it.q).put("en", it.en).put("words", JSONArray(it.words))) }
        runCatching { qFile().writeText(a.toString()) }
    }

    private fun readHist(): MutableList<String> {
        val out = ArrayList<String>()
        runCatching { val a = JSONArray(hFile().readText()); for (i in 0 until a.length()) out.add(a.getString(i)) }
        return out
    }

    private fun addHist(qs: List<String>) {
        synchronized(lock) {
            val l = readHist(); l.addAll(qs)
            runCatching { hFile().writeText(JSONArray(l.takeLast(80)).toString()) }
        }
    }

    private fun pickWords(n: Int): List<Pair<String, String>> {
        val dd = data()
        val cols = dd.optJSONArray("cols") ?: return emptyList()
        val mw = HashSet<String>()
        dd.optJSONArray("mist")?.let { m ->
            for (i in 0 until m.length()) strs(m.optJSONObject(i)?.optJSONArray("words")).forEach { mw.add(it.lowercase()) }
        }
        val pool = ArrayList<Triple<String, String, Int>>()
        for (i in 0 until cols.length()) {
            val col = cols.getJSONObject(i)
            if (!col.optBoolean("ps", true)) continue
            val cs = col.optJSONArray("cards") ?: continue
            for (j in 0 until cs.length()) {
                val k = cs.getJSONObject(j)
                val ro = k.optString("ro")
                if (ro.isBlank()) continue
                val w = (when (k.optString("r")) { "h" -> 8; "e" -> 1; else -> 3 }) + (if (mw.contains(ro.lowercase())) 5 else 0)
                pool.add(Triple(ro, k.optString("en"), w))
            }
        }
        val out = ArrayList<Pair<String, String>>()
        while (out.size < n && pool.isNotEmpty()) {
            var r = Random.nextInt(pool.sumOf { it.third })
            var idx = 0
            while (idx < pool.size - 1) { r -= pool[idx].third; if (r < 0) break; idx++ }
            val t = pool.removeAt(idx)
            out.add(t.first to t.second)
        }
        return out
    }

    // ---------------------------------------------------------------- AI
    private fun post(url: String, key: String, body: String): Pair<Int, String> = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000
        c.setRequestProperty("x-goog-api-key", key)
        c.setRequestProperty("Content-Type", "application/json")
        c.requestMethod = "POST"; c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val st = c.responseCode
        val s = (if (st < 400) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        st to s
    } catch (e: Exception) { -1 to (e.message ?: "") }

    private fun errMsg(st: Int, tx: String): String =
        if (st == -1) "No internet connection" else runCatching { JSONObject(tx).getJSONObject("error").getString("message") }.getOrDefault("AI error $st")

    // thinking is kept as low as each model allows: minimal -> low -> budget 0 -> default (remembered per model)
    private fun gemini(prompt: String, temp: Double, audio: String? = null): JSONObject? {
        lastErr = ""
        val c = cfg()
        val key = c.optString("key"); val model = c.optString("model")
        if (key.isBlank() || model.isBlank()) { lastErr = "No Gemini key or model chosen in Preferences"; return null }
        val models = arrayListOf(model)
        val bad = Regex("image|tts|live|audio|exp|embed|thinking", RegexOption.IGNORE_CASE)
        c.optJSONArray("models")?.let { ms ->
            for (i in 0 until ms.length()) {
                val n = ms.optJSONObject(i)?.optString("n") ?: continue
                if (n != model && n.contains("flash", true) && !bad.containsMatchIn(n) && models.size < 3) models.add(n)
            }
        }
        val prefs = ctx.getSharedPreferences("p", 0)
        for (m in models) {
            val kk = "tk_" + m.hashCode()
            var a = 0
            while (a < 2) {
                a++
                val tk = prefs.getInt(kk, 0)
                val gc = JSONObject().put("responseMimeType", "application/json").put("temperature", temp)
                when (tk) {
                    0 -> gc.put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                    1 -> gc.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                    2 -> gc.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
                val parts = JSONArray()
                if (audio != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/aac").put("data", audio)))
                parts.put(JSONObject().put("text", prompt))
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    .put("generationConfig", gc)
                val (st, tx) = post("https://generativelanguage.googleapis.com/v1beta/$m:generateContent", key, body.toString())
                if (st == 200) {
                    val txt = runCatching {
                        val p = JSONObject(tx).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                        (0 until p.length()).joinToString("") { p.getJSONObject(it).optString("text") }
                    }.getOrDefault("")
                    val o = runCatching { JSONObject(txt) }.getOrNull()
                    if (o == null) lastErr = "Unreadable AI reply"
                    return o
                }
                lastErr = errMsg(st, tx)
                if (st == 400 && tk < 3 && tx.contains("think", true)) { prefs.edit().putInt(kk, tk + 1).apply(); a--; continue }
                if (st == 429 || st >= 500) { if (a < 2) Thread.sleep(1500); continue }
                return null
            }
        }
        return null
    }

    private fun genPrompt(ws: List<Pair<String, String>>, recent: List<String>) = """You are a friendly Romanian tutor for an adult learner (level A2-B1). The learner is studying these words (Romanian = English):
${ws.joinToString("\n") { "- " + it.first + " = " + it.second.ifBlank { "?" } }}
Write 6 varied questions in Romanian that need the learner to answer with full sentences. Each question must naturally lead the learner to use 1 to 3 of the words above in the answer. Never give the word as a blank to fill in. Vary the topic, the style (describe, explain, give an opinion, give directions, short role-play, past or future) and the expected answer length (1 to 3 sentences). Keep the Romanian simple and natural.
${if (recent.isEmpty()) "" else "Do not repeat or closely paraphrase these earlier questions:\n" + recent.joinToString("\n") { "- " + it }}
Return JSON only: {"questions":[{"q":"question in Romanian","en":"short English meaning of the question","words":["Romanian words from the list that the answer should use"]}]}"""

    private fun quickPrompt(x: Q, a: String) = """You are a patient Romanian teacher for an adult English-speaking learner (level A2-B1).
Question (Romanian): ${x.q}
Words the answer should use: ${x.words.joinToString(", ")}
Learner's answer: $a
Decide "type": "good" (answers the question, understandable), "partial" (answers it but with mistakes), "unrelated" (does not answer it) or "dontknow" (says they do not know, or gives no real answer).
Be generous and flexible: any understandable, relevant answer in any style is acceptable even with small mistakes, so "correct" is true for good and partial. Missing diacritics or a tiny typo is not a mistake. Keep every explanation short and in simple English.
Return JSON only: {"type":"good|partial|unrelated|dontknow","score":0-100,"correct":true or false,"qen":"English meaning of the question","corrected":"the learner's answer corrected, keeping their meaning (empty for dontknow or unrelated)","mistakes":[{"wrong":"the exact wrong part","right":"the fixed part","why":"short English reason"}],"used":["target words used correctly"],"missed":["target words used wrongly or not used"]}
At most 3 mistakes."""

    private fun lessonPrompt(x: Q, a: String) = """You are a Romanian teacher for an adult English-speaking learner (level A2-B1).
Question (Romanian): ${x.q}
Words the answer should use: ${x.words.joinToString(", ")}
Learner's answer: $a
Return JSON only: {"model":"one good answer in Romanian that uses the target words","model_en":"English translation of it","variations":[{"ro":"a different short way to answer","en":"English"},{"ro":"a different medium or more formal way","en":"English"},{"ro":"a longer way with more detail","en":"English"}],"tip":"one short tip in English about the key word or structure"}"""

    private fun voicePrompt(x: Q) = """You are a patient Romanian teacher for an adult English-speaking learner (level A2-B1). The attached audio is the learner SPEAKING their answer to this question.
Question (Romanian): ${x.q}
Words the answer should use: ${x.words.joinToString(", ")}
1) Transcribe exactly what the learner said, in Romanian, keeping their mistakes (do not fix them). If you hear no speech at all, set "audible" to false.
2) Judge the content like a teacher. "type": "good" (answers the question, understandable), "partial" (answers it with mistakes), "unrelated" or "dontknow". Be generous: any understandable, relevant answer counts as correct.
3) Judge the speaking only as far as you can really hear it: clarity, stress, rhythm and sounds. Do not invent problems. List at most 3 words that sounded unclear or wrong, each with a short tip. If you cannot tell, say so in the summary.
Keep every explanation short and in simple English.
Return JSON only: {"audible":true or false,"heard":"transcript","type":"good|partial|unrelated|dontknow","score":0-100,"correct":true or false,"qen":"English meaning of the question","corrected":"the transcript corrected, keeping the meaning (empty for dontknow or unrelated)","mistakes":[{"wrong":"the exact wrong part","right":"the fixed part","why":"short English reason"}],"used":["target words used correctly"],"missed":["target words used wrongly or not used"],"speak":{"score":0-100,"summary":"one short sentence in simple English","words":[{"word":"Romanian word","tip":"short tip in English"}]}}
At most 3 mistakes."""

    private fun explainPrompt(sel: String, sent: String) = """An English-speaking learner (level A2-B1) selected this Romanian text: "$sel" from the sentence: "$sent"
Return JSON only: {"en":"English translation of the selected text","why":"one to three simple English sentences: why these words are used here (meaning, grammar form, tense or case) and the base form if useful"}"""

    private fun refill() {
        if (!refilling.compareAndSet(false, true)) return
        Thread {
            var err = ""
            try {
                val ws = pickWords(8)
                if (ws.isEmpty()) err = "Add some words to a collection first"
                else {
                    val j = gemini(genPrompt(ws, readHist().takeLast(25)), 0.8)
                    val arr = j?.optJSONArray("questions")
                    var added = 0
                    if (arr != null) synchronized(lock) {
                        val l = readQ()
                        val seen = HashSet<String>()
                        readHist().forEach { seen.add(norm(it)) }
                        l.forEach { seen.add(norm(it.q)) }
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val qq = o.optString("q")
                            if (qq.isNotBlank() && seen.add(norm(qq))) { l.add(Q(qq, o.optString("en"), strs(o.optJSONArray("words")))); added++ }
                        }
                        writeQ(l.takeLast(20))
                    }
                    if (added == 0) err = if (j == null) lastErr.ifBlank { "No reply from the AI" } else "The AI returned no new questions"
                }
            } catch (e: Exception) { err = e.message ?: "Unexpected error" }
            ctx.getSharedPreferences("p", 0).edit().putString("qa_err", err).apply()
            refilling.set(false)
        }.start()
    }

    fun refillNow() = refill()

    fun prefill(force: Boolean = false) {
        val c = cfg()
        if (c.optString("key").isBlank() || c.optString("model").isBlank()) return
        if (!force && c.optString("pstyle", "qa") != "qa") return
        val now = System.currentTimeMillis()
        if (now - lastPrefill < 30000) return
        lastPrefill = now
        if (synchronized(lock) { readQ().size } < TARGET) refill()
    }

    // used by the in-app Practice screen: takes up to n ready questions as JSON
    fun take(n: Int): String {
        val out = JSONArray()
        val taken = ArrayList<String>()
        synchronized(lock) {
            val l = readQ()
            var k = 0
            while (k < n && l.isNotEmpty()) {
                val x = l.removeAt(0)
                out.put(JSONObject().put("q", x.q).put("en", x.en).put("words", JSONArray(x.words)))
                taken.add(x.q); k++
            }
            writeQ(l)
            if (l.size < TARGET) refill()
        }
        if (taken.isNotEmpty()) addHist(taken)
        return out.toString()
    }

    private fun record(x: Q, r: JSONObject, a: String, ok: Boolean, t: String, dk: Boolean) {
        runCatching {
            val f = File(ctx.filesDir, "qa_results.json")
            val arr = runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray())
            arr.put(JSONObject().put("t", System.currentTimeMillis()).put("q", x.q).put("qen", r.optString("qen", x.en))
                .put("a", if (dk) "" else a).put("ok", ok).put("type", t).put("words", JSONArray(x.words)).put("r", r))
            f.writeText(arr.toString())
        }
    }

    private fun finalizeRecord() {
        val qq = q ?: return
        val r = lastFb ?: return
        if (recorded) return
        recorded = true
        lesson?.let { l -> for (k in listOf("model", "model_en", "variations", "tip")) if (l.has(k)) r.put(k, l.get(k)) }
        record(qq, r, lastA, lastOk, lastType, lastDk)
    }

    // ---------------------------------------------------------------- entry points
    // 0 = not Q&A style, 1 = shown, 2 = questions are being prepared (wait), 3 = AI failed (use a flashcard)
    fun tryShow(c: JSONObject): Int {
        if (c.optString("pstyle", "qa") != "qa" || c.optString("key").isBlank() || c.optString("model").isBlank()) return 0
        var item: Q? = null
        val busyBefore = refilling.get()
        synchronized(lock) {
            val l = readQ()
            if (l.isNotEmpty()) { item = l.removeAt(0); writeQ(l) }
            if (l.size < TARGET) refill()
        }
        val first = item
        if (first == null) {
            val err = ctx.getSharedPreferences("p", 0).getString("qa_err", "") ?: ""
            return if (busyBefore || err.isEmpty()) 2 else 3
        }
        addHist(listOf(first.q))
        q = first; hintOn = false; sending = false; showAns = false; typed = ""; sendId++
        lastFb = null; lastType = ""; lastA = ""; lastOk = false; lastDk = false
        lesson = null; lessonBusy = false; recorded = false
        recording = false; lastVoice = false
        active = true
        showBubble()
        return 1
    }

    fun destroy() {
        cancelVoice()
        finalizeRecord()
        removeCur(); active = false
        try { tts?.shutdown() } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- views
    private fun bg(color: Int, r: Int, stroke: Int = 0, sc: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * d
        if (stroke > 0) setStroke(dp(stroke), sc)
    }

    private fun tv(text: String, size: Float, color: Int = INK, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = text; t.textSize = size; t.setTextColor(color)
        t.typeface = Typeface.create(tf ?: Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        return t
    }

    private fun btn(text: String, bgc: Int, fg: Int, onClick: () -> Unit): TextView {
        val b = tv(text, 15f, fg, true)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(18), dp(14), dp(18), dp(14))
        b.background = bg(bgc, 20)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun lpm(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()

    private fun removeCur() {
        anim?.removeAllListeners(); anim?.cancel(); anim = null
        hideKb()
        cur?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        cur = null; edit = null; fbBox = null; sendB = null; bubbleSub = null; micB = null
        selView = null; xpBox = null; xpSel = null; xpRes = null
    }

    private fun endSession() { cancelVoice(); finalizeRecord(); removeCur(); active = false; q = null }

    private fun hideKb() {
        try { ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(edit?.windowToken, 0) } catch (_: Exception) {}
    }

    private fun subText() = if (recording) "Recording… tap to open" else if (sending) "Checking your answer…" else if (lastFb != null) "Result ready · tap to open" else "Tap to answer"

    private fun slide(v: View, lp: WindowManager.LayoutParams, from: Int, to: Int, ms: Long, ip: TimeInterpolator, end: () -> Unit = {}) {
        anim?.removeAllListeners(); anim?.cancel()
        val base = dp(12)
        anim = ValueAnimator.ofInt(from, to).apply {
            duration = ms; interpolator = ip
            addUpdateListener {
                if (cur !== v) return@addUpdateListener
                lp.x = it.animatedValue as Int
                v.alpha = (1f - abs(lp.x - base).toFloat() / sw).coerceIn(0f, 1f)
                try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
            }
            addListener(object : AnimatorListenerAdapter() { override fun onAnimationEnd(a: Animator) { end() } })
            start()
        }
    }

    private fun showBubble() {
        val qq = q ?: return
        removeCur()
        val icon = ImageView(ctx).apply {
            setImageResource(R.mipmap.ic_launcher); scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), Color.WHITE) }
            outlineProvider = ViewOutlineProvider.BACKGROUND; clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(10) }
        }
        val t = tv(qq.q, 16f, INK, true)
        t.maxLines = 2; t.ellipsize = TextUtils.TruncateAt.END
        t.maxWidth = (sw * 0.75).toInt() - dp(52 + 10 + 40)
        val sub = tv(subText(), 12f, MUTED)
        bubbleSub = sub
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = bg(Color.WHITE, 26, 1, 0xFFE3E0F5.toInt())
            addView(t); addView(sub)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(card); addView(icon); alpha = 0f
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = -sw; y = dp(64) }
        var downX = 0f; var startX = 0; var moved = false
        root.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; startX = lp.x; moved = false; anim?.cancel() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    if (abs(dx) > 16 * d) moved = true
                    if (moved) { lp.x = startX - dx.toInt(); try { wm.updateViewLayout(root, lp) } catch (_: Exception) {} }
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.rawX - downX
                    if (!moved) expand()
                    else if (abs(dx) > 90 * d) slide(root, lp, lp.x, if (dx > 0) -sw else sw, 280, AccelerateInterpolator()) { endSession() }
                    else slide(root, lp, lp.x, dp(12), 250, OvershootInterpolator())
                }
            }
            true
        }
        wm.addView(root, lp)
        cur = root
        slide(root, lp, -sw, dp(12), 520, OvershootInterpolator(1.1f))
    }

    private fun expand() {
        val qq = q ?: return
        removeCur()
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val chip = tv("Answer in Romanian", 12f, VIOLET, true).apply { setPadding(dp(12), dp(5), dp(12), dp(5)); background = bg(0xFFEDE9FF.toInt(), 14) }
        val spacer = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        val ed = EditText(ctx).apply {
            hint = "Scrie răspunsul în română…"; textSize = 16f
            typeface = Typeface.create(tf ?: Typeface.DEFAULT, Typeface.NORMAL)
            setTextColor(INK); setHintTextColor(0xFF8A87A8.toInt())
            minLines = 3; gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = bg(Color.WHITE, 20, 2, 0xFFCFC9F3.toInt())
            setText(typed)
        }
        edit = ed
        val mini = tv("–", 24f, MUTED, true).apply {
            setPadding(dp(16), 0, dp(4), 0)
            setOnClickListener { typed = ed.text.toString(); showBubble() }
        }
        head.addView(chip); head.addView(spacer); head.addView(mini)
        col.addView(head)
        col.addView(tv(qq.q, 20f, INK, true).apply { layoutParams = lpm(14) })
        val en = tv(qq.en, 14f, MUTED).apply { layoutParams = lpm(6); visibility = if (hintOn) View.VISIBLE else View.GONE }
        val enLink = tv("Show English", 13f, VIOLET, true).apply {
            layoutParams = lpm(6); visibility = if (hintOn) View.GONE else View.VISIBLE
            setOnClickListener { hintOn = true; visibility = View.GONE; en.visibility = View.VISIBLE }
        }
        col.addView(en); col.addView(enLink)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = lpm(12) }
        val listen = btn("Listen", 0xFFEDE9FF.toInt(), VIOLET) { speak(qq.q) }
        val idk = tv("I don't know", 13f, VIOLET, true).apply {
            setPadding(dp(18), dp(10), dp(6), dp(10))
            setOnClickListener { send(true) }
        }
        val spk = btn(if (recording) "Stop" else "Speak", 0xFFFDE4EA.toInt(), CORAL) { toggleVoice() }
        spk.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }
        micB = spk
        row.addView(listen); row.addView(spk); row.addView(idk)
        col.addView(row)
        ed.layoutParams = lpm(12); col.addView(ed)
        val sb = btn(if (sending) "Checking…" else "Send answer", FILL, Color.WHITE) { send(false) }
        sb.layoutParams = lpm(12); sendB = sb; col.addView(sb)
        val fb = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; layoutParams = lpm(4) }
        fbBox = fb; col.addView(fb)
        val sc = MaxScroll(ctx, (sh * 0.62).toInt()).apply { isVerticalScrollBarEnabled = false; addView(col) }
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(18))
            background = bg(Color.WHITE, 30, 1, 0xFFE3E0F5.toInt())
            addView(sc)
        }
        val lp = WindowManager.LayoutParams(
            (sw * 0.94).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(56)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        panel.alpha = 0f; panel.translationY = -dp(24).toFloat()
        wm.addView(panel, lp)
        cur = panel
        panel.animate().alpha(1f).translationY(0f).setDuration(260).start()
        if (lastFb != null) renderFb()
        h.postDelayed({
            if (cur === panel && lastFb == null) {
                ed.requestFocus()
                try { ctx.getSystemService(InputMethodManager::class.java).showSoftInput(ed, InputMethodManager.SHOW_IMPLICIT) } catch (_: Exception) {}
            }
        }, 300)
    }

    private fun close() {
        finalizeRecord()
        val v = cur
        hideKb()
        if (v == null) { endSession(); return }
        v.animate().alpha(0f).translationY(-dp(30).toFloat()).setDuration(220).withEndAction { endSession() }.start()
    }

    // ---------------------------------------------------------------- answering
    private fun send(dk: Boolean) {
        val qq = q ?: return
        val a = if (dk) "(the learner does not know how to answer)" else (edit?.text?.toString() ?: "").trim()
        if (a.isEmpty()) { toast("Write your answer first"); return }
        if (sending) return
        sending = true
        typed = edit?.text?.toString() ?: ""
        lastFb = null; lesson = null; lessonBusy = true; recorded = false; showAns = false
        fbBox?.removeAllViews()
        sendB?.text = "Checking…"
        bubbleSub?.text = subText()
        hideKb()
        val my = ++sendId
        // the quick verdict and the lesson are requested at the same time
        Thread {
            val r = gemini(quickPrompt(qq, a), 0.3)
            h.post { if (my == sendId) { sending = false; onResult(qq, r, a, dk) } }
        }.start()
        Thread {
            val l = gemini(lessonPrompt(qq, a), 0.6)
            h.post { if (my == sendId) { lessonBusy = false; lesson = l; onLesson() } }
        }.start()
    }

    private fun onResult(qq: Q, r: JSONObject?, a: String, dk: Boolean, voice: Boolean = false) {
        if (q !== qq || !active) return
        sendB?.text = "Send answer"
        if (r == null) {
            bubbleSub?.text = subText()
            toast("Couldn't check your answer. Check your internet and try again.")
            return
        }
        if (voice && !r.optBoolean("audible", true)) {
            lessonBusy = false; bubbleSub?.text = subText()
            toast("I couldn't hear your voice. Try again closer to the microphone.")
            return
        }
        val score = r.optInt("score", 0).coerceIn(0, 100)
        r.put("score", score)
        val t = if (dk) "dontknow" else r.optString("type")
        val ok = !dk && t != "unrelated" && t != "dontknow" && (r.optBoolean("correct") || score >= 55)
        lastFb = r; lastType = t; lastA = if (dk) "" else if (voice) r.optString("heard") else a; lastOk = ok; lastDk = dk; lastVoice = voice
        bubbleSub?.text = subText()
        renderFb()
    }

    private fun onLesson() { if (lastFb != null) renderFb() }

    private fun retry() {
        sendId++
        lastFb = null; lesson = null; lessonBusy = false; showAns = false; recorded = false
        fbBox?.removeAllViews()
        edit?.requestFocus()
    }

    private fun renderFb() {
        val box = fbBox ?: return
        box.removeAllViews()
        selView = null; selA = -1; selB = -1
        val r = lastFb ?: return
        val dk = lastDk
        fun add(v: View, top: Int = 12) { v.layoutParams = lpm(top); box.addView(v) }
        // explain card (moved under whatever text is tapped)
        val xs = tv("", 15f, INK, true)
        val xr = tv("", 14f); xr.visibility = View.GONE
        val xb = btn("Translate & explain", FILL, Color.WHITE) { explain() }
        xb.setPadding(dp(14), dp(10), dp(14), dp(10))
        val xp = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12)); background = bg(0xFFFFF4CC.toInt(), 18)
        }
        xp.addView(xs); xb.layoutParams = lpm(8); xp.addView(xb); xr.layoutParams = lpm(8); xp.addView(xr)
        xpBox = xp; xpSel = xs; xpRes = xr
        val title = when {
            dk -> "No problem, let's learn it"
            lastType == "unrelated" -> "That doesn't answer the question"
            lastOk && lastType == "good" -> "Corect! ${r.optInt("score")}/100"
            lastOk -> "Good answer! ${r.optInt("score")}/100 · a few things to polish"
            else -> "Not quite · ${r.optInt("score")}/100"
        }
        add(tv(title, 17f, if (lastOk) GREEN else if (dk) VIOLET else CORAL, true), 14)
        r.optString("qen").takeIf { it.isNotBlank() }?.let { add(tv("Question: $it", 13f, MUTED)) }
        if (lastA.isNotBlank()) add(tv((if (lastVoice) "I heard: " else "You said: ") + lastA, 14f))
        val cor = r.optString("corrected")
        if (cor.isNotBlank() && !dk && lastType != "unrelated") add(selectable("Better: $cor", 15f, true))
        r.optJSONArray("mistakes")?.let { m ->
            for (i in 0 until minOf(m.length(), 3)) {
                val x = m.optJSONObject(i) ?: continue
                if (x.optString("wrong").isBlank()) continue
                add(tv(x.optString("wrong") + "  →  " + x.optString("right") + "\n" + x.optString("why"), 13f))
            }
        }
        r.optJSONObject("speak")?.let { sp ->
            if (sp.has("score")) {
                add(tv("Speaking · " + sp.optInt("score") + "/100", 15f, VIOLET, true), 14)
                sp.optString("summary").takeIf { it.isNotBlank() }?.let { add(tv(it, 13f), 4) }
                sp.optJSONArray("words")?.let { w ->
                    for (i in 0 until minOf(w.length(), 3)) {
                        val x = w.optJSONObject(i) ?: continue
                        if (x.optString("word").isBlank()) continue
                        add(tv(x.optString("word") + ": " + x.optString("tip"), 13f), 6)
                    }
                }
                add(tv("An estimate from what the AI could hear, not a phonetic exam.", 11f, MUTED), 6)
            }
        }
        val show = showAns || !lastOk
        val l = lesson
        if (show) {
            if (l != null) {
                l.optString("tip").takeIf { it.isNotBlank() }?.let { add(tv("Tip: $it", 13f, 0xFF8A6A00.toInt())) }
                val mo = l.optString("model")
                if (mo.isNotBlank()) {
                    add(tv("Say it like this", 12f, MUTED, true), 16)
                    add(selectable(mo, 16f, true), 4)
                    add(tv(l.optString("model_en"), 13f, MUTED), 2)
                    add(tv("Tap a word, or two words for a block, to see its meaning.", 11f, MUTED), 6)
                }
                l.optJSONArray("variations")?.let { v ->
                    if (v.length() > 0) add(tv("Other ways to answer", 12f, MUTED, true), 16)
                    for (i in 0 until v.length()) {
                        val x = v.optJSONObject(i) ?: continue
                        add(selectable(x.optString("ro"), 15f, true), 8)
                        add(tv(x.optString("en"), 13f, MUTED), 2)
                    }
                }
            } else if (lessonBusy) add(tv("Preparing the model answer…", 13f, MUTED), 14)
            else add(tv("Couldn't load the model answer right now.", 13f, MUTED), 14)
        } else add(btn("More ways to answer", 0xFFF4F2FF.toInt(), VIOLET) { showAns = true; renderFb() }, 14)
        val btns = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        if (!lastOk) {
            val tb = btn("Try again", 0xFFF4F2FF.toInt(), VIOLET) { retry() }
            tb.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
            btns.addView(tb)
        }
        val db = btn("Done", FILL, Color.WHITE) { close() }
        db.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        btns.addView(db)
        add(btns, 18)
    }

    // ---------------------------------------------------------------- voice answers
    private fun ensureVoiceRx() {
        if (voiceRx != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.action == "com.ebrahim.roflash.VOICE_STARTED") recStarted = true else onVoiceDone(i)
            }
        }
        val f = IntentFilter("com.ebrahim.roflash.VOICE_DONE")
        f.addAction("com.ebrahim.roflash.VOICE_STARTED")
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED) else ctx.registerReceiver(rx, f)
        voiceRx = rx
    }

    private fun cancelVoice() {
        if (recording) ctx.sendBroadcast(Intent("com.ebrahim.roflash.VOICE_CANCEL").setPackage(ctx.packageName))
        recording = false
        voiceRx?.let { try { ctx.unregisterReceiver(it) } catch (_: Exception) {} }
        voiceRx = null
    }

    private fun toggleVoice() {
        if (q == null || sending) return
        if (recording) {
            micB?.text = "Processing…"
            ctx.sendBroadcast(Intent("com.ebrahim.roflash.VOICE_STOP").setPackage(ctx.packageName))
            return
        }
        ensureVoiceRx()
        try { tts?.stop() } catch (_: Exception) {}
        typed = edit?.text?.toString() ?: ""
        recording = true; recStarted = false
        micB?.text = "Stop"; bubbleSub?.text = subText()
        try {
            ctx.startActivity(Intent(ctx, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { recording = false; micB?.text = "Speak"; toast("Couldn't open the microphone here. Open Ro Flash to answer by voice."); return }
        h.postDelayed({
            if (recording && !recStarted) { recording = false; micB?.text = "Speak"; bubbleSub?.text = subText(); toast("Couldn't start recording from here. Open Ro Flash to answer by voice.") }
        }, 4000)
    }

    private fun onVoiceDone(i: Intent?) {
        val err = i?.getStringExtra("err") ?: ""
        recording = false
        micB?.text = "Speak"
        bubbleSub?.text = subText()
        if (err.isNotEmpty()) {
            if (err == "perm") toast("Microphone permission is needed. Open Ro Flash once and allow it.")
            else if (err != "cancelled") toast("I couldn't hear anything. Try again.")
            return
        }
        val path = i?.getStringExtra("path") ?: return
        val bytes = runCatching { File(path).readBytes() }.getOrNull()
        if (bytes == null || bytes.size < 800) { toast("I couldn't hear anything. Try again."); return }
        sendVoice(Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    private fun sendVoice(b64: String) {
        val qq = q ?: return
        if (sending) return
        sending = true
        lastFb = null; lesson = null; lessonBusy = true; recorded = false; showAns = false
        fbBox?.removeAllViews()
        sendB?.text = "Checking…"
        bubbleSub?.text = subText()
        val my = ++sendId
        Thread {
            val r = gemini(voicePrompt(qq), 0.3, b64)
            h.post { if (my == sendId) { sending = false; onResult(qq, r, "", false, true) } }
        }.start()
        Thread {
            val l = gemini(lessonPrompt(qq, "(spoken answer)"), 0.6)
            h.post { if (my == sendId) { lessonBusy = false; lesson = l; onLesson() } }
        }.start()
    }

    // ---------------------------------------------------------------- tap a word / block to translate
    private fun selectable(text: String, size: Float, bold: Boolean): TextView {
        val t = tv(text, size, INK, bold)
        val ranges = Regex("\\S+").findAll(text).map { it.range }.toList()
        val sp = SpannableString(text)
        ranges.forEachIndexed { i, r ->
            sp.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) { onWord(t, text, ranges, i) }
                override fun updateDrawState(ds: TextPaint) { ds.isUnderlineText = false }
            }, r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        t.setText(sp, TextView.BufferType.SPANNABLE)
        t.movementMethod = LinkMovementMethod.getInstance()
        t.highlightColor = Color.TRANSPARENT
        return t
    }

    private fun clearSel() {
        selView?.let { v -> (v.text as? Spannable)?.let { s -> s.getSpans(0, s.length, BackgroundColorSpan::class.java).forEach { s.removeSpan(it) } } }
        selView = null; selA = -1; selB = -1
    }

    private fun onWord(t: TextView, text: String, rs: List<IntRange>, i: Int) {
        val sp = t.text as? Spannable ?: return
        if (selView !== t || selA < 0) { clearSel(); selA = i; selB = i }
        else if (selA == selB && i != selA) { val lo = minOf(selA, i); val hi = maxOf(selA, i); selA = lo; selB = hi }
        else { clearSel(); selA = i; selB = i }
        selView = t
        sp.getSpans(0, sp.length, BackgroundColorSpan::class.java).forEach { sp.removeSpan(it) }
        sp.setSpan(BackgroundColorSpan(0xFFFFE08A.toInt()), rs[selA].first, rs[selB].last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        selText = text.substring(rs[selA].first, rs[selB].last + 1).trim { !it.isLetterOrDigit() }
        selCtx = text.removePrefix("Better: ")
        val xp = xpBox ?: return
        val parent = t.parent as? ViewGroup ?: return
        (xp.parent as? ViewGroup)?.removeView(xp)
        xp.layoutParams = lpm(8)
        parent.addView(xp, parent.indexOfChild(t) + 1)
        xpSel?.text = "“$selText”"
        xpRes?.visibility = View.GONE
        xp.visibility = View.VISIBLE
    }

    private fun explain() {
        val s = selText; val c = selCtx
        if (s.isBlank()) return
        xpRes?.visibility = View.VISIBLE
        xpRes?.text = "Looking it up…"
        Thread {
            val r = gemini(explainPrompt(s, c), 0.2)
            h.post {
                if (selText == s) xpRes?.text =
                    if (r == null) "Couldn't look this up. Check your internet and try again."
                    else r.optString("en") + "\n\n" + r.optString("why")
            }
        }.start()
    }

    // ---------------------------------------------------------------- voice out
    private fun speak(text: String) {
        if (tts == null) {
            pendingSpeak = text
            tts = TextToSpeech(ctx) { st ->
                if (st == TextToSpeech.SUCCESS) {
                    val r = tts?.setLanguage(Locale("ro", "RO"))
                    ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                    if (ttsReady) pendingSpeak?.let { tts?.speak(it, TextToSpeech.QUEUE_FLUSH, null, "q") }
                    else toast("Romanian voice is not installed. Add it in your phone's text-to-speech settings.")
                } else toast("Text-to-speech is not available on this phone.")
                pendingSpeak = null
            }
            return
        }
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "q")
        else toast("Romanian voice is not installed. Add it in your phone's text-to-speech settings.")
    }
}
