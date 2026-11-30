package com.sltr.screentr

import android.app.Activity
import android.content.Intent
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
            text = "1) «Скачать языки» (один раз, нужен интернет).\n2) «Включить кнопку» → Установленные приложения → Экран → RU → включить.\n3) Плавающая кнопка 文A появится везде. Нажал — экран переведён. Нажал снова — убрать."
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
            text = "Включить кнопку"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        setContentView(l)
    }
}
