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
    private fun buildMftRecord(id: Long, parentId: Long, name: String, isDir: Boolean, ntTime: Long) =
        NtfsOps.buildMftRecord(id, parentId, name, isDir, ntTime, recSz, bps, spc)

    private fun updateNonResidentData(rec: ByteArray, attrOff: Int, runs: List<Pair<Long, Long>>, sz: Long) =
        NtfsOps.updateNonResidentData(rec, attrOff, runs, sz, spc, bps)

    private fun addIndexEntry(parentMft: Long, childMft: Long, name: String, isDir: Boolean, ntTime: Long, sz: Long = 0L): Boolean {
        val rec = readMft(parentMft) ?: return false
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x90 && rec[p + 8].toInt() == 0) {
                val nameBytes = name.toByteArray(Charsets.UTF_16LE)
                val fnLen = 66 + nameBytes.size
                val entLen = ((16 + fnLen + 7) / 8) * 8
                val used = le32(rec, 24).toInt()
                if (used + entLen > rec.size) return false
                val vOff = p + le16(rec, p + 20)
                val endEnt = vOff + 16 + le32(rec, vOff + 20).toInt() - 16
                System.arraycopy(rec, endEnt, rec, endEnt + entLen, used - endEnt)
                java.util.Arrays.fill(rec, endEnt, endEnt + entLen, 0.toByte())
                putLe64(rec, endEnt, childMft or (1L shl 48))
                putLe16(rec, endEnt + 8, entLen); putLe16(rec, endEnt + 10, fnLen)
                val fn = endEnt + 16
                putLe64(rec, fn, parentMft or (1L shl 48))
                putLe64(rec, fn + 8, ntTime); putLe64(rec, fn + 16, ntTime); putLe64(rec, fn + 24, ntTime); putLe64(rec, fn + 32, ntTime)
                putLe64(rec, fn + 40, sz); putLe64(rec, fn + 48, sz)
                if (isDir) putLe32(rec, fn + 56, 0x10000000L)
                rec[fn + 64] = name.length.toByte(); rec[fn + 65] = 3
                System.arraycopy(nameBytes, 0, rec, fn + 66, nameBytes.size)
                putLe32(rec, p + 4, (len + entLen).toLong())
                putLe32(rec, p + 16, le32(rec, p + 16) + entLen)
                putLe32(rec, vOff + 20, le32(rec, vOff + 20) + entLen)
                putLe32(rec, vOff + 24, le32(rec, vOff + 24) + entLen)
                putLe32(rec, 24, (used + entLen).toLong())
                return writeMft(parentMft, rec)
            }
            p += len
        }
        return false
    }

    private fun removeIndexEntry(parentMft: Long, targetName: String): Boolean {
        val rec = readMft(parentMft) ?: return false
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x90 && rec[p + 8].toInt() == 0) {
                val vOff = p + le16(rec, p + 20)
                var e = vOff + 16 + le32(rec, vOff + 16).toInt()
                val vEnd = vOff + le32(rec, p + 16).toInt()
                while (e + 16 <= vEnd) {
                    val eLen = le16(rec, e + 8); val mLen = le16(rec, e + 10)
                    if ((le32(rec, e + 12).toInt() and 2) != 0 || eLen < 16) break
                    if (mLen >= 66) {
                        val nLen = rec[e + 80].toInt() and 0xFF
                        val nm = String(rec, e + 82, nLen * 2, Charsets.UTF_16LE)
                        if (nm == targetName) {
                            val used = le32(rec, 24).toInt()
                            System.arraycopy(rec, e + eLen, rec, e, used - (e + eLen))
                            putLe32(rec, p + 4, (len - eLen).toLong())
                            putLe32(rec, p + 16, le32(rec, p + 16) - eLen)
                            putLe32(rec, vOff + 20, le32(rec, vOff + 20) - eLen)
                            putLe32(rec, vOff + 24, le32(rec, vOff + 24) - eLen)
                            putLe32(rec, 24, (used - eLen).toLong())
                            return writeMft(parentMft, rec)
                        }
                    }
                    e += eLen
                }
            }
            p += len
        }
        return false
    }

    private fun extractAttrData(rec: ByteArray, p: Int, len: Int): ByteArray? {
        if (rec[p + 8].toInt() == 0) {
            val sz = le32(rec, p + 16).toInt(); val off = p + le16(rec, p + 20)
            return if (off + sz <= rec.size) rec.copyOfRange(off, off + sz) else null
        }
        val sz = le64(rec, p + 48).toInt(); if (sz <= 0 || sz > 262144) return null
        val out = ByteArray(sz); var pos = 0; val clusBytes = spc * bps
        for ((lcn, clen) in parseRuns(rec, p + le16(rec, p + 32), p + len)) {
            var curLba = pLba + (lcn * clusBytes) / blk; var secsLeft = (clen * clusBytes) / blk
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
            val type = le32(b, p).toInt(); val entryLen = le16(b, p + 4)
            if (entryLen < 26 || p + entryLen > b.size) break
            if (type == 0x80) { val ref = le64(b, p + 16) and 0x0000FFFFFFFFFFFFL; if (ref > 0) outIds += ref }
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

    private fun readSec(lba: Long, cnt: Int): ByteArray? {
        val c = conn ?: return null; val o = epOut ?: return null; val i = epIn ?: return null
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
        val res = rawXfer(c, o, i, 2, cdb, cnt * blk, false)
        if (res == null) reset()
        return res
    }

    private fun writeSec(lba: Long, cnt: Int, data: ByteArray): Boolean {
        val c = conn ?: return false; val o = epOut ?: return false; val i = epIn ?: return false
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).put(0x2A).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
        val res = rawXfer(c, o, i, 3, cdb, data.size, true, data)
        if (res == null) { reset(); return false }
        return true
    }
}
