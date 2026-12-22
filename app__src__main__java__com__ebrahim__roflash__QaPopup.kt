package com.ebrahim.roflash

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.text.TextUtils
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
    private val lock = Any()
    private val refilling = AtomicBoolean(false)
    private val tf: Typeface? = runCatching { Typeface.createFromAsset(ctx.assets, "fonts/ma.ttf") }.getOrNull()

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeak: String? = null
    private var cur: View? = null
    private var anim: ValueAnimator? = null

    var active = false
        private set

    private var q: Q? = null
    private var tries = 2
    private var showAns = false
    private var hintOn = false
    private var sending = false
    private var finished = false
    private var typed = ""
    private var lastFb: JSONObject? = null
    private var lastType = ""
    private var lastA = ""
    private var lastOk = false
    private var edit: EditText? = null
    private var fbBox: LinearLayout? = null
    private var sendB: TextView? = null

    private fun dp(v: Int) = (v * d).toInt()

    // ---------------------------------------------------------------- data
    private fun data(): JSONObject = runCatching { JSONObject(File(ctx.filesDir, "data.json").readText()) }.getOrElse { JSONObject() }
    private fun cfg(): JSONObject = data().optJSONObject("cfg") ?: JSONObject()
    private fun strs(a: JSONArray?): List<String> =
        if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    private fun qFile() = File(ctx.filesDir, "qa_queue.json")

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

    @Volatile private var lastErr = ""
    private fun errMsg(st: Int, tx: String): String =
        if (st == -1) "No internet connection" else runCatching { JSONObject(tx).getJSONObject("error").getString("message") }.getOrDefault("AI error $st")

    private fun gemini(prompt: String, temp: Double): JSONObject? {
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
        var think = !c.optBoolean("nothink", false)
        for (m in models) {
            var a = 0
            while (a < 2) {
                a++
                val gc = JSONObject().put("responseMimeType", "application/json").put("temperature", temp)
                if (think) gc.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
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
                if (st == 400 && think) { think = false; a--; continue }
                if (st == 429 || st >= 500) { if (a < 2) Thread.sleep(1800); continue }
                return null
            }
        }
        return null
    }

    private fun genPrompt(ws: List<Pair<String, String>>) = """You are a friendly Romanian tutor for an adult learner (level A2-B1). The learner is studying these words (Romanian = English):
${ws.joinToString("\n") { "- " + it.first + " = " + it.second.ifBlank { "?" } }}
Write 5 varied questions in Romanian that need the learner to answer with full sentences. Each question must naturally lead the learner to use 1 to 3 of the words above in the answer. Never give the word as a blank to fill in. Vary the topic, the style (describe, explain, give an opinion, give directions, short role-play, past or future) and the expected answer length (1 to 3 sentences). Keep the Romanian simple and natural.
Return JSON only: {"questions":[{"q":"question in Romanian","en":"short English meaning of the question","words":["Romanian words from the list that the answer should use"]}]}"""

    private fun evalPrompt(x: Q, a: String) = """You are a patient Romanian teacher for an adult English-speaking learner (level A2-B1). Teach, do not just test.
Question (Romanian): ${x.q}
Words the answer should use: ${x.words.joinToString(", ")}
Learner's answer: $a
First decide "type": "good" (answers the question, understandable, no serious errors), "partial" (understandable but with mistakes), "unrelated" (does not answer the question) or "dontknow" (says they do not know, or gives no real answer).
Be flexible: any correct, natural answer in any style is fine, it does not have to match a model answer. Missing diacritics or a tiny typo is not a mistake.
Write every explanation in simple English. Return JSON only:
{"type":"good|partial|unrelated|dontknow","score":0-100 (0-15 for dontknow),"correct":true or false,"qen":"English meaning of the question","corrected":"the learner's answer corrected, keeping their meaning (empty for dontknow or unrelated)","mistakes":[{"wrong":"the exact wrong part","right":"the fixed part","why":"short English explanation of the rule"}],"model":"one good answer in Romanian that uses the target words","model_en":"English translation of the model answer","variations":[{"ro":"a different short way to answer","en":"English"},{"ro":"a different medium or more formal way","en":"English"},{"ro":"a longer way with more detail","en":"English"}],"tip":"one short learning tip about the key word or structure","used":["target words used correctly"],"missed":["target words used wrongly or not used"]}
For "dontknow" and "unrelated" keep "mistakes" empty, use "tip" to explain what the question is asking, and make "model" and "variations" rich so the learner can study them."""

    private var lastPrefill = 0L

    private fun refill() {
        if (!refilling.compareAndSet(false, true)) return
        Thread {
            var err = ""
            try {
                val ws = pickWords(8)
                if (ws.isEmpty()) err = "Add some words to a collection first"
                else {
                    val j = gemini(genPrompt(ws), 0.8)
                    val arr = j?.optJSONArray("questions")
                    var added = 0
                    if (arr != null) synchronized(lock) {
                        val l = readQ()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val qq = o.optString("q")
                            if (qq.isNotBlank()) { l.add(Q(qq, o.optString("en"), strs(o.optJSONArray("words")))); added++ }
                        }
                        writeQ(l.takeLast(15))
                    }
                    if (added == 0) err = if (j == null) lastErr.ifBlank { "No reply from the AI" } else "The AI returned no questions"
                }
            } catch (e: Exception) { err = e.message ?: "Unexpected error" }
            ctx.getSharedPreferences("p", 0).edit().putString("qa_err", err).apply()
            refilling.set(false)
        }.start()
    }

    fun refillNow() = refill()

    fun prefill() {
        val c = cfg()
        if (c.optString("pstyle", "qa") != "qa" || c.optString("key").isBlank() || c.optString("model").isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastPrefill < 60000) return
        lastPrefill = now
        if (synchronized(lock) { readQ().size } < 3) refill()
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

    // ---------------------------------------------------------------- entry point
    // 0 = not Q&A style, 1 = shown, 2 = questions are being prepared (wait), 3 = AI failed (use a flashcard)
    fun tryShow(c: JSONObject): Int {
        if (c.optString("pstyle", "qa") != "qa" || c.optString("key").isBlank() || c.optString("model").isBlank()) return 0
        var item: Q? = null
        val busyBefore = refilling.get()
        synchronized(lock) {
            val l = readQ()
            if (l.isNotEmpty()) { item = l.removeAt(0); writeQ(l) }
            if (l.size < 3) refill()
        }
        val first = item
        if (first == null) {
            val err = ctx.getSharedPreferences("p", 0).getString("qa_err", "") ?: ""
            return if (busyBefore || err.isEmpty()) 2 else 3
        }
        q = first; tries = 2; showAns = false; hintOn = false; sending = false; finished = false
        typed = ""; lastFb = null; lastType = ""; lastA = ""; lastOk = false
        active = true
        showBubble()
        return 1
    }

    fun destroy() {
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
        cur = null; edit = null; fbBox = null; sendB = null
    }

    private fun endSession() { removeCur(); active = false; q = null }

    private fun hideKb() {
        try { ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(edit?.windowToken, 0) } catch (_: Exception) {}
    }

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
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = bg(Color.WHITE, 26, 1, 0xFFE3E0F5.toInt())
            addView(t); addView(tv("Tap to answer", 12f, MUTED))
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
        val chip = tv("Question", 12f, VIOLET, true).apply { setPadding(dp(12), dp(5), dp(12), dp(5)); background = bg(0xFFEDE9FF.toInt(), 14) }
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
        row.addView(listen); row.addView(idk)
        col.addView(row)
        ed.layoutParams = lpm(12); col.addView(ed)
        val sb = btn("Send answer", FILL, Color.WHITE) { send(false) }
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
            if (cur === panel && !finished) {
                ed.requestFocus()
                try { ctx.getSystemService(InputMethodManager::class.java).showSoftInput(ed, InputMethodManager.SHOW_IMPLICIT) } catch (_: Exception) {}
            }
        }, 300)
    }

    private fun close() {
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
        sendB?.text = "Checking…"
        hideKb()
        Thread {
            val r = gemini(evalPrompt(qq, a), 0.3)
            h.post { sending = false; onResult(qq, r, a, dk) }
        }.start()
    }

    private fun onResult(qq: Q, r: JSONObject?, a: String, dk: Boolean) {
        if (q !== qq || !active) return
        sendB?.text = "Send answer"
        if (r == null) { toast("Couldn't check your answer. Check your internet and try again."); return }
        val score = r.optInt("score", 0).coerceIn(0, 100)
        r.put("score", score)
        val t = if (dk) "dontknow" else r.optString("type")
        val ok = !dk && r.optBoolean("correct") && score >= 60 && t != "unrelated" && t != "dontknow"
        if (t != "dontknow") tries--
        val last = ok || t == "dontknow" || tries <= 0
        lastFb = r; lastType = t; lastA = if (dk) "" else a; lastOk = ok; finished = last
        if (last) record(qq, r, a, ok, t, dk)
        renderFb()
    }

    private fun renderFb() {
        val box = fbBox ?: return
        box.removeAllViews()
        val r = lastFb ?: return
        val dk = lastType == "dontknow"
        val show = showAns || lastOk || finished || lastType == "unrelated" || dk
        fun add(v: View, top: Int = 12) { v.layoutParams = lpm(top); box.addView(v) }
        val title = when {
            dk -> "No problem, let's learn it"
            lastOk -> "Corect! ${r.optInt("score")}/100"
            lastType == "unrelated" -> "That doesn't answer the question"
            else -> "Not quite · ${r.optInt("score")}/100"
        }
        add(tv(title, 17f, if (lastOk) GREEN else if (dk) VIOLET else CORAL, true), 14)
        r.optString("qen").takeIf { it.isNotBlank() }?.let { add(tv("Question: $it", 13f, MUTED)) }
        if (lastA.isNotBlank()) add(tv("You said: $lastA", 14f))
        val cor = r.optString("corrected")
        if (cor.isNotBlank() && !dk && lastType != "unrelated") add(tv("Better: $cor", 15f, INK, true))
        r.optJSONArray("mistakes")?.let { m ->
            for (i in 0 until minOf(m.length(), 4)) {
                val x = m.optJSONObject(i) ?: continue
                if (x.optString("wrong").isBlank()) continue
                add(tv(x.optString("wrong") + "  →  " + x.optString("right") + "\n" + x.optString("why"), 13f))
            }
        }
        r.optString("tip").takeIf { it.isNotBlank() }?.let { add(tv("Tip: $it", 13f, 0xFF8A6A00.toInt())) }
        if (show) {
            val mo = r.optString("model")
            if (mo.isNotBlank()) {
                add(tv("Say it like this", 12f, MUTED, true), 16)
                add(tv(mo, 16f, INK, true), 4)
                add(tv(r.optString("model_en"), 13f, MUTED), 2)
            }
            r.optJSONArray("variations")?.let { v ->
                if (v.length() > 0) add(tv("Other ways to answer", 12f, MUTED, true), 16)
                for (i in 0 until v.length()) {
                    val x = v.optJSONObject(i) ?: continue
                    add(tv(x.optString("ro"), 15f, INK, true), 8)
                    add(tv(x.optString("en"), 13f, MUTED), 2)
                }
            }
        } else add(btn("Show me how to answer", 0xFFF4F2FF.toInt(), VIOLET) { showAns = true; renderFb() }, 14)
        if (finished) {
            sendB?.visibility = View.GONE
            edit?.isEnabled = false
            add(btn("Done", FILL, Color.WHITE) { close() }, 18)
        }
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
