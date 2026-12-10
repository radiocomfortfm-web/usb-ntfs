package com.usbntfs.bridge

import android.content.Context
import android.hardware.usb.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

object UsbProbe {
    fun scan(context: Context): String {
        val mgr = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val list = mgr.deviceList.values.mapNotNull { d -> findBot(d)?.let { d to it } }
        if (list.isEmpty()) return "USB Mass Storage не найден"
        return list.joinToString("\n\n") { (dev, intf) ->
            if (!mgr.hasPermission(dev)) return@joinToString "${vidPid(dev)} — нет права USB"
            probeBot(mgr, dev, intf)
        }
    }

    fun firstNeedingPermission(context: Context): UsbDevice? {
        val mgr = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return mgr.deviceList.values.firstOrNull { findBot(it) != null && !mgr.hasPermission(it) }
    }

    private fun probeBot(mgr: UsbManager, dev: UsbDevice, intf: UsbInterface): String {
        val epIn = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
        val epOut = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
        if (epIn == null || epOut == null) return "${vidPid(dev)} — нет bulk EP"

        val conn = mgr.openDevice(dev) ?: return "${vidPid(dev)} — не открылось"
        try {
            if (!conn.claimInterface(intf, true)) return "${vidPid(dev)} — интерфейс занят"
            val inq = xfer(conn, epOut, epIn, 1, byteArrayOf(0x12, 0, 0, 0, 36, 0), 36)
            val name = inq?.copyOfRange(8, 32)?.decodeToString()?.trim() ?: "?"
            val cap = xfer(conn, epOut, epIn, 2, ByteArray(10).also { it[0] = 0x25 }, 8)
                ?: return "${vidPid(dev)} | $name | носителя нет"
            val bb = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN)
            val lastLba = bb.int.toLong() and 0xFFFFFFFFL
            val blk = bb.int
            val mb = ((lastLba + 1L) * blk) / (1024L * 1024L)
            val s0 = readLba(conn, epOut, epIn, 3, 0L, blk)
                ?: return "${vidPid(dev)} | $name | ${mb} МБ | LBA0 не читается"
            return "${vidPid(dev)} | $name | ${mb} МБ (${blk}B)\n${inspect(conn, epOut, epIn, s0, blk)}"
        } finally {
            conn.releaseInterface(intf)
            conn.close()
        }
    }

    private fun inspect(
        conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint, s0: ByteArray, blk: Int
    ): String {
        val fs0 = detectFs(s0)
        if (fs0 != null) return "без MBR: $fs0"
        val out = mutableListOf<String>()
        for (i in 0 until 4) {
            val o = 446 + i * 16
            val type = s0[o + 4].toInt() and 0xFF
            if (type == 0) continue
            val lba = ByteBuffer.wrap(s0, o + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val secs = ByteBuffer.wrap(s0, o + 12, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val mb = (secs * blk) / (1024L * 1024L)
            if (type == 0xEE) {
                out += "P${i + 1}: GPT (добавим в v0.3)"
                continue
            }
            val vbr = readLba(conn, epOut, epIn, 10 + i, lba, blk)
            val fs = vbr?.let { detectFs(it) } ?: "неизвестно"
            out += "P${i + 1}: type=0x%02X | %d МБ | %s".format(type, mb, fs)
        }
        return if (out.isEmpty()) "разделов нет" else out.joinToString("\n")
    }

    private fun detectFs(s: ByteArray): String? {
        if (s.size < 512) return null
        val oem = s.copyOfRange(3, 11).decodeToString()
        if (oem.startsWith("NTFS")) return "NTFS"
        if (oem.startsWith("EXFAT")) return "exFAT"
        if ((s[510].toInt() and 0xFF) != 0x55 || (s[511].toInt() and 0xFF) != 0xAA) return null
        if (s.copyOfRange(82, 87).decodeToString() == "FAT32") return "FAT32"
        if (s.copyOfRange(54, 59).decodeToString() == "FAT16") return "FAT16"
        if (s.copyOfRange(54, 59).decodeToString() == "FAT12") return "FAT12"
        return null
    }

    private fun readLba(
        conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint, tag: Int, lba: Long, blk: Int
    ): ByteArray? {
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(1).put(0).array()
        return xfer(conn, epOut, epIn, tag, cdb, blk)
    }

    private fun xfer(
        conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint,
        tag: Int, cdb: ByteArray, len: Int
    ): ByteArray? {
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(tag).putInt(len)
            .put(0x80.toByte()).put(0).put(cdb.size.toByte()).put(cdb).array()
        if (conn.bulkTransfer(epOut, cbw, cbw.size, 3000) != 31) return null
        val data = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = conn.bulkTransfer(epIn, data, got, len - got, 3000)
            if (n <= 0) return null
            got += n
        }
        val csw = ByteArray(13)
        if (conn.bulkTransfer(epIn, csw, 13, 3000) != 13) return null
        return if (csw[12].toInt() == 0) data else null
    }

    private fun findBot(d: UsbDevice) = (0 until d.interfaceCount)
        .map { d.getInterface(it) }
        .firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                it.interfaceSubclass == 6 && it.interfaceProtocol == 80
        }

    private fun vidPid(d: UsbDevice) = "%04X:%04X".format(d.vendorId, d.productId)
}
