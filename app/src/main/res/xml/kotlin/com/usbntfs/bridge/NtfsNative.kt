package com.usbntfs.bridge

import android.content.Context
import android.hardware.usb.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

object NtfsNative {
    init { System.loadLibrary("ntfsbridge") }

    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var blk = 512
    private var mounted = false

    external fun nativeMount(partOffset: Long, partSize: Long): Boolean
    external fun nativeUnmount()
    external fun nativeListDir(path: String): ArrayList<String>
    external fun nativeReadAt(path: String, offset: Long, size: Int, dst: ByteArray): Int
    external fun nativeWriteAt(path: String, offset: Long, size: Int, src: ByteArray): Int
    external fun nativeCreate(parentPath: String, name: String, isDir: Boolean): Boolean
    external fun nativeDelete(parentPath: String, name: String, fullPath: String): Boolean

    @Synchronized
    fun unmount() {
        if (mounted) { try { nativeUnmount() } catch (_: Exception) {} }
        mounted = false
        try { conn?.releaseInterface(intf); conn?.close() } catch (_: Exception) {}
        conn = null; intf = null; epIn = null; epOut = null
    }

    @Synchronized
    fun ensureMounted(ctx: Context): Boolean {
        if (mounted && conn != null) return true
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        for (dev in mgr.deviceList.values) {
            if (!mgr.hasPermission(dev)) continue
            val i = (0 until dev.interfaceCount).map { dev.getInterface(it) }
                .firstOrNull { it.interfaceClass == 8 && it.interfaceSubclass == 6 && it.interfaceProtocol == 80 } ?: continue
            val inEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 128 } ?: continue
            val outEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 0 } ?: continue
            val c = mgr.openDevice(dev) ?: continue
            if (!c.claimInterface(i, true)) { c.close(); continue }
            val cap = xfer(c, outEp, inEp, 1, ByteArray(10).also { it[0] = 0x25 }, 8, false)
            if (cap == null) { c.releaseInterface(i); c.close(); continue }
            val bb = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN)
            val maxLba = bb.int.toLong() and 0xFFFFFFFFL
            val b = bb.int
            if (b !in 512..4096) { c.releaseInterface(i); c.close(); continue }
            conn = c; intf = i; epIn = inEp; epOut = outEp; blk = b

            val part = findNtfsPartition(maxLba + 1)
            if (part != null && nativeMount(part.first, part.second)) {
                mounted = true
                return true
            }
            unmount()
        }
        return false
    }

    private fun findNtfsPartition(totalSectors: Long): Pair<Long, Long>? {
        val s0 = ByteArray(blk)
        if (readBytes(0L, blk, s0) != blk) return null
        if (isNtfs(s0)) return 0L to (totalSectors * blk)
        val hdr = ByteArray(blk)
        if (readBytes(blk.toLong(), blk, hdr) == blk && String(hdr, 0, 8) == "EFI PART") {
            val pLba = le64(hdr, 72)
            val cnt = le32(hdr, 80).toInt().coerceAtMost(32)
            val esz = le32(hdr, 84).toInt().coerceAtLeast(128)
            for (idx in 0 until cnt) {
                val sec = ByteArray(blk)
                if (readBytes((pLba + (idx * esz) / blk) * blk, blk, sec) != blk) break
                val off = (idx * esz) % blk
                val first = le64(sec, off + 32)
                val last = le64(sec, off + 40)
                if (first > 0 && last > first) {
                    val vbr = ByteArray(blk)
                    if (readBytes(first * blk, blk, vbr) == blk && isNtfs(vbr)) {
                        return (first * blk) to ((last - first + 1) * blk)
                    }
                }
            }
        }
        for (p in 0 until 4) {
            val off = 446 + p * 16
            val lba = le32(s0, off + 8)
            val secs = le32(s0, off + 12)
            if (lba > 0 && secs > 0) {
                val vbr = ByteArray(blk)
                if (readBytes(lba * blk, blk, vbr) == blk && isNtfs(vbr)) {
                    return (lba * blk) to (secs * blk)
                }
            }
        }
        return null
    }

    fun readBytes(offset: Long, size: Int, dst: ByteArray): Int {
        val c = conn ?: return -1; val o = epOut ?: return -1; val i = epIn ?: return -1
        if (size <= 0) return 0
        val startSec = offset / blk
        val skip = (offset % blk).toInt()
        var done = 0
        var curSec = startSec
        var curSkip = skip
        while (done < size) {
            val need = size - done
            val stepSec = ((curSkip + need + blk - 1) / blk).coerceAtMost(256).coerceAtLeast(1)
            val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
                .put(0x28).put(0).putInt(curSec.toInt()).put(0).putShort(stepSec.toShort()).put(0).array()
            val raw = xfer(c, o, i, 2, cdb, stepSec * blk, false) ?: return if (done > 0) done else -1
            val take = need.coerceAtMost(raw.size - curSkip)
            System.arraycopy(raw, curSkip, dst, done, take)
            done += take
            curSec += stepSec
            curSkip = 0
        }
        return done
    }

    fun writeBytes(offset: Long, size: Int, src: ByteArray): Int {
        val c = conn ?: return -1; val o = epOut ?: return -1; val i = epIn ?: return -1
        if (size <= 0) return 0
        val startSec = offset / blk
        val skip = (offset % blk).toInt()
        var done = 0
        var curSec = startSec
        var curSkip = skip
        while (done < size) {
            val need = size - done
            val stepSec = ((curSkip + need + blk - 1) / blk).coerceAtMost(256).coerceAtLeast(1)
            val buf = if (curSkip != 0 || (curSkip + need) < stepSec * blk) {
                val tmp = ByteArray(stepSec * blk)
                if (readBytes(curSec * blk, tmp.size, tmp) != tmp.size) return if (done > 0) done else -1
                tmp
            } else ByteArray(stepSec * blk)
            val take = need.coerceAtMost(buf.size - curSkip)
            System.arraycopy(src, done, buf, curSkip, take)
            val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
                .put(0x2A).put(0).putInt(curSec.toInt()).put(0).putShort(stepSec.toShort()).put(0).array()
            if (xfer(c, o, i, 3, cdb, buf.size, true, buf) == null) return if (done > 0) done else -1
            done += take
            curSec += stepSec
            curSkip = 0
        }
        return done
    }

    private fun xfer(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, cdb: ByteArray, len: Int, isOut: Boolean, outData: ByteArray? = null): ByteArray? {
        val flags = if (isOut) 0x00.toByte() else 0x80.toByte()
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(tag).putInt(len).put(flags).put(0).put(cdb.size.toByte()).put(cdb).array()
        if (c.bulkTransfer(o, cbw, 31, 4000) != 31) return null
        if (isOut) {
            var sent = 0
            while (sent < len) { val n = c.bulkTransfer(o, outData!!, sent, len - sent, 4000); if (n <= 0) return null; sent += n }
        } else {
            val data = ByteArray(len); var got = 0
            while (got < len) { val n = c.bulkTransfer(i, data, got, len - got, 4000); if (n <= 0) return null; got += n }
            val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 4000) != 13) return null
            return if (csw[12].toInt() == 0) data else null
        }
        val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 4000) != 13) return null
        return if (csw[12].toInt() == 0) ByteArray(0) else null
    }

    private fun isNtfs(s: ByteArray) = s.size >= 512 && s.copyOfRange(3, 11).decodeToString().startsWith("NTFS")
    private fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    private fun le64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long
}
