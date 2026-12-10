package com.usbntfs.bridge

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

object UsbProbe {
    fun scan(context: Context): String {
        val mgr = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (mgr.deviceList.isEmpty()) return "USB Mass Storage не найден"
        return mgr.deviceList.values.joinToString("\n") { dev ->
            val intf = findBot(dev) ?: return@joinToString "${vidPid(dev)} — не BOT"
            if (!mgr.hasPermission(dev)) return@joinToString "${vidPid(dev)} — нет права USB"
            val conn = mgr.openDevice(dev) ?: return@joinToString "${vidPid(dev)} — не открылось"
            try {
                if (!conn.claimInterface(intf, true)) return@joinToString "${vidPid(dev)} — интерфейс занят"
                val buf = ByteArray(1)
                val n = conn.controlTransfer(0xA1, 0xFE, 0, intf.id, buf, 1, 2000)
                val luns = if (n == 1) (buf[0].toInt() and 0xFF) + 1 else 1
                "${vidPid(dev)} | слотов (LUN): $luns"
            } finally {
                conn.releaseInterface(intf)
                conn.close()
            }
        }
    }

    fun firstNeedingPermission(context: Context): UsbDevice? {
        val mgr = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return mgr.deviceList.values.firstOrNull { findBot(it) != null && !mgr.hasPermission(it) }
    }

    private fun findBot(d: UsbDevice) = (0 until d.interfaceCount)
        .map { d.getInterface(it) }
        .firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                it.interfaceSubclass == 6 && it.interfaceProtocol == 80
        }

    private fun vidPid(d: UsbDevice) = "%04X:%04X".format(d.vendorId, d.productId)
}
