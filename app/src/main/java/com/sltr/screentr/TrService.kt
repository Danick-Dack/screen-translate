package com.sltr.screentr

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

class Item(val r: Rect, var text: String = "", val bg: Int, val lang: String, val src: String)

class TrService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var btn: TextView
    private lateinit var bp: WindowManager.LayoutParams
    private var overlay: View? = null
    private var busy = false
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
        return START_NOT_STICKY
    }

    private fun addButton() {
        btn = TextView(this).apply {
            text = "文A"; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xCC1565C0.toInt()) }
        }
        bp = WindowManager.LayoutParams(dp(56), dp(56), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        bp.gravity = Gravity.TOP or Gravity.START; bp.x = dp(8); bp.y = dp(200)
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        btn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = bp.x; sy = bp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - dx) > dp(8) || Math.abs(e.rawY - dy) > dp(8)) moved = true
                    if (moved) { bp.x = sx + (e.rawX - dx).toInt(); bp.y = sy + (e.rawY - dy).toInt(); wm.updateViewLayout(btn, bp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) onTap()
            }
            true
        }
        wm.addView(btn, bp)
    }

    override fun onDestroy() {
        runCatching { wm.removeView(btn) }; clearOverlay()
        last?.close(); vd?.release(); reader?.close(); proj?.stop()
        super.onDestroy()
    }

    private fun clearOverlay() { overlay?.let { runCatching { wm.removeView(it) } }; overlay = null }

    private fun setupCapture(w: Int, h: Int) {
        last?.close(); last = null; vd?.release(); reader?.close()
        val dpi = resources.displayMetrics.densityDpi
        val rd = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        rd.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.let { n -> last?.close(); last = n } }, ui)
        reader = rd; cw = w; ch = h
        vd = proj!!.createVirtualDisplay("tr", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rd.surface, null, null)
    }

    private fun onTap() {
        if (overlay != null) { clearOverlay(); return }
        if (busy) return
        busy = true
        btn.visibility = View.INVISIBLE
        val b = wm.currentWindowMetrics.bounds
        var wait = 250L
        if (b.width() != cw || b.height() != ch) { setupCapture(b.width(), b.height()); wait = 500L }
        ui.postDelayed({
            val img = last
            if (img == null) { btn.visibility = View.VISIBLE; busy = false; toast("Нет кадра, нажми ещё раз"); return@postDelayed }
            val p = img.planes[0]
            val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            val bmp = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
            btn.visibility = View.VISIBLE
            process(bmp)
        }, wait)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun process(bmp: Bitmap) {
        rec.process(InputImage.fromBitmap(bmp, 0)).addOnSuccessListener { res ->
            val items = ArrayList<Item>()
            for (line in res.textBlocks.flatMap { it.lines }) {
                val box = line.boundingBox ?: continue
                val t = line.text.trim()
                val lang = when {
                    t.any { it in '一'..'鿿' || it in '㐀'..'䶿' } -> TranslateLanguage.CHINESE
                    t.any { it in 'A'..'Z' || it in 'a'..'z' } -> TranslateLanguage.ENGLISH
                    else -> continue
                }
                items.add(Item(box, bg = bgColor(bmp, box), lang = lang, src = t))
            }
            if (items.isEmpty()) { busy = false; toast("Текст не найден"); return@addOnSuccessListener }
            translate(items)
        }.addOnFailureListener { busy = false; toast("Ошибка распознавания") }
    }

    private fun translator(l: String) = tr.getOrPut(l) {
        Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(l).setTargetLanguage(TranslateLanguage.RUSSIAN).build())
    }

    private fun translate(items: List<Item>) {
        val dl = items.map { it.lang }.distinct().map { translator(it).downloadModelIfNeeded() }
        Tasks.whenAll(dl).addOnFailureListener { busy = false; toast("Нет языковых моделей: открой приложение и нажми «Скачать языки»") }
            .addOnSuccessListener {
                val ts: List<Task<String>> = items.map { i -> translator(i.lang).translate(i.src).addOnSuccessListener { s -> i.text = s } }
                Tasks.whenAllComplete(ts).addOnCompleteListener { show(items.filter { it.text.isNotBlank() }); busy = false }
            }
    }

    private fun bgColor(b: Bitmap, r: Rect): Int {
        val xs = intArrayOf(r.left - 2, r.right + 2); val ys = intArrayOf(r.top - 2, r.bottom + 2)
        var R = 0; var G = 0; var B = 0
        for (x in xs) for (y in ys) {
            val p = b.getPixel(x.coerceIn(0, b.width - 1), y.coerceIn(0, b.height - 1))
            R += Color.red(p); G += Color.green(p); B += Color.blue(p)
        }
        return Color.rgb(R / 4, G / 4, B / 4)
    }

    private fun show(items: List<Item>) {
        val v = object : View(this) {
            val fill = Paint(); val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: Canvas) {
                for (it in items) {
                    val r = it.r; val w = r.width().toFloat().coerceAtLeast(1f)
                    fill.color = it.bg
                    tp.color = if (Color.luminance(it.bg) > 0.5f) Color.BLACK else Color.WHITE
                    var size = r.height() * 0.8f
                    tp.textSize = size
                    while (tp.measureText(it.text) > w && size > r.height() * 0.45f) { size *= 0.93f; tp.textSize = size }
                    if (tp.measureText(it.text) <= w) {
                        c.drawRect(r.left - 2f, r.top - 2f, r.right + 2f, r.bottom + 2f, fill)
                        c.drawText(it.text, r.left.toFloat(), r.top + (r.height() - (tp.descent() + tp.ascent())) / 2f, tp)
                    } else {
                        val sl = StaticLayout.Builder.obtain(it.text, 0, it.text.length, tp, w.toInt()).build()
                        c.drawRect(r.left - 2f, r.top - 2f, r.right + 2f, maxOf(r.bottom, r.top + sl.height) + 2f, fill)
                        c.save(); c.translate(r.left.toFloat(), r.top.toFloat()); sl.draw(c); c.restore()
                    }
                }
            }
        }
        v.setOnClickListener { clearOverlay() }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        clearOverlay(); overlay = v; wm.addView(v, lp)
        wm.removeView(btn); wm.addView(btn, bp)
    }
}
