package com.usbntfs.bridge

import android.content.Context
import android.hardware.usb.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class NtfsItem(val mftId: Long, val name: String, val isDir: Boolean, val size: Long, val time: Long)

object NtfsEngine {
    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var blk = 512

    private var pLba = -1L; private var bps = 512; private var spc = 8; private var mftClus = 0L; private var recSz = 1024
    private var mftRuns: List<Pair<Long, Long>> = emptyList()
    private val fileCache = LinkedHashMap<Long, Pair<Long, Any>>() // Long to List<Pair<Long,Long>> или ByteArray

    @Synchronized
    fun reset() {
        try { conn?.releaseInterface(intf); conn?.close() } catch (_: Exception) {}
        conn = null; intf = null; epIn = null; epOut = null
        pLba = -1L; mftRuns = emptyList(); fileCache.clear()
    }

    @Synchronized
    private fun ensureOpen(ctx: Context): Boolean {
        if (conn != null && epIn != null && epOut != null) return true
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        for (dev in mgr.deviceList.values) {
            if (!mgr.hasPermission(dev)) continue
            val i = (0 until dev.interfaceCount).map { dev.getInterface(it) }
                .firstOrNull { it.interfaceClass == 8 && it.interfaceSubclass == 6 && it.interfaceProtocol == 80 } ?: continue
            val inEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 128 } ?: continue
            val outEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 0 } ?: continue
            val c = mgr.openDevice(dev) ?: continue
            if (!c.claimInterface(i, true)) { c.close(); continue }
            val cap = rawXfer(c, outEp, inEp, 1, ByteArray(10).also { it[0] = 0x25 }, 8)
            if (cap == null) { c.releaseInterface(i); c.close(); continue }
            val b = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN).apply { int }.int
            if (b !in 512..4096) { c.releaseInterface(i); c.close(); continue }
            conn = c; intf = i; epIn = inEp; epOut = outEp; blk = b
            if (initBpb()) return true
            reset()
        }
        return false
    }

    @Synchronized
    fun listDir(ctx: Context, mftId: Long): List<NtfsItem> {
        if (!ensureOpen(ctx)) return emptyList()
        val rec = readMft(mftId) ?: return emptyList()
        val out = linkedMapOf<String, NtfsItem>()
        var idxBlkSz = spc * bps; var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x90 && rec[p + 8].toInt() == 0) {
                val vOff = p + le16(rec, p + 20); val vEnd = vOff + le32(rec, p + 16).toInt()
                idxBlkSz = le32(rec, vOff + 8).toInt().coerceAtLeast(512)
                parseEntries(rec, vOff + 16 + le32(rec, vOff + 16).toInt(), vEnd, out)
            } else if (t == 0xA0 && rec[p + 8].toInt() != 0) {
                val secPerIdx = idxBlkSz / blk
                for ((lcn, clen) in parseRuns(rec, p + le16(rec, p + 32), p + len)) {
                    val tot = (clen * spc * bps) / blk; var sOff = 0L
                    while (sOff + secPerIdx <= tot) {
                        val ib = readSec(pLba + (lcn * spc * bps) / blk + sOff, secPerIdx)
                        if (ib != null && fixup(ib, "INDX")) parseEntries(ib, 24 + le32(ib, 24).toInt(), ib.size, out)
                        sOff += secPerIdx
                    }
                }
            }
            p += len
        }
        return out.values.filter { !it.name.startsWith("$") && it.name != "." }
            .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    @Synchronized
    fun readAt(ctx: Context, mftId: Long, offset: Long, size: Int, dst: ByteArray): Int {
        if (size <= 0 || !ensureOpen(ctx)) return 0
        val info = getFileContent(mftId) ?: return 0
        val fileSize = info.first
        if (offset >= fileSize) return 0
        val toRead = size.toLong().coerceAtMost(fileSize - offset).toInt()

        if (info.second is ByteArray) {
            val resData = info.second as ByteArray
            System.arraycopy(resData, offset.toInt(), dst, 0, toRead)
            return toRead
        }

        @Suppress("UNCHECKED_CAST")
        val runs = info.second as List<Pair<Long, Long>>
        val clusBytes = (spc * bps).toLong()
        var pos = offset
        var written = 0
        while (written < toRead) {
            val vcn = pos / clusBytes
            val offInClus = pos % clusBytes
            val run = findRun(runs, vcn) ?: break
            val lcn = run.first + (vcn - run.second)
            val runRemainBytes = (run.third - (vcn - run.second)) * clusBytes - offInClus
            val chunkBytes = (toRead - written).toLong().coerceAtMost(runRemainBytes).coerceAtMost(65536L).toInt()
            val startByteOnDisk = lcn * clusBytes + offInClus
            val startSec = startByteOnDisk / blk
            val skipInFirstSec = (startByteOnDisk % blk).toInt()
            val secCount = ((skipInFirstSec + chunkBytes + blk - 1) / blk).coerceAtLeast(1)
            val raw = readSec(pLba + startSec, secCount) ?: break
            val copyLen = chunkBytes.coerceAtMost(raw.size - skipInFirstSec)
            if (copyLen <= 0) break
            System.arraycopy(raw, skipInFirstSec, dst, written, copyLen)
            written += copyLen
            pos += copyLen
        }
        return written
    }

    private fun getFileContent(mftId: Long): Pair<Long, Any>? {
        fileCache[mftId]?.let { return it }
        val rec = readMft(mftId) ?: return null
        val allRuns = mutableListOf<Pair<Long, Long>>()
        var totalSize = -1L
        var residentData: ByteArray? = null

        val extraMftIds = linkedSetOf<Long>()
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x20) { // $ATTRIBUTE_LIST
                val listBytes = extractAttrData(rec, p, len)
                if (listBytes != null) parseAttrList(listBytes, extraMftIds)
            } else if (t == 0x80 && le16(rec, p + 9) == 0) {
                if (rec[p + 8].toInt() == 0) {
                    val sz = le32(rec, p + 16).toInt(); val off = p + le16(rec, p + 20)
                    if (off + sz <= rec.size) { totalSize = sz.toLong(); residentData = rec.copyOfRange(off, off + sz) }
                } else {
                    if (totalSize < 0) totalSize = le64(rec, p + 48)
                    allRuns += parseRuns(rec, p + le16(rec, p + 32), p + len)
                }
            }
            p += len
        }

        for (extId in extraMftIds) {
            if (extId == mftId) continue
            val extRec = readMft(extId) ?: continue
            var ep = le16(extRec, 20)
            while (ep + 8 <= extRec.size) {
                val t = le32(extRec, ep).toInt(); if (t == -1) break
                val len = le32(extRec, ep + 4).toInt(); if (len <= 0 || ep + len > extRec.size) break
                if (t == 0x80 && le16(extRec, ep + 9) == 0 && extRec[ep + 8].toInt() != 0) {
                    if (totalSize < 0) totalSize = le64(extRec, ep + 48)
                    allRuns += parseRuns(extRec, ep + le16(extRec, ep + 32), ep + len)
                }
                ep += len
            }
        }

        val res: Pair<Long, Any>? = when {
            residentData != null -> totalSize to residentData
            totalSize >= 0 && allRuns.isNotEmpty() -> totalSize to allRuns
            else -> null
        }
        if (res != null) {
            if (fileCache.size > 32) fileCache.remove(fileCache.keys.first())
            fileCache[mftId] = res
        }
        return res
    }
    private fun extractAttrData(rec: ByteArray, p: Int, len: Int): ByteArray? {
        if (rec[p + 8].toInt() == 0) {
            val sz = le32(rec, p + 16).toInt(); val off = p + le16(rec, p + 20)
            return if (off + sz <= rec.size) rec.copyOfRange(off, off + sz) else null
        }
        val sz = le64(rec, p + 48).toInt(); if (sz <= 0 || sz > 262144) return null
        val out = ByteArray(sz); var pos = 0; val clusBytes = spc * bps
        for ((lcn, clen) in parseRuns(rec, p + le16(rec, p + 32), p + len)) {
            var curLba = pLba + (lcn * clusBytes) / blk
            var secsLeft = (clen * clusBytes) / blk
            while (secsLeft > 0 && pos < sz) {
                val step = secsLeft.coerceAtMost(32L).toInt()
                val buf = readSec(curLba, step) ?: return null
                val copy = (sz - pos).coerceAtMost(buf.size)
                System.arraycopy(buf, 0, out, pos, copy)
                pos += copy; curLba += step; secsLeft -= step
            }
        }
        return out
    }

    private fun parseAttrList(b: ByteArray, outIds: MutableSet<Long>) {
        var p = 0
        while (p + 26 <= b.size) {
            val type = le32(b, p).toInt()
            val entryLen = le16(b, p + 4)
            if (entryLen < 26 || p + entryLen > b.size) break
            if (type == 0x80) {
                val ref = le64(b, p + 16) and 0x0000FFFFFFFFFFFFL
                if (ref > 0) outIds += ref
            }
            p += entryLen
        }
    }

    private fun findRun(runs: List<Pair<Long, Long>>, targetVcn: Long): Triple<Long, Long, Long>? {
        var curVcn = 0L
        for ((lcn, clen) in runs) {
            if (targetVcn >= curVcn && targetVcn < curVcn + clen) return Triple(lcn, curVcn, clen)
            curVcn += clen
        }
        return null
    }

    private fun initBpb(): Boolean {
        val s0 = readSec(0L, 1) ?: return false
        var target = if (isNtfs(s0)) 0L else -1L
        if (target < 0) {
            val hdr = readSec(1L, 1) ?: return false
            val pL = le64(hdr, 72); val cnt = le32(hdr, 80).toInt().coerceAtMost(32); val esz = le32(hdr, 84).toInt().coerceAtLeast(128)
            for (idx in 0 until cnt) {
                val sec = readSec(pL + (idx * esz) / blk, 1) ?: break
                val first = le64(sec, ((idx * esz) % blk) + 32)
                if (first > 0 && readSec(first, 1)?.let(::isNtfs) == true) { target = first; break }
            }
        }
        if (target < 0) return false
        val vbr = readSec(target, 1) ?: return false
        pLba = target; bps = le16(vbr, 11); spc = vbr[13].toInt() and 0xFF; mftClus = le64(vbr, 48)
        val raw = vbr[64].toInt(); recSz = if (raw < 0) 1 shl (-raw) else raw * spc * bps
        mftRuns = emptyList()
        val mft0 = readMft(0L)
        if (mft0 != null) {
            var p = le16(mft0, 20)
            while (p + 8 <= mft0.size) {
                val t = le32(mft0, p).toInt(); if (t == -1) break
                val len = le32(mft0, p + 4).toInt(); if (len <= 0 || p + len > mft0.size) break
                if (t == 0x80 && mft0[p + 8].toInt() != 0) {
                    mftRuns = parseRuns(mft0, p + le16(mft0, p + 32), p + len)
                    break
                }
                p += len
            }
        }
        return true
    }

    private fun readMft(id: Long): ByteArray? {
        val byteOffset = id * recSz
        val clusBytes = (spc * bps).toLong()
        val targetVcn = byteOffset / clusBytes
        val offsetInClus = byteOffset % clusBytes
        var targetLcn = mftClus + targetVcn
        if (mftRuns.isNotEmpty()) {
            var curVcn = 0L
            for ((lcn, clen) in mftRuns) {
                if (targetVcn >= curVcn && targetVcn < curVcn + clen) {
                    targetLcn = lcn + (targetVcn - curVcn)
                    break
                }
                curVcn += clen
            }
        }
        val lba = pLba + (targetLcn * clusBytes + offsetInClus) / blk
        val rec = readSec(lba, recSz / blk) ?: return null
        return if (fixup(rec, "FILE")) rec else null
    }

    private fun parseEntries(b: ByteArray, start: Int, end: Int, out: MutableMap<String, NtfsItem>) {
        var e = start
        while (e + 16 <= end && e + 16 <= b.size) {
            val eLen = le16(b, e + 8); val mLen = le16(b, e + 10)
            if ((le32(b, e + 12).toInt() and 2) != 0 || eLen < 16 || e + eLen > end) break
            if (mLen >= 66) {
                val nLen = b[e + 80].toInt() and 0xFF; val ns = b[e + 81].toInt() and 0xFF
                if (ns != 2 && e + 82 + nLen * 2 <= e + eLen) {
                    val mftRef = le64(b, e) and 0x0000FFFFFFFFFFFFL
                    val nm = String(b, e + 82, nLen * 2, Charsets.UTF_16LE)
                    val dir = (le32(b, e + 72) and 0x10000000L) != 0L
                    val sz = if (dir) 0L else le64(b, e + 64)
                    val tm = (le64(b, e + 40) - 116444736000000000L) / 10000L
                    out[nm] = NtfsItem(mftRef, nm, dir, sz, if (tm > 0) tm else 0L)
                }
            }
            e += eLen
        }
    }

    private fun parseRuns(b: ByteArray, start: Int, end: Int): List<Pair<Long, Long>> {
        val runs = mutableListOf<Pair<Long, Long>>(); var p = start; var cur = 0L
        while (p < end) {
            val hdr = b[p++].toInt() and 0xFF; if (hdr == 0) break
            val lSz = hdr and 0x0F; val oSz = (hdr ushr 4) and 0x0F
            if (p + lSz + oSz > end || lSz == 0 || oSz == 0) break
            var clen = 0L; for (k in 0 until lSz) clen = clen or ((b[p + k].toLong() and 0xFFL) shl (8 * k)); p += lSz
            var rel = 0L; for (k in 0 until oSz) rel = rel or ((b[p + k].toLong() and 0xFFL) shl (8 * k))
            if ((b[p + oSz - 1].toInt() and 0x80) != 0) for (k in oSz until 8) rel = rel or (0xFFL shl (8 * k)); p += oSz
            cur += rel; runs += cur to clen
        }
        return runs
    }

    private fun fixup(b: ByteArray, sig: String): Boolean {
        if (b.size < 8 || b.copyOfRange(0, 4).decodeToString() != sig) return false
        val uOff = le16(b, 4); val uCnt = le16(b, 6)
        for (k in 1 until uCnt) {
            val end = k * bps - 2
            if (end + 1 < b.size) { b[end] = b[uOff + k * 2]; b[end + 1] = b[uOff + k * 2 + 1] }
        }
        return true
    }

    private fun isNtfs(s: ByteArray) = s.size >= 512 && s.copyOfRange(3, 11).decodeToString().startsWith("NTFS")
    private fun le16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    private fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    private fun le64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long

    private fun readSec(lba: Long, cnt: Int): ByteArray? {
        val c = conn ?: return null; val o = epOut ?: return null; val i = epIn ?: return null
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
        val res = rawXfer(c, o, i, 2, cdb, cnt * blk)
        if (res == null) reset()
        return res
    }

    private fun rawXfer(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, cdb: ByteArray, len: Int): ByteArray? {
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).putInt(0x43425355).putInt(tag).putInt(len).put(0x80.toByte()).put(0).put(cdb.size.toByte()).put(cdb).array()
        if (c.bulkTransfer(o, cbw, 31, 4000) != 31) return null
        val data = ByteArray(len); var got = 0
        while (got < len) { val n = c.bulkTransfer(i, data, got, len - got, 4000); if (n <= 0) return null; got += n }
        val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 4000) != 13) return null
        return if (csw[12].toInt() == 0) data else null
    }
}
