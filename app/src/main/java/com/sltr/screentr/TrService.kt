package com.sltr.screentr

import android.animation.ValueAnimator
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.text.*
import android.view.*
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

/** Один абзац: прямоугольники исходных строк (их закрасим фоном), общий бокс, цвета. */
class Item(val lines: List<Rect>, val box: Rect, val lang: String, val src: String,
           val bgs: IntArray, val fg: Int, var text: String = "")

class TrService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var btn: TextView
    private lateinit var bp: WindowManager.LayoutParams
    private var overlay: View? = null
    private var shownAt = 0L
    private var busy = false
    private var ready = false
    private val ui = Handler(Looper.getMainLooper())
    private val tr = HashMap<String, Translator>()
    private val rec by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var last: Image? = null
    private var cw = 0; private var ch = 0

    override fun onBind(i: Intent?): IBinder? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || proj != null) return START_NOT_STICKY
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Перевод", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "t").setContentTitle("Перевод экрана работает").setSmallIcon(android.R.drawable.ic_menu_search).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val data = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra("data", Intent::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra("data")
        proj = mpm.getMediaProjection(i.getIntExtra("code", Activity.RESULT_OK), data!!)
        proj!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, ui)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addButton()
        warmUp()
        return START_NOT_STICKY
    }

    /** Прогрев: грузим модели заранее, чтобы первый перевод был мгновенным. */
    private fun warmUp() {
        val dl = listOf(TranslateLanguage.CHINESE, TranslateLanguage.ENGLISH).map { translator(it).downloadModelIfNeeded() }
        Tasks.whenAll(dl).addOnSuccessListener {
            ready = true
            translator(TranslateLanguage.CHINESE).translate("你好")
            translator(TranslateLanguage.ENGLISH).translate("hello")
        }
        rec.process(InputImage.fromBitmap(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888), 0))
    }

    private fun addButton() {
        val s = dp(52)
        btn = TextView(this).apply {
            text = "文A"; setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER; alpha = 0.8f
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1565C0.toInt()); setStroke(dp(2), 0x66FFFFFF) }
            elevation = dp(6).toFloat()
        }
        bp = WindowManager.LayoutParams(s, s, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        bp.gravity = Gravity.TOP or Gravity.START
        bp.x = wm.currentWindowMetrics.bounds.width() - s; bp.y = wm.currentWindowMetrics.bounds.height() / 3
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        btn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = bp.x; sy = bp.y; moved = false; btn.alpha = 1f }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - dx) > dp(10) || Math.abs(e.rawY - dy) > dp(10)) moved = true
                    if (moved) { bp.x = sx + (e.rawX - dx).toInt(); bp.y = sy + (e.rawY - dy).toInt(); wm.updateViewLayout(btn, bp) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    btn.alpha = 0.8f
                    if (moved) snap() else if (e.action == MotionEvent.ACTION_UP) { btn.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); onTap() }
                }
            }
            true
        }
        wm.addView(btn, bp)
    }

    /** Прилипание к ближайшему краю. */
    private fun snap() {
        val b = wm.currentWindowMetrics.bounds
        val target = if (bp.x + bp.width / 2 < b.width() / 2) 0 else b.width() - bp.width
        bp.y = bp.y.coerceIn(0, b.height() - bp.height)
        ValueAnimator.ofInt(bp.x, target).apply {
            duration = 150
            addUpdateListener { bp.x = it.animatedValue as Int; runCatching { wm.updateViewLayout(btn, bp) } }
            start()
        }
    }

    override fun onDestroy() {
        runCatching { wm.removeView(btn) }; clearOverlay()
        stopCapture(); vd?.release(); proj?.stop()
        super.onDestroy()
    }

    private fun clearOverlay() { overlay?.let { runCatching { wm.removeView(it) } }; overlay = null }

    /** Запись включаем только на момент нажатия: в простое кадры не копируются, расход ~0. */
    private fun startCapture(w: Int, h: Int) {
        val dpi = resources.displayMetrics.densityDpi
        val rd = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        rd.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.let { n -> last?.close(); last = n } }, ui)
        reader = rd
        val d = vd
        if (d == null) vd = proj!!.createVirtualDisplay("tr", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rd.surface, null, null)
        else { if (w != cw || h != ch) d.resize(w, h, dpi); d.surface = rd.surface }
        cw = w; ch = h
    }

    private fun stopCapture() {
        vd?.surface = null
        last?.close(); last = null
        reader?.close(); reader = null
    }

    private fun onTap() {
        if (overlay != null) { clearOverlay(); return }
        if (busy) return
        busy = true
        btn.text = "…"
        btn.visibility = View.INVISIBLE
        val b = wm.currentWindowMetrics.bounds
        startCapture(b.width(), b.height())
        val t0 = SystemClock.uptimeMillis()
        fun grab() {
            val img = last
            val age = SystemClock.uptimeMillis() - t0
            if (img == null || age < 50) {
                if (age > 1500) { stopCapture(); done(); toast("Нет кадра, нажми ещё раз"); return }
                ui.postDelayed({ grab() }, 25); return
            }
            val p = img.planes[0]
            val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            val bmp = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
            stopCapture()
            btn.visibility = View.VISIBLE
            process(bmp)
        }
        ui.postDelayed({ grab() }, 30)
    }

    private fun done() { busy = false; btn.text = "文A"; btn.visibility = View.VISIBLE }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun process(bmp: Bitmap) {
        // Для скорости распознаём уменьшенную копию, координаты возвращаем в полный размер.
        val k = minOf(1f, 1100f / maxOf(bmp.width, bmp.height))
        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        rec.process(InputImage.fromBitmap(small, 0)).addOnSuccessListener { res ->
            val items = ArrayList<Item>()
            for (blk in res.textBlocks) {
                val rects = ArrayList<Rect>(); val sb = StringBuilder()
                for (ln in blk.lines) {
                    val bb = ln.boundingBox ?: continue
                    rects.add(Rect((bb.left / k).toInt(), (bb.top / k).toInt(), (bb.right / k).toInt(), (bb.bottom / k).toInt()))
                    val t = ln.text.trim()
                    if (sb.isNotEmpty()) sb.append(if (t.firstOrNull()?.let { it.code > 0x2e80 } == true) "" else " ")
                    sb.append(t)
                }
                val t = sb.toString()
                if (rects.isEmpty()) continue
                val lang = when {
                    t.any { it in '一'..'鿿' || it in '㐀'..'䶿' } -> TranslateLanguage.CHINESE
                    t.any { it in 'A'..'Z' || it in 'a'..'z' } -> TranslateLanguage.ENGLISH
                    else -> continue
                }
                val box = Rect(rects[0]); rects.forEach { box.union(it) }
                val bgs = IntArray(rects.size) { bgOf(bmp, rects[it]) }
                items.add(Item(rects, box, lang, t, bgs, fgOf(bmp, rects[0], bgs[0])))
            }
            if (items.isEmpty()) { done(); toast("Текст не найден"); return@addOnSuccessListener }
            show(items); translate(items)
        }.addOnFailureListener { done(); toast("Ошибка распознавания") }
    }

    private fun translator(l: String) = tr.getOrPut(l) {
        Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(l).setTargetLanguage(TranslateLanguage.RUSSIAN).build())
    }

    private fun translate(items: List<Item>) {
        fun go() {
            val ts: List<Task<String>> = items.map { i -> translator(i.lang).translate(i.src).addOnSuccessListener { s -> i.text = s; overlay?.invalidate() } }
            Tasks.whenAllComplete(ts).addOnCompleteListener { done() }
        }
        if (ready) { go(); return }
        val dl = items.map { it.lang }.distinct().map { translator(it).downloadModelIfNeeded() }
        Tasks.whenAll(dl).addOnFailureListener { done(); toast("Нет языковых моделей: открой приложение и нажми «Скачать языки»") }
            .addOnSuccessListener { ready = true; go() }
    }

    private fun px(b: Bitmap, x: Int, y: Int) = b.getPixel(x.coerceIn(0, b.width - 1), y.coerceIn(0, b.height - 1))

    private fun med(v: IntArray): Int { v.sort(); return v[v.size / 2] }

    /** Цвет фона: медиана точек по периметру прямоугольника. */
    private fun bgOf(b: Bitmap, r: Rect): Int {
        val pts = ArrayList<Int>()
        for (i in 0..5) {
            val x = r.left + (r.width() * i) / 5
            pts.add(px(b, x, r.top - 2)); pts.add(px(b, x, r.bottom + 2))
        }
        for (i in 0..2) {
            val y = r.top + (r.height() * i) / 2
            pts.add(px(b, r.left - 2, y)); pts.add(px(b, r.right + 2, y))
        }
        return Color.rgb(med(IntArray(pts.size) { Color.red(pts[it]) }), med(IntArray(pts.size) { Color.green(pts[it]) }), med(IntArray(pts.size) { Color.blue(pts[it]) }))
    }

    private fun dist(a: Int, b: Int) = Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b))

    /** Цвет текста: среднее самых отличающихся от фона точек внутри строки. */
    private fun fgOf(b: Bitmap, r: Rect, bg: Int): Int {
        val pts = ArrayList<Int>()
        for (i in 0 until 24) for (j in 0 until 6) pts.add(px(b, r.left + r.width() * i / 23, r.top + r.height() * (j + 1) / 7))
        pts.sortByDescending { dist(it, bg) }
        val top = pts.take(6)
        if (dist(top[0], bg) < 80) return contrastOf(bg)
        return Color.rgb(top.sumOf { Color.red(it) } / top.size, top.sumOf { Color.green(it) } / top.size, top.sumOf { Color.blue(it) } / top.size)
    }

    private fun contrastOf(bg: Int) = if (Color.luminance(bg) > 0.4f) Color.BLACK else Color.WHITE

    private fun ratio(a: Int, b: Int): Float {
        val l1 = Color.luminance(a) + 0.05f; val l2 = Color.luminance(b) + 0.05f
        return maxOf(l1, l2) / minOf(l1, l2)
    }

    private fun show(items: List<Item>) {
        val v = object : View(this) {
            val fill = Paint(); val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
            val halo = TextPaint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: Canvas) {
                val sw = width
                for (it in items) {
                    if (it.text.isBlank()) continue
                    // 1) стираем только исходный текст: каждую строку своим фоном
                    for (k in it.lines.indices) { fill.color = it.bgs[k]; val r = it.lines[k]; c.drawRect(r.left - 1f, r.top - 1f, r.right + 1f, r.bottom + 1f, fill) }
                    val bg = it.bgs[0]
                    tp.color = if (ratio(it.fg, bg) >= 3.5f) it.fg else contrastOf(bg)
                    val bw = it.box.width().coerceAtLeast(8)
                    val w = maxOf(bw, minOf((bw * 1.5f).toInt(), sw - it.box.left - 8))
                    val lineH = it.lines.map { r -> r.height() }.average().toFloat()
                    val minS = maxOf(lineH * 0.9f, dp(11).toFloat())
                    var size = lineH * 1.7f
                    var sl: StaticLayout
                    while (true) {
                        tp.textSize = size
                        sl = StaticLayout.Builder.obtain(it.text, 0, it.text.length, tp, w).setLineSpacing(0f, 0.95f).build()
                        if ((sl.height <= it.box.height() * 2.2f && sl.lineCount <= it.lines.size * 2 + 1) || size <= minS) break
                        size *= 0.93f
                    }
                    // текст по центру исходного места, не выходит за экран
                    val top = (it.box.centerY() - sl.height / 2f).coerceIn(0f, maxOf(0f, height - sl.height.toFloat()))
                    halo.set(tp); halo.style = Paint.Style.STROKE; halo.strokeWidth = dp(3).toFloat(); halo.strokeJoin = Paint.Join.ROUND; halo.color = bg
                    val hl = StaticLayout.Builder.obtain(it.text, 0, it.text.length, halo, w).setLineSpacing(0f, 0.95f).build()
                    c.save(); c.translate(it.box.left.toFloat(), top); hl.draw(c); sl.draw(c); c.restore()
                }
            }
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) clearOverlay(); return true }
                return super.dispatchKeyEvent(e)
            }
            override fun onWindowFocusChanged(has: Boolean) {
                if (!has && SystemClock.uptimeMillis() - shownAt > 400) post { clearOverlay() }
            }
        }
        v.isFocusable = true; v.isFocusableInTouchMode = true
        v.setOnClickListener { clearOverlay() }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        clearOverlay(); overlay = v; shownAt = SystemClock.uptimeMillis(); wm.addView(v, lp); v.requestFocus()
        wm.removeView(btn); wm.addView(btn, bp)
    }
}
