package com.usbntfs.bridge

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        out = TextView(this).apply {
            setPadding(32, 32, 32, 32)
            text = "Подключи диск и нажми «1. Подключить диск»"
        }
        val btn = Button(this).apply {
            text = "1. Подключить диск (NTFS)"
            setOnClickListener { mountDisk() }
        }
        val tcBtn = Button(this).apply {
            text = "2. Открыть Total Commander"
            setOnClickListener {
                val tc = packageManager.getLaunchIntentForPackage("com.ghisler.android.TotalCommander")
                if (tc != null) startActivity(tc)
            }
        }
        val scroll = ScrollView(this).apply { addView(out) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(btn)
            addView(tcBtn)
            addView(scroll)
        })
    }

    private fun mountDisk() {
        val dev = UsbProbe.firstNeedingPermission(this)
        if (dev != null) {
            val mgr = getSystemService(USB_SERVICE) as UsbManager
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent("com.usbntfs.USB_PERM"), flags)
            mgr.requestPermission(dev, pi)
            out.text = "Дай разрешение на USB и нажми кнопку ещё раз"
            return
        }
        out.text = "Монтирую NTFS через ntfs-3g..."
        Thread {
            val textRes = try {
                NtfsNative.unmount()
                if (NtfsNative.ensureMounted(this)) {
                    val items = NtfsNative.nativeListDir("/")
                    "Готово! Диск смонтирован (элементов в корне: ${items.size}).\nТеперь жми «2. Открыть Total Commander»."
                } else {
                    "Не удалось смонтировать NTFS. Проверь подключение диска."
                }
            } catch (e: Throwable) {
                "Ошибка: ${e.message}"
            }
            runOnUiThread { out.text = textRes }
        }.start()
    }
}
