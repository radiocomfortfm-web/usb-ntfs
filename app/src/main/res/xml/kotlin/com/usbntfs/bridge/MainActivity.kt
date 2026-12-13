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
            text = "Нажми «1. Сканировать диск»"
        }
        val btn = Button(this).apply {
            text = "1. Сканировать диск"
            setOnClickListener { scanDisk() }
        }
        val testBtn = Button(this).apply {
            text = "2. Тест записи на диск"
            setOnClickListener { testWrite() }
        }
        val tcBtn = Button(this).apply {
            text = "3. Открыть Total Commander"
            setOnClickListener {
                val tc = packageManager.getLaunchIntentForPackage("com.ghisler.android.TotalCommander")
                if (tc != null) startActivity(tc)
            }
        }
        val scroll = ScrollView(this).apply { addView(out) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(btn)
            addView(testBtn)
            addView(tcBtn)
            addView(scroll)
        })
    }

    private fun scanDisk() {
        try {
            val mgr = getSystemService(USB_SERVICE) as UsbManager
            val dev = mgr.deviceList.values.firstOrNull { d ->
                !mgr.hasPermission(d) && (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == 8 }
            }
            if (dev != null) {
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(this, 0, Intent("com.usbntfs.USB_PERM"), flags)
                mgr.requestPermission(dev, pi)
                out.text = "Дай разрешение на USB и нажми кнопку ещё раз"
                return
            }
            NtfsEngine.reset()
            val items = NtfsEngine.listDir(this, 5L)
            val result = if (items.isEmpty()) "Не открылся: ${NtfsEngine.lastErr}" else items.joinToString("\n") { it.name }
            getSharedPreferences("usb_cache", MODE_PRIVATE).edit().putString("last_scan", result).apply()
            out.text = result
        } catch (e: Exception) {
            out.text = "Ошибка: ${e.message}"
        }
    }

    private fun testWrite() {
        out.text = "Проверяю запись..."
        Thread {
            val res = try {
                val item = NtfsEngine.createEntry(this, 5L, "_test_ok.txt", false)
                if (item != null) {
                    val data = "OK".toByteArray()
                    val w = NtfsEngine.writeAt(this, item.mftId, 0L, data.size, data)
                    "Создано MFT=${item.mftId}, записано байт=$w"
                } else {
                    "Ошибка на этапе createEntry"
                }
            } catch (e: Exception) {
                "Сбой: ${e.message}"
            }
            runOnUiThread { out.text = res }
        }.start()
    }
}
