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
            bb.int
            val blk = bb.int
            val ntfs = findNtfsLba(conn, epOut, epIn, blk) ?: return "${vidPid(dev)} | $name | NTFS не найден"
            val items = ntfsRoot(conn, epOut, epIn, ntfs, blk)
            return "${vidPid(dev)} | $name | NTFS LBA=$ntfs\n" +
                if (items.isEmpty()) "корень пуст" else items.joinToString("\n")
        } finally {
            conn.releaseInterface(intf)
            conn.close()
        }
    }

    private fun findNtfsLba(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, blk: Int): Long? {
        val s0 = readSec(c, o, i, 3, 0L, 1, blk) ?: return null
        if (isNtfs(s0)) return 0L
        for (p in 0 until 4) {
            val off = 446 + p * 16
            val t = s0[off + 4].toInt() and 0xFF
            if (t == 0) continue
            if (t == 0xEE) return findGptNtfs(c, o, i, blk)
            val lba = le32(s0, off + 8)
            if (readSec(c, o, i, 10 + p, lba, 1, blk)?.let(::isNtfs) == true) return lba
        }
        return null
    }

    private fun findGptNtfs(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, blk: Int): Long? {
        val hdr = readSec(c, o, i, 20, 1L, 1, blk) ?: return null
        val pLba = le64(hdr, 72)
        val cnt = le32(hdr, 80).toInt().coerceAtMost(32)
        val esz = le32(hdr, 84).toInt().coerceAtLeast(128)
        for (idx in 0 until cnt) {
            val sec = readSec(c, o, i, 30 + idx, pLba + (idx * esz) / blk, 1, blk) ?: break
            val off = (idx * esz) % blk
            if ((0 until 16).all { sec[off + it].toInt() == 0 }) continue
            val first = le64(sec, off + 32)
            if (readSec(c, o, i, 70 + idx, first, 1, blk)?.let(::isNtfs) == true) return first
        }
        return null
    }

    private fun ntfsRoot(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, pLba: Long, blk: Int): List<String> {
        val vbr = readSec(c, o, i, 90, pLba, 1, blk) ?: return emptyList()
        val bps = le16(vbr, 11)
        val spc = vbr[13].toInt() and 0xFF
        val mft = le64(vbr, 48)
        val raw = vbr[64].toInt()
        val recSz = if (raw < 0) 1 shl (-raw) else raw * spc * bps
        val rec = readSec(c, o, i, 91, pLba + (mft * spc * bps + 5L * recSz) / blk, recSz / blk, blk) ?: return emptyList()
        if (!fixup(rec, "FILE", bps)) return emptyList()

        val out = linkedSetOf<String>()
        var idxBlkSz = spc * bps
        var tag = 100
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x90 && rec[p + 8].toInt() == 0) {
                val vOff = p + le16(rec, p + 20); val vEnd = vOff + le32(rec, p + 16).toInt()
                idxBlkSz = le32(rec, vOff + 8).toInt().coerceAtLeast(512)
                parseEntries(rec, vOff + 16 + le32(rec, vOff + 16).toInt(), vEnd, out)
            } else if (t == 0xA0 && rec[p + 8].toInt() != 0) {
                val runsOff = p + le16(rec, p + 32)
                val secPerIdx = idxBlkSz / blk
                for ((lcn, clen) in parseRuns(rec, runsOff, p + len)) {
                    val totalSec = (clen * spc * bps) / blk
                    var sOff = 0L
                    while (sOff + secPerIdx <= totalSec) {
                        val ib = readSec(c, o, i, tag++, pLba + (lcn * spc * bps) / blk + sOff, secPerIdx, blk)
                        if (ib != null && fixup(ib, "INDX", bps)) {
                            parseEntries(ib, 24 + le32(ib, 24).toInt(), ib.size, out)
                        }
                        sOff += secPerIdx
                    }
                }
            }
            p += len
        }
        return out.sorted()
    }

    private fun parseRuns(b: ByteArray, start: Int, end: Int): List<Pair<Long, Long>> {
        val runs = mutableListOf<Pair<Long, Long>>()
        var p = start; var curLcn = 0L
        while (p < end) {
            val hdr = b[p++].toInt() and 0xFF; if (hdr == 0) break
            val lenSz = hdr and 0x0F; val offSz = (hdr ushr 4) and 0x0F
            if (p + lenSz + offSz > end || lenSz == 0 || offSz == 0) break
            var clen = 0L; for (k in 0 until lenSz) clen = clen or ((b[p + k].toLong() and 0xFFL) shl (8 * k))
            p += lenSz
            var rel = 0L; for (k in 0 until offSz) rel = rel or ((b[p + k].toLong() and 0xFFL) shl (8 * k))
            if ((b[p + offSz - 1].toInt() and 0x80) != 0) for (k in offSz until 8) rel = rel or (0xFFL shl (8 * k))
            p += offSz
            curLcn += rel
            runs += curLcn to clen
        }
        return runs
    }

    private fun parseEntries(b: ByteArray, start: Int, end: Int, out: MutableSet<String>) {
        var e = start
        while (e + 16 <= end && e + 16 <= b.size) {
            val eLen = le16(b, e + 8); val mLen = le16(b, e + 10)
            if ((le32(b, e + 12).toInt() and 2) != 0 || eLen < 16 || e + eLen > end) break
            if (mLen >= 66) {
                val nLen = b[e + 80].toInt() and 0xFF; val ns = b[e + 81].toInt() and 0xFF
                if (ns != 2 && e + 82 + nLen * 2 <= e + eLen) {
                    val nm = String(b, e + 82, nLen * 2, Charsets.UTF_16LE)
                    val dir = (le32(b, e + 72) and 0x10000000L) != 0L
                    if (!nm.startsWith("$") && nm != ".") out += if (dir) "[$nm]" else nm
                }
            }
            e += eLen
        }
    }

    private fun fixup(b: ByteArray, sig: String, bps: Int): Boolean {
        if (b.size < 8 || b.copyOfRange(0, 4).decodeToString() != sig) return false
        val usaOff = le16(b, 4); val usaCnt = le16(b, 6)
        for (k in 1 until usaCnt) {
            val end = k * bps - 2
            if (end + 1 < b.size) { b[end] = b[usaOff + k * 2]; b[end + 1] = b[usaOff + k * 2 + 1] }
        }
        return true
    }

    private fun isNtfs(s: ByteArray) = s.size >= 512 && s.copyOfRange(3, 11).decodeToString().startsWith("NTFS")
    private fun le16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    private fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    private fun le64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long

    private fun readSec(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, lba: Long, cnt: Int, blk: Int): ByteArray? {
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
        return xfer(c, o, i, tag, cdb, cnt * blk)
    }

    private fun xfer(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, cdb: ByteArray, len: Int): ByteArray? {
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).putInt(0x43425355).putInt(tag).putInt(len).put(0x80.toByte()).put(0).put(cdb.size.toByte()).put(cdb).array()
        if (c.bulkTransfer(o, cbw, 31, 3000) != 31) return null
        val data = ByteArray(len); var got = 0
        while (got < len) { val n = c.bulkTransfer(i, data, got, len - got, 3000); if (n <= 0) return null; got += n }
        val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 3000) != 13) return null
        return if (csw[12].toInt() == 0) data else null
    }

    private fun findBot(d: UsbDevice) = (0 until d.interfaceCount).map { d.getInterface(it) }
        .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && it.interfaceSubclass == 6 && it.interfaceProtocol == 80 }
    private fun vidPid(d: UsbDevice) = "%04X:%04X".format(d.vendorId, d.productId)
}
