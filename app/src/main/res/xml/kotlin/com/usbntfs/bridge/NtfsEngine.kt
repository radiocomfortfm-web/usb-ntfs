package com.usbntfs.bridge
import com.usbntfs.bridge.NtfsOps.*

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
    private var totalClus = 0L
    private var mftRuns: List<Pair<Long, Long>> = emptyList()
    private var bmpRuns: List<Pair<Long, Long>> = emptyList()
    private val fileCache = LinkedHashMap<Long, Pair<Long, Any>>()

    @Synchronized
    fun reset() {
        try { conn?.releaseInterface(intf); conn?.close() } catch (_: Exception) {}
        conn = null; intf = null; epIn = null; epOut = null
        pLba = -1L; mftRuns = emptyList(); bmpRuns = emptyList(); fileCache.clear()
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
            val cap = rawXfer(c, outEp, inEp, 1, ByteArray(10).also { it[0] = 0x25 }, 8, false)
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
            System.arraycopy(info.second as ByteArray, offset.toInt(), dst, 0, toRead)
            return toRead
        }
        @Suppress("UNCHECKED_CAST")
        val runs = info.second as List<Pair<Long, Long>>
        val clusBytes = (spc * bps).toLong()
        var pos = offset; var written = 0
        while (written < toRead) {
            val vcn = pos / clusBytes; val offInClus = pos % clusBytes
            val run = findRun(runs, vcn) ?: break
            val lcn = run.first + (vcn - run.second)
            val runRemain = (run.third - (vcn - run.second)) * clusBytes - offInClus
            val chunk = (toRead - written).toLong().coerceAtMost(runRemain).coerceAtMost(262144L).toInt()
            val startByte = lcn * clusBytes + offInClus
            val startSec = startByte / blk; val skipFirst = (startByte % blk).toInt()
            val secCnt = ((skipFirst + chunk + blk - 1) / blk).coerceAtLeast(1)
            val raw = readSec(pLba + startSec, secCnt) ?: break
            val copyLen = chunk.coerceAtMost(raw.size - skipFirst)
            if (copyLen <= 0) break
            System.arraycopy(raw, skipFirst, dst, written, copyLen)
            written += copyLen; pos += copyLen
        }
        return written
    }
    @Synchronized
    fun writeAt(ctx: Context, mftId: Long, offset: Long, size: Int, src: ByteArray): Int {
        if (size <= 0 || !ensureOpen(ctx)) return 0
        val rec = readMft(mftId) ?: return 0
        val clusBytes = (spc * bps).toLong()
        val endPos = offset + size
        val neededClus = ((endPos + clusBytes - 1) / clusBytes).coerceAtLeast(1)

        val attrOff = findDataAttr(rec)
        if (attrOff < 0) return 0
        var runs = if (rec[attrOff + 8].toInt() == 0) emptyList()
        else parseRuns(rec, attrOff + le16(rec, attrOff + 32), attrOff + le32(rec, attrOff + 4).toInt())

        val curClus = runs.sumOf { it.second }
        if (neededClus > curClus) {
            val addClus = neededClus - curClus
            val newLcn = allocClusters(addClus) ?: return 0
            runs = mergeRuns(runs, newLcn, addClus)
            if (!updateNonResidentData(rec, attrOff, runs, endPos)) return 0
        } else if (rec[attrOff + 8].toInt() != 0) {
            val oldSize = le64(rec, attrOff + 48)
            if (endPos > oldSize) {
                putLe64(rec, attrOff + 48, endPos)
                putLe64(rec, attrOff + 56, endPos)
                if (!writeMft(mftId, rec)) return 0
            }
        }
        fileCache.remove(mftId)

        var pos = offset; var written = 0
        while (written < size) {
            val vcn = pos / clusBytes; val offInClus = pos % clusBytes
            val run = findRun(runs, vcn) ?: break
            val lcn = run.first + (vcn - run.second)
            val runRemain = (run.third - (vcn - run.second)) * clusBytes - offInClus
            val chunk = (size - written).toLong().coerceAtMost(runRemain).coerceAtMost(262144L).toInt()
            val startByte = lcn * clusBytes + offInClus
            val startSec = startByte / blk; val skipFirst = (startByte % blk).toInt()
            val secCnt = ((skipFirst + chunk + blk - 1) / blk).coerceAtLeast(1)

            val secBuf = if (skipFirst != 0 || (skipFirst + chunk) % blk != 0) {
                readSec(pLba + startSec, secCnt) ?: ByteArray(secCnt * blk)
            } else ByteArray(secCnt * blk)

            System.arraycopy(src, written, secBuf, skipFirst, chunk)
            if (!writeSec(pLba + startSec, secCnt, secBuf)) break
            written += chunk; pos += chunk
        }
        updateFnSize(rec, endPos)
        writeMft(mftId, rec)
        return written
    }

    @Synchronized
    fun createEntry(ctx: Context, parentMft: Long, name: String, isDir: Boolean): NtfsItem? {
        if (!ensureOpen(ctx)) return null
        val newMft = allocMftRecord() ?: return null
        val now = System.currentTimeMillis()
        val ntTime = now * 10000L + 116444736000000000L
        val rec = buildMftRecord(newMft, parentMft, name, isDir, ntTime)
        if (!writeMft(newMft, rec)) return null
        if (!addIndexEntry(parentMft, newMft, name, isDir, ntTime, 0L)) return null
        return NtfsItem(newMft, name, isDir, 0L, now)
    }

    @Synchronized
    fun deleteEntry(ctx: Context, mftId: Long): Boolean {
        if (mftId < 16 || !ensureOpen(ctx)) return false
        val rec = readMft(mftId) ?: return false
        val parentMft = getParentMft(rec)
        val name = getEntryName(rec) ?: return false
        removeIndexEntry(parentMft, name)
        val attrOff = findDataAttr(rec)
        if (attrOff >= 0 && rec[attrOff + 8].toInt() != 0) {
            for ((lcn, clen) in parseRuns(rec, attrOff + le16(rec, attrOff + 32), attrOff + le32(rec, attrOff + 4).toInt())) {
                freeClusters(lcn, clen)
            }
        }
        putLe16(rec, 22, 0)
        fileCache.remove(mftId)
        return writeMft(mftId, rec)
    }

    @Synchronized
    fun renameEntry(ctx: Context, mftId: Long, newName: String): Boolean {
        if (mftId < 16 || !ensureOpen(ctx)) return false
        val rec = readMft(mftId) ?: return false
        val parentMft = getParentMft(rec)
        val oldName = getEntryName(rec) ?: return false
        val isDir = (le16(rec, 22) and 2) != 0
        val sz = getEntrySize(rec)
        val now = System.currentTimeMillis() * 10000L + 116444736000000000L
        removeIndexEntry(parentMft, oldName)
        updateFnName(rec, parentMft, newName, isDir, sz, now)
        writeMft(mftId, rec)
        return addIndexEntry(parentMft, mftId, newName, isDir, now, sz)
    }
    private fun getFileContent(mftId: Long): Pair<Long, Any>? {
        fileCache[mftId]?.let { return it }
        val rec = readMft(mftId) ?: return null
        val allRuns = mutableListOf<Pair<Long, Long>>()
        var totalSize = -1L; var residentData: ByteArray? = null
        val extraMftIds = linkedSetOf<Long>()
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x20) {
                extractAttrData(rec, p, len)?.let { parseAttrList(it, extraMftIds) }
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
        totalClus = le64(vbr, 40) / spc
        mftRuns = getRunsFromMft(0L); bmpRuns = getRunsFromMft(6L)
        return true
    }

    private fun getRunsFromMft(id: Long): List<Pair<Long, Long>> {
        val rec = readMft(id) ?: return emptyList()
        val off = findDataAttr(rec)
        return if (off >= 0 && rec[off + 8].toInt() != 0) parseRuns(rec, off + le16(rec, off + 32), off + le32(rec, off + 4).toInt()) else emptyList()
    }

    private fun readMft(id: Long): ByteArray? {
        val byteOffset = id * recSz; val clusBytes = (spc * bps).toLong()
        val vcn = byteOffset / clusBytes; val offInClus = byteOffset % clusBytes
        val lcn = findRun(mftRuns, vcn)?.let { it.first + (vcn - it.second) } ?: (mftClus + vcn)
        val rec = readSec(pLba + (lcn * clusBytes + offInClus) / blk, recSz / blk) ?: return null
        return if (fixup(rec, "FILE")) rec else null
    }

    private fun writeMft(id: Long, rec: ByteArray): Boolean {
        val copy = rec.copyOf()
        val uOff = le16(copy, 4); val uCnt = le16(copy, 6)
        for (k in 1 until uCnt) {
            val end = k * bps - 2
            if (end + 1 < copy.size) {
                copy[uOff + k * 2] = copy[end]; copy[uOff + k * 2 + 1] = copy[end + 1]
                copy[end] = copy[uOff]; copy[end + 1] = copy[uOff + 1]
            }
        }
        val byteOffset = id * recSz; val clusBytes = (spc * bps).toLong()
        val vcn = byteOffset / clusBytes; val offInClus = byteOffset % clusBytes
        val lcn = findRun(mftRuns, vcn)?.let { it.first + (vcn - it.second) } ?: (mftClus + vcn)
        return writeSec(pLba + (lcn * clusBytes + offInClus) / blk, recSz / blk, copy)
    }

    private fun allocClusters(count: Long): Long? {
        val clusBytes = (spc * bps).toLong(); var found = 0L; var startLcn = -1L
        for ((lcn, clen) in bmpRuns) {
            val secs = (clen * clusBytes) / blk
            for (s in 0 until secs) {
                val b = readSec(pLba + (lcn * clusBytes) / blk + s, 1) ?: return null
                for (i in b.indices) {
                    val v = b[i].toInt() and 0xFF
                    if (v == 0xFF) { found = 0L; startLcn = -1L; continue }
                    for (bit in 0 until 8) {
                        val curLcn = ((s * blk + i) * 8L) + bit
                        if (curLcn >= totalClus) return null
                        if ((v and (1 shl bit)) == 0) {
                            if (found == 0L) startLcn = curLcn
                            if (++found >= count) { setBitmapBits(startLcn, count, true); return startLcn }
                        } else { found = 0L; startLcn = -1L }
                    }
                }
            }
        }
        return null
    }

    private fun freeClusters(startLcn: Long, count: Long) = setBitmapBits(startLcn, count, false)

    private fun setBitmapBits(startLcn: Long, count: Long, used: Boolean) {
        val clusBytes = (spc * bps).toLong()
        var cur = startLcn; val end = startLcn + count
        while (cur < end) {
            val byteIdx = cur / 8; val vcn = byteIdx / clusBytes; val offInClus = (byteIdx % clusBytes).toInt()
            val run = findRun(bmpRuns, vcn) ?: break
            val secLba = pLba + ((run.first + (vcn - run.second)) * clusBytes + offInClus) / blk
            val secOff = offInClus % blk
            val sec = readSec(secLba, 1) ?: break
            while (cur < end && (cur / 8 - byteIdx + secOff) < blk) {
                val bi = (cur / 8 - byteIdx + secOff).toInt(); val bit = (cur % 8).toInt()
                if (used) sec[bi] = (sec[bi].toInt() or (1 shl bit)).toByte()
                else sec[bi] = (sec[bi].toInt() and (1 shl bit).inv()).toByte()
                cur++
            }
            writeSec(secLba, 1, sec)
        }
    }

    private fun allocMftRecord(): Long? {
        val rec0 = readMft(0L) ?: return null
        var p = le16(rec0, 20)
        while (p + 8 <= rec0.size) {
            val t = le32(rec0, p).toInt(); if (t == -1) break
            val len = le32(rec0, p + 4).toInt(); if (len <= 0 || p + len > rec0.size) break
            if (t == 0xB0 && rec0[p + 8].toInt() != 0) {
                val runs = parseRuns(rec0, p + le16(rec0, p + 32), p + len)
                val clusBytes = (spc * bps).toLong()
                for ((lcn, clen) in runs) {
                    val secs = (clen * clusBytes) / blk
                    for (s in 0 until secs) {
                        val b = readSec(pLba + (lcn * clusBytes) / blk + s, 1) ?: return null
                        for (i in b.indices) {
                            val v = b[i].toInt() and 0xFF
                            if (v == 0xFF) continue
                            for (bit in 0 until 8) {
                                val id = ((s * blk + i) * 8L) + bit
                                if (id >= 24 && (v and (1 shl bit)) == 0) {
                                    b[i] = (v or (1 shl bit)).toByte()
                                    writeSec(pLba + (lcn * clusBytes) / blk + s, 1, b)
                                    return id
                                }
                            }
                        }
                    }
                }
            }
            p += len
        }
        return null
    }
}
