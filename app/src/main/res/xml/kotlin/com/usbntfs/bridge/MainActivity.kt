package com.usbntfs.bridge

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebDavServer.start(this)
        out = TextView(this).apply { setPadding(32, 32, 32, 32) }
        val btn = Button(this).apply {
            text = "Проверить USB"
            setOnClickListener { refresh() }
        }
        val tcBtn = Button(this).apply {
            text = "Открыть в Total Commander"
            setOnClickListener {
                val tc = packageManager.getLaunchIntentForPackage("com.ghisler.android.TotalCommander")
                if (tc != null) startActivity(tc)
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(btn)
            addView(tcBtn)
            addView(out)
        })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        WebDavServer.start(this)
        refresh()
    }

    private fun refresh() {
        UsbProbe.firstNeedingPermission(this)?.let { dev ->
            val mgr = getSystemService(USB_SERVICE) as UsbManager
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent("com.usbntfs.USB_PERM"), flags)
            mgr.requestPermission(dev, pi)
        }
        val status = if (WebDavServer.isRunning) "Мост: http://127.0.0" else ""
        out.text = status + UsbProbe.scan(this)
    }
}
