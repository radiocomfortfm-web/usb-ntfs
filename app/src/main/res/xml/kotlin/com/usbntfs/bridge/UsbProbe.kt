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
        detectFs(s0)?.let { return "без MBR: $it" }
        val out = mutableListOf<String>()
        for (i in 0 until 4) {
            val o = 446 + i * 16
            val type = s0[o + 4].toInt() and 0xFF
            if (type == 0) continue
            if (type == 0xEE) return inspectGpt(conn, epOut, epIn, blk)
            val lba = le32(s0, o + 8)
            val secs = le32(s0, o + 12)
            val mb = (secs * blk) / (1024L * 1024L)
            val fs = readLba(conn, epOut, epIn, 10 + i, lba, blk)?.let { detectFs(it) } ?: "неизвестно"
            out += "P${i + 1}: type=0x%02X | %d МБ | %s".format(type, mb, fs)
        }
        return if (out.isEmpty()) "разделов нет" else out.joinToString("\n")
    }

    private fun inspectGpt(
        conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint, blk: Int
    ): String {
        val hdr = readLba(conn, epOut, epIn, 20, 1L, blk) ?: return "GPT: LBA1 не читается"
        if (hdr.copyOfRange(0, 8).decodeToString() != "EFI PART") return "GPT: битый заголовок"
        val partLba = le64(hdr, 72)
        val count = le32(hdr, 80).toInt().coerceAtMost(128)
        val entrySize = le32(hdr, 84).toInt()
        if (entrySize < 128) return "GPT: странный entrySize=$entrySize"

        val perSec = blk / entrySize
        val out = mutableListOf<String>()
        var tag = 30
        var cachedLba = -1L
        var sec: ByteArray? = null

        for (i in 0 until count) {
            val targetLba = partLba + (i / perSec)
            if (targetLba != cachedLba) {
                sec = readLba(conn, epOut, epIn, tag++, targetLba, blk) ?: break
                cachedLba = targetLba
            }
            val off = (i % perSec) * entrySize
            val s = sec ?: break
            if ((0 until 16).all { s[off + it].toInt() == 0 }) continue
            val first = le64(s, off + 32)
            val last = le64(s, off + 40)
            if (last < first) continue
            val mb = ((last - first + 1L) * blk) / (1024L * 1024L)
            val fs = readLba(conn, epOut, epIn, tag++, first, blk)?.let { detectFs(it) } ?: "неизвестно"
            out += "GPT#${out.size + 1}: LBA=$first | $mb МБ | $fs"
        }
        return if (out.isEmpty()) "GPT: разделов нет" else out.joinToString("\n")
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

    private fun le32(b: ByteArray, o: Int) =
        ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

    private fun le64(b: ByteArray, o: Int) =
        ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long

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
