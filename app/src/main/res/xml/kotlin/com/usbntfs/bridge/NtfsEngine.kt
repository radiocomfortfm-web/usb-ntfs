package com.usbntfs.bridge

import android.content.Context
import android.hardware.usb.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class NtfsItem(val mftId: Long, val name: String, val isDir: Boolean, val size: Long)

object NtfsEngine {
    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var blk = 512
    private var partSec = 0L
    private var secPerClus = 8
    private var mftRecSize = 1024
    private var mftRuns: List<Pair<Long, Long>> = emptyList()
    private var bmpRuns: List<Pair<Long, Long>> = emptyList()
    var lastErr = ""
    private var tagSeq = 1

    @Synchronized
    fun reset() {
        try { conn?.releaseInterface(intf); conn?.close() } catch (_: Exception) {}
        conn = null; intf = null; epIn = null; epOut = null
        partSec = 0L; mftRuns = emptyList(); bmpRuns = emptyList()
    }

    @Synchronized
    private fun ensureOpen(ctx: Context): Boolean {
        if (conn != null && partSec > 0 && mftRuns.isNotEmpty()) return true
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        for (dev in mgr.deviceList.values) {
            if (!mgr.hasPermission(dev)) { lastErr += "no_perm(${dev.productName}); "; continue }
            val i = (0 until dev.interfaceCount).map { dev.getInterface(it) }
                .firstOrNull { it.interfaceClass == 8 && it.interfaceSubclass == 6 && it.interfaceProtocol == 80 } ?: continue
            val inEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 128 } ?: continue
            val outEp = (0 until i.endpointCount).map { i.getEndpoint(it) }.firstOrNull { it.type == 2 && it.direction == 0 } ?: continue
            val c = mgr.openDevice(dev) ?: continue
            if (!c.claimInterface(i, true)) { lastErr += "no_claim(${dev.productName}); "; c.close(); continue }
            xfer(c, outEp, inEp, 1, byteArrayOf(0x12, 0, 0, 0, 36, 0), 36, false)
            val cap = xfer(c, outEp, inEp, 2, ByteArray(10).also { it[0] = 0x25 }, 8, false)
            if (cap == null) { lastErr += "no_cap(${dev.productName}); "; c.releaseInterface(i); c.close(); continue }
            val bb = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN)
            bb.int
            val b = bb.int
            if (b !in 512..4096) { c.releaseInterface(i); c.close(); continue }
            conn = c; intf = i; epIn = inEp; epOut = outEp; blk = b
            if (initBpb()) return true
            reset()
        }
        val list = mgr.deviceList.values.joinToString { "${it.productName}[${(0 until it.interfaceCount).map { k -> "${it.getInterface(k).interfaceClass}/${it.getInterface(k).interfaceProtocol}" }}]" }
        lastErr += " | $list"
        return false

    }

    private fun initBpb(): Boolean {
        val s0 = readSec(0, 1) ?: return false
        var start = -1L
        if (isNtfs(s0)) start = 0L
        else {
            for (p in 0 until 4) {
                val off = 446 + p * 16
                val t = s0[off + 4].toInt() and 0xFF
                if (t == 0) continue
                if (t == 0xEE) {
                    val hdr = readSec(1, 1) ?: break
                    val pLba = le64(hdr, 72)
                    val cnt = le32(hdr, 80).toInt().coerceAtMost(32)
                    val esz = le32(hdr, 84).toInt().coerceAtLeast(128)
                    for (idx in 0 until cnt) {
                        val sec = readSec(pLba + (idx * esz) / blk, 1) ?: break
                        val eOff = (idx * esz) % blk
                        if ((0 until 16).all { sec[eOff + it].toInt() == 0 }) continue
                        val first = le64(sec, eOff + 32)
                        if (readSec(first, 1)?.let { isNtfs(it) } == true) { start = first; break }
                    }
                    break
                }
                val lba = le32(s0, off + 8)
                if (readSec(lba, 1)?.let { isNtfs(it) } == true) { start = lba; break }
            }
        }

        if (start < 0) { lastErr = "no_ntfs_part blk=$blk"; return false }
        val vbr = readSec(start, 1) ?: return false
        val bps = le16(vbr, 11).coerceAtLeast(512)
        val spc = vbr[13].toInt() and 0xFF
        val mftClus = le64(vbr, 48)
        val rawRec = vbr[64].toInt()
        mftRecSize = if (rawRec < 0) (1 shl -rawRec) else rawRec * spc * bps
        partSec = start
        secPerClus = (spc * bps) / blk
        val mft0 = readSec(partSec + mftClus * secPerClus, (mftRecSize + blk - 1) / blk) ?: return false
        fixup(mft0)
        mftRuns = getRuns(mft0)
        bmpRuns = getRunsFromMft(6L)
        return mftRuns.isNotEmpty()
    }

    @Synchronized
    fun listDir(ctx: Context, dirId: Long): List<NtfsItem> {
        if (!ensureOpen(ctx)) return emptyList()
              var rec = readMft(dirId)
        if (rec == null) {
            reset()
            if (!ensureOpen(ctx)) return emptyList()
            rec = readMft(dirId) ?: return emptyList()
        }
        val items = LinkedHashMap<Long, NtfsItem>()
        val extra = linkedSetOf<Long>()
        var idxRuns = emptyList<Pair<Long, Long>>()
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x20) extractAttrData(rec, p, len)?.let { parseAttrList(it, extra) }
            else if (t == 0x90) parseIndexEntries(rec, p + le16(rec, p + 20) + 16, p + len, items)
            else if (t == 0xA0 && rec[p + 8].toInt() != 0) idxRuns = parseRuns(rec, p + le16(rec, p + 32), p + len)
            p += len
        }
        for (extId in extra) {
            if (extId == dirId) continue
            val extRec = readMft(extId) ?: continue
            var ep = le16(extRec, 20)
            while (ep + 8 <= extRec.size) {
                val t = le32(extRec, ep).toInt(); if (t == -1) break
                val len = le32(extRec, ep + 4).toInt(); if (len <= 0 || ep + len > extRec.size) break
                if (t == 0x90) parseIndexEntries(extRec, ep + le16(extRec, ep + 20) + 16, ep + len, items)
                else if (t == 0xA0 && extRec[ep + 8].toInt() != 0) idxRuns = idxRuns + parseRuns(extRec, ep + le16(extRec, ep + 32), ep + len)
                ep += len
            }
        }
        for ((lcn, cnt) in idxRuns) {
            val raw = readSec(partSec + lcn * secPerClus, (cnt * secPerClus).toInt().coerceAtMost(256)) ?: continue
            var off = 0
            while (off + 40 <= raw.size) {
                if (String(raw, off, 4) == "INDX") {
                    val blkBuf = raw.copyOfRange(off, (off + 4096).coerceAtMost(raw.size))
                    fixup(blkBuf)
                    val startEntries = 24 + le32(blkBuf, 24).toInt()
                    val endEntries = (24 + le32(blkBuf, 28).toInt()).coerceAtMost(blkBuf.size)
                    parseIndexEntries(blkBuf, startEntries, endEntries, items)

                }
                off += 4096
            }
        }
        return items.values.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    private fun parseIndexEntries(buf: ByteArray, start: Int, end: Int, out: MutableMap<Long, NtfsItem>) {
        var o = start
        while (o + 16 <= end) {
            val mref = le64(buf, o) and 0x0000FFFFFFFFFFFFL
            val elen = le16(buf, o + 8)
            val flags = le16(buf, o + 12)
            if (elen < 16 || o + elen > end) break
            if ((flags and 2) != 0) break
            if (mref >= 24 && o + 82 <= end) {
                val nlen = buf[o + 80].toInt() and 0xFF
                val nspace = buf[o + 81].toInt() and 0xFF
                val fflags = le32(buf, o + 72)
                if (nspace != 2 && o + 82 + nlen * 2 <= end) {
                    val name = String(buf, o + 82, nlen * 2, Charsets.UTF_16LE)
                    if (!name.startsWith("$") && name != "." && name != "..") {
                        val isDir = (fflags and 0x10000000L) != 0L
                        val sz = if (isDir) 0L else le64(buf, o + 64)
                        out[mref] = NtfsItem(mref, name, isDir, sz)
                    }
                }
            }
            o += elen
        }
    }
    @Synchronized
    fun createEntry(ctx: Context, parentId: Long, name: String, isDir: Boolean): NtfsItem? {
        if (!ensureOpen(ctx)) return null
        val mftId = allocMftRecord() ?: return null
        val rec = NtfsOps.buildMftRecord(mftId, parentId, name, isDir, mftRecSize)
        applyFixup(rec)
        if (!writeMft(mftId, rec)) return null
        if (!addIndexEntry(parentId, mftId, name, isDir)) return null
        return NtfsItem(mftId, name, isDir, 0L)
    }

    @Synchronized
    fun deleteEntry(ctx: Context, parentId: Long, mftId: Long): Boolean {
        if (!ensureOpen(ctx)) return false
        val rec = readMft(mftId) ?: return false
        NtfsOps.put16(rec, 22, 0)
        applyFixup(rec)
        writeMft(mftId, rec)
        markMftBit(mftId, false)
        return removeIndexEntry(parentId, mftId)
    }

    @Synchronized
    fun readAt(ctx: Context, mftId: Long, offset: Long, size: Int, dst: ByteArray): Int {
        if (!ensureOpen(ctx) || size <= 0) return 0
        val rec = readMft(mftId) ?: return 0
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x80 && le16(rec, p + 9) == 0) {
                if (rec[p + 8].toInt() == 0) {
                    val dOff = p + le16(rec, p + 20)
                    val dSize = le32(rec, p + 16).toInt()
                    if (offset >= dSize) return 0
                    val n = size.coerceAtMost(dSize - offset.toInt())
                    System.arraycopy(rec, dOff + offset.toInt(), dst, 0, n)
                    return n
                } else {
                    val fileSize = le64(rec, p + 48)
                    if (offset >= fileSize) return 0
                    val toRead = size.coerceAtMost((fileSize - offset).toInt())
                    return readFromRuns(parseRuns(rec, p + le16(rec, p + 32), p + len), offset, toRead, dst)
                }
            }
            p += len
        }
        return 0
    }
    @Synchronized
    fun writeAt(ctx: Context, mftId: Long, offset: Long, size: Int, src: ByteArray): Int {
        if (!ensureOpen(ctx) || size <= 0) return 0
        val rec = readMft(mftId) ?: return 0
        val clusBytes = secPerClus * blk
        val runs = getRuns(rec).toMutableList()
        val endPos = offset + size
        val needClus = (endPos + clusBytes - 1) / clusBytes
        val haveClus = runs.sumOf { it.second }
        if (needClus > haveClus) {
            val add = allocClusters(needClus - haveClus) ?: return 0
            runs.addAll(add)
            if (!NtfsOps.updateNonResidentData(rec, endPos, runs, clusBytes)) return 0
            applyFixup(rec)
            if (!writeMft(mftId, rec)) return 0
        }
        var written = 0
        var curOff = offset
        var vcn = 0L
        for ((lcn, cnt) in runs) {
            val rStart = vcn * clusBytes
            val rEnd = (vcn + cnt) * clusBytes
            if (curOff < rEnd && written < size) {
                val rel = curOff - rStart
                val step = (size - written).coerceAtMost((rEnd - curOff).toInt())
                val startSec = partSec + lcn * secPerClus + (rel / blk)
                val secOff = (rel % blk).toInt()
                val secCnt = (secOff + step + blk - 1) / blk
                val buf = if (secOff != 0 || (secOff + step) < secCnt * blk) {
                    readSec(startSec, secCnt) ?: ByteArray(secCnt * blk)
                } else ByteArray(secCnt * blk)
                System.arraycopy(src, written, buf, secOff, step)
                if (!writeSec(startSec, buf)) break
                written += step
                curOff += step
            }
            vcn += cnt
        }
        return written
    }

    private fun addIndexEntry(parentId: Long, childId: Long, name: String, isDir: Boolean): Boolean {
        val rec = readMft(parentId) ?: return false
        val u16 = name.toByteArray(Charsets.UTF_16LE)
        val elen = (82 + u16.size + 7) and -8
        val entry = ByteArray(elen)
        NtfsOps.put64(entry, 0, childId or (1L shl 48))
        NtfsOps.put16(entry, 8, elen)
        NtfsOps.put16(entry, 10, 66 + u16.size)
        NtfsOps.put64(entry, 16, parentId or (1L shl 48))
        val now = (System.currentTimeMillis() + 11644473600000L) * 10000L
        for (i in 0..3) NtfsOps.put64(entry, 24 + i * 8, now)
        NtfsOps.put32(entry, 72, if (isDir) 0x10000000L else 0x20L)
        entry[80] = name.length.toByte()
        entry[81] = 1
        u16.copyInto(entry, 82)

        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0) break
            if (t == 0xA0 && rec[p + 8].toInt() != 0) {
                val idxRuns = parseRuns(rec, p + le16(rec, p + 32), p + len)
                for ((lcn, cnt) in idxRuns) {
                    val raw = readSec(partSec + lcn * secPerClus, (cnt * secPerClus).toInt().coerceAtMost(64)) ?: continue
                    var off = 0
                    while (off + 4096 <= raw.size) {
                        if (String(raw, off, 4) == "INDX") {
                            val blkBuf = raw.copyOfRange(off, off + 4096)
                            fixup(blkBuf)
                            val used = le32(blkBuf, 28).toInt()
                            val alloc = le32(blkBuf, 32).toInt()
                            if (24 + used + elen <= alloc) {
                                var endPos = 24 + le32(blkBuf, 24).toInt()
                                while (endPos + 16 <= 24 + used) {
                                    val flags = le16(blkBuf, endPos + 12)
                                    val elenCur = le16(blkBuf, endPos + 8)
                                    if ((flags and 2) != 0) break
                                    if (elenCur < 16) return false
                                    endPos += elenCur
                                }
                                val tailLen = (24 + used) - endPos
                                val tail = blkBuf.copyOfRange(endPos, endPos + tailLen)
                                entry.copyInto(blkBuf, endPos)
                                tail.copyInto(blkBuf, endPos + elen)
                                NtfsOps.put32(blkBuf, 28, (used + elen).toLong())
                                applyFixup(blkBuf)
                                System.arraycopy(blkBuf, 0, raw, off, 4096)
                                return writeSec(partSec + lcn * secPerClus, raw)
                            }
                        }
                        off += 4096
                    }
                }
            }
            p += len
        }
        p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0) break
            if (t == 0x90) {
                val valOff = p + le16(rec, p + 20)
                val valLen = le32(rec, p + 16).toInt()
                val usedSize = le32(rec, valOff + 20).toInt()
                if (p + len + elen <= rec.size - 8) {
                    val tailStart = p + len
                    val usedEnd = le32(rec, 24).toInt().coerceAtMost(rec.size - 8)
                    if (usedEnd > tailStart) {
                        System.arraycopy(rec, tailStart, rec, tailStart + elen, usedEnd - tailStart)
                    }
                    val endEntryPos = valOff + 16 + usedSize - 16
                    System.arraycopy(rec, endEntryPos, rec, endEntryPos + elen, 16)
                    entry.copyInto(rec, endEntryPos)
                    NtfsOps.put32(rec, p + 4, (len + elen).toLong())
                    NtfsOps.put32(rec, p + 16, (valLen + elen).toLong())
                    NtfsOps.put32(rec, valOff + 20, (usedSize + elen).toLong())
                    NtfsOps.put32(rec, valOff + 24, (usedSize + elen).toLong())
                    NtfsOps.put32(rec, 24, (usedEnd + elen).toLong())
                    applyFixup(rec)
                    return writeMft(parentId, rec)
                }
            }
            p += len
        }
        return false
    }

    private fun removeIndexEntry(parentId: Long, childId: Long): Boolean {
        val rec = readMft(parentId) ?: return false
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0) break
            if (t == 0x90) {
                val valOff = p + le16(rec, p + 20)
                var o = valOff + 16 + le32(rec, valOff + 16).toInt()
                val end = valOff + 16 + le32(rec, valOff + 20).toInt()
                while (o + 16 <= end) {
                    val mref = le64(rec, o) and 0x0000FFFFFFFFFFFFL
                    val elen = le16(rec, o + 8)
                    val flags = le16(rec, o + 12)
                    if (elen < 16 || (flags and 2) != 0) break
                    if (mref == childId) {
                        val usedEnd = le32(rec, 24).toInt().coerceAtMost(rec.size)
                        System.arraycopy(rec, o + elen, rec, o, usedEnd - (o + elen))
                        for (i in (usedEnd - elen) until usedEnd) rec[i] = 0
                        NtfsOps.put32(rec, p + 4, (len - elen).toLong())
                        NtfsOps.put32(rec, p + 16, (le32(rec, p + 16) - elen))
                        NtfsOps.put32(rec, valOff + 20, (le32(rec, valOff + 20) - elen))
                        NtfsOps.put32(rec, valOff + 24, (le32(rec, valOff + 24) - elen))
                        NtfsOps.put32(rec, 24, (usedEnd - elen).toLong())
                        applyFixup(rec)
                        return writeMft(parentId, rec)
                    }
                    o += elen
                }
            }
            p += len
        }
        return false
    }
    private fun allocMftRecord(): Long? {
        for (id in 32L..4096L) {
            val rec = readMft(id) ?: continue
            if ((le16(rec, 22) and 1) == 0) {
                markMftBit(id, true)
                return id
            }
        }
        return null
    }

    private fun markMftBit(mftId: Long, used: Boolean) {
        val m0 = readMft(0L) ?: return
        var p = le16(m0, 20)
        while (p + 8 <= m0.size) {
            val t = le32(m0, p).toInt(); if (t == -1) break
            val len = le32(m0, p + 4).toInt(); if (len <= 0) break
            if (t == 0xB0 && m0[p + 8].toInt() != 0) {
                val runs = parseRuns(m0, p + le16(m0, p + 32), p + len)
                val byteIdx = mftId / 8
                val bit = 1 shl (mftId % 8).toInt()
                val secIdx = byteIdx / blk
                val inSec = (byteIdx % blk).toInt()
                val lba = vcnToLba(runs, secIdx / secPerClus) ?: return
                val sec = readSec(lba + (secIdx % secPerClus), 1) ?: return
                sec[inSec] = if (used) (sec[inSec].toInt() or bit).toByte() else (sec[inSec].toInt() and bit.inv()).toByte()
                writeSec(lba + (secIdx % secPerClus), sec)
                return
            }
            p += len
        }
    }

    private fun allocClusters(count: Long): List<Pair<Long, Long>>? {
        if (bmpRuns.isEmpty()) return null
        val res = mutableListOf<Pair<Long, Long>>()
        var need = count
        var vcn = 0L
        for ((lcn, cnt) in bmpRuns) {
            val secs = (cnt * secPerClus).toInt().coerceAtMost(64)
            val buf = readSec(partSec + lcn * secPerClus, secs) ?: continue
            for (bIdx in buf.indices) {
                val v = buf[bIdx].toInt() and 0xFF
                if (v == 0xFF) continue
                for (bit in 0..7) {
                    if ((v and (1 shl bit)) == 0) {
                        val freeLcn = (vcn * blk * 8) + (bIdx * 8L) + bit
                        if (freeLcn < 100) continue
                        buf[bIdx] = (buf[bIdx].toInt() or (1 shl bit)).toByte()
                        res.add(freeLcn to 1L)
                        need--
                        if (need == 0L) {
                            writeSec(partSec + lcn * secPerClus, buf)
                            return res
                        }
                    }
                }
            }
            vcn += cnt
        }
        return null
    }


    private fun getRunsFromMft(id: Long): List<Pair<Long, Long>> {
        val rec = readMft(id) ?: return emptyList()
        val all = mutableListOf<Pair<Long, Long>>()
        val extra = linkedSetOf<Long>()
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x20) extractAttrData(rec, p, len)?.let { parseAttrList(it, extra) }
            else if (t == 0x80 && le16(rec, p + 9) == 0 && rec[p + 8].toInt() != 0) {
                all += parseRuns(rec, p + le16(rec, p + 32), p + len)
            }
            p += len
        }
        for (extId in extra) {
            if (extId == id) continue
            val extRec = readMft(extId) ?: continue
            var ep = le16(extRec, 20)
            while (ep + 8 <= extRec.size) {
                val t = le32(extRec, ep).toInt(); if (t == -1) break
                val len = le32(extRec, ep + 4).toInt(); if (len <= 0 || ep + len > extRec.size) break
                if (t == 0x80 && le16(extRec, ep + 9) == 0 && extRec[ep + 8].toInt() != 0) {
                    all += parseRuns(extRec, ep + le16(extRec, ep + 32), ep + len)
                }
                ep += len
            }
        }
        return all
    }

    private fun readFromRuns(runs: List<Pair<Long, Long>>, offset: Long, toRead: Int, dst: ByteArray): Int {
        val clusBytes = secPerClus * blk
        var copied = 0; var curOff = offset; var vcn = 0L
        for ((lcn, cnt) in runs) {
            val rStart = vcn * clusBytes; val rEnd = (vcn + cnt) * clusBytes
            if (curOff < rEnd && copied < toRead) {
                val rel = curOff - rStart
                val step = (toRead - copied).coerceAtMost((rEnd - curOff).toInt())
                val startSec = partSec + lcn * secPerClus + (rel / blk)
                val secOff = (rel % blk).toInt()
                val raw = readSec(startSec, (secOff + step + blk - 1) / blk) ?: break
                System.arraycopy(raw, secOff, dst, copied, step)
                copied += step; curOff += step
            }
            vcn += cnt
        }
        return copied
    }

    private fun getFileSize(mftId: Long): Long {
        val rec = readMft(mftId) ?: return 0L
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x80 && le16(rec, p + 9) == 0) {
                return if (rec[p + 8].toInt() == 0) le32(rec, p + 16) else le64(rec, p + 48)
            }
            p += len
        }
        return 0L
    }

    private fun readMft(id: Long): ByteArray? {
        val secPerRec = mftRecSize / blk
        val lba = vcnToLba(mftRuns, (id * secPerRec) / secPerClus) ?: return null
        val buf = readSec(lba + ((id * secPerRec) % secPerClus), secPerRec) ?: return null
        if (String(buf, 0, 4) != "FILE") return null
        fixup(buf)
        return buf
    }

    private fun writeMft(id: Long, rec: ByteArray): Boolean {
        val secPerRec = mftRecSize / blk
        val lba = vcnToLba(mftRuns, (id * secPerRec) / secPerClus) ?: return false
        return writeSec(lba + ((id * secPerRec) % secPerClus), rec)
    }

    private fun vcnToLba(runs: List<Pair<Long, Long>>, targetVcn: Long): Long? {
        var vcn = 0L
        for ((lcn, cnt) in runs) {
            if (targetVcn < vcn + cnt) return partSec + (lcn + targetVcn - vcn) * secPerClus
            vcn += cnt
        }
        return null
    }

    private fun extractAttrData(rec: ByteArray, p: Int, len: Int): ByteArray? {
        return if (rec[p + 8].toInt() == 0) {
            val off = p + le16(rec, p + 20); val sz = le32(rec, p + 16).toInt()
            if (off + sz <= p + len) rec.copyOfRange(off, off + sz) else null
        } else {
            val sz = le64(rec, p + 48).toInt().coerceAtMost(65536)
            val out = ByteArray(sz)
            val got = readFromRuns(parseRuns(rec, p + le16(rec, p + 32), p + len), 0L, sz, out)
            if (got == sz) out else null
        }
    }

    private fun parseAttrList(data: ByteArray, out: MutableSet<Long>) {
        var p = 0
        while (p + 26 <= data.size) {
            val elen = le16(data, p + 4)
            if (elen < 26 || p + elen > data.size) break
            out.add(le64(data, p + 16) and 0x0000FFFFFFFFFFFFL)
            p += elen
        }
    }
    private fun getRuns(rec: ByteArray): List<Pair<Long, Long>> {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x80 && le16(rec, p + 9) == 0 && rec[p + 8].toInt() != 0) {
                return parseRuns(rec, p + le16(rec, p + 32), p + len)
            }
            p += len
        }
        return emptyList()
    }

    private fun parseRuns(b: ByteArray, start: Int, end: Int): List<Pair<Long, Long>> {
        val list = mutableListOf<Pair<Long, Long>>()
        var p = start; var curLcn = 0L
        while (p < end) {
            val h = b[p++].toInt() and 0xFF; if (h == 0) break
            val lb = h and 0x0F; val ob = (h shr 4) and 0x0F
            if (p + lb + ob > end) break
            var len = 0L; for (i in 0 until lb) len = len or ((b[p++].toLong() and 0xFF) shl (i * 8))
            var off = 0L; for (i in 0 until ob) off = off or ((b[p++].toLong() and 0xFF) shl (i * 8))
            if (ob > 0 && (b[p - 1].toInt() and 0x80) != 0) {
                for (i in ob until 8) off = off or (0xFFL shl (i * 8))
            }
            curLcn += off; list.add(curLcn to len)
        }
        return list
    }

    private fun fixup(b: ByteArray) {
        if (b.size < 512) return
        val usa = le16(b, 4); val cnt = le16(b, 6)
        for (i in 1 until cnt) {
            val pos = i * 512 - 2
            if (usa + i * 2 + 1 < b.size && pos + 1 < b.size) {
                b[pos] = b[usa + i * 2]; b[pos + 1] = b[usa + i * 2 + 1]
            }
        }
    }

    private fun applyFixup(b: ByteArray) {
        val usa = le16(b, 4); val cnt = le16(b, 6)
        val usn = le16(b, usa)
        for (i in 1 until cnt) {
            val pos = i * 512 - 2
            if (usa + i * 2 + 1 < b.size && pos + 1 < b.size) {
                b[usa + i * 2] = b[pos]; b[usa + i * 2 + 1] = b[pos + 1]
                NtfsOps.put16(b, pos, usn)
            }
        }
    }

    private fun readSec(lba: Long, cnt: Int): ByteArray? {
        val c = conn ?: return null; val o = epOut ?: return null; val i = epIn ?: return null
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
            return xfer(c, o, i, 2, cdb, cnt * blk, false) ?: xfer(c, o, i, 2, cdb, cnt * blk, false)
    }

    private fun writeSec(lba: Long, data: ByteArray): Boolean {
        val c = conn ?: return false; val o = epOut ?: return false; val i = epIn ?: return false
        val cnt = data.size / blk
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
            .put(0x2A).put(0).putInt(lba.toInt()).put(0).putShort(cnt.toShort()).put(0).array()
        return xfer(c, o, i, 3, cdb, data.size, true, data) != null
    }

    private fun xfer(c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, cdb: ByteArray, len: Int, isOut: Boolean, outData: ByteArray? = null): ByteArray? {
        val flags = if (isOut) 0x00.toByte() else 0x80.toByte()
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(tagSeq++).putInt(len).put(flags).put(0).put(cdb.size.toByte()).put(cdb).array()
        if (c.bulkTransfer(o, cbw, 31, 4000) != 31) return null
        if (isOut) {
            var sent = 0
            while (sent < len) {
                val n = c.bulkTransfer(o, outData!!, sent, len - sent, 4000)
                if (n <= 0) return null
                sent += n
            }
        } else {
            val data = ByteArray(len); var got = 0
            while (got < len) {
                val n = c.bulkTransfer(i, data, got, len - got, 4000)
                if (n <= 0) return null
                got += n
            }
            val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 4000) != 13) return null
            if (csw[12].toInt() == 0) return data
            lastErr += "csw=${csw[12].toInt()}; "; return null
        }
        val csw = ByteArray(13); if (c.bulkTransfer(i, csw, 13, 4000) != 13) return null
        return if (csw[12].toInt() == 0) ByteArray(0) else null
    }

    private fun isNtfs(s: ByteArray) = s.size >= 512 && s.copyOfRange(3, 11).decodeToString().startsWith("NTFS")
    private fun le16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8))
    private fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    private fun le64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long
}
