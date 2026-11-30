package com.sltr.screentr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(48, 48, 48, 48) }
        l.addView(TextView(this).apply {
            textSize = 18f
            text = "1) «Скачать языки» (один раз, нужен интернет).\n2) «Запустить кнопку»: разреши «Поверх других окон», потом «Начать» в окне записи экрана.\n3) Кнопка 文A появится везде. Нажал — экран переведён. Нажал снова — убрать."
        })
        l.addView(Button(this).apply {
            text = "Скачать языки"
            setOnClickListener {
                text = "Скачиваю…"
                val c = DownloadConditions.Builder().build()
                val ts = listOf(TranslateLanguage.CHINESE, TranslateLanguage.ENGLISH).map {
                    Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(it).setTargetLanguage(TranslateLanguage.RUSSIAN).build()).downloadModelIfNeeded(c)
                }
                Tasks.whenAll(ts).addOnCompleteListener { text = if (it.isSuccessful) "Языки готовы ✓" else "Ошибка, повтори" }
            }
        })
        l.addView(Button(this).apply {
            text = "Запустить кнопку"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    return@setOnClickListener
                }
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                val m = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(m.createScreenCaptureIntent(), 7)
            }
        })
        l.addView(Button(this).apply {
            text = "Остановить"
            setOnClickListener { stopService(Intent(this@MainActivity, TrService::class.java)) }
        })
        setContentView(l)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == 7 && res == RESULT_OK && data != null) {
            startForegroundService(Intent(this, TrService::class.java).putExtra("code", res).putExtra("data", data))
            moveTaskToBack(true)
        }
    }
}
