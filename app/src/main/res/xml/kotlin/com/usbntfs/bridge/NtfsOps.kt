package com.usbntfs.bridge

import android.hardware.usb.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

object NtfsOps {
    fun buildMftRecord(id: Long, parentId: Long, name: String, isDir: Boolean, ntTime: Long, recSz: Int, bps: Int, spc: Int): ByteArray {
        val rec = ByteArray(recSz)
        System.arraycopy("FILE".toByteArray(), 0, rec, 0, 4)
        putLe16(rec, 4, 48); putLe16(rec, 6, (recSz / bps) + 1)
        putLe16(rec, 16, 1); putLe16(rec, 18, 1)
        putLe16(rec, 20, 56); putLe16(rec, 22, if (isDir) 3 else 1)
        putLe32(rec, 28, recSz.toLong()); putLe32(rec, 44, id)
        rec[48] = 1; rec[49] = 0

        var p = 56
        putLe32(rec, p, 0x10); putLe32(rec, p + 4, 72); putLe16(rec, p + 20, 24); putLe32(rec, p + 16, 48)
        putLe64(rec, p + 24, ntTime); putLe64(rec, p + 32, ntTime); putLe64(rec, p + 40, ntTime); putLe64(rec, p + 48, ntTime)
        p += 72

        val nameBytes = name.toByteArray(Charsets.UTF_16LE)
        val fnValLen = 66 + nameBytes.size
        val fnAttrLen = ((24 + fnValLen + 7) / 8) * 8
        putLe32(rec, p, 0x30); putLe32(rec, p + 4, fnAttrLen.toLong()); putLe16(rec, p + 20, 24); putLe32(rec, p + 16, fnValLen.toLong())
        putLe64(rec, p + 24, parentId or (1L shl 48))
        putLe64(rec, p + 32, ntTime); putLe64(rec, p + 40, ntTime); putLe64(rec, p + 48, ntTime); putLe64(rec, p + 56, ntTime)
        if (isDir) putLe32(rec, p + 80, 0x10000000L)
        rec[p + 88] = name.length.toByte(); rec[p + 89] = 3
        System.arraycopy(nameBytes, 0, rec, p + 90, nameBytes.size)
        p += fnAttrLen

        if (isDir) {
            val irLen = 56
            putLe32(rec, p, 0x90); putLe32(rec, p + 4, irLen.toLong()); rec[p + 9] = 4; putLe16(rec, p + 10, 24)
            putLe32(rec, p + 16, 32); putLe16(rec, p + 20, 24)
            System.arraycopy("\$I30".toByteArray(Charsets.UTF_16LE), 0, rec, p + 24, 8)
            val v = p + 32
            putLe32(rec, v, 0x30); putLe32(rec, v + 4, 1); putLe32(rec, v + 8, (spc * bps).toLong()); rec[v + 12] = 1
            putLe32(rec, v + 16, 16); putLe32(rec, v + 20, 32); putLe32(rec, v + 24, 32)
            putLe16(rec, v + 40, 16); putLe32(rec, v + 44, 2)
            p += irLen
        } else {
            putLe32(rec, p, 0x80); putLe32(rec, p + 4, 24); putLe16(rec, p + 20, 24)
            p += 24
        }
        putLe32(rec, p, -1L); putLe32(rec, 24, (p + 4).toLong())
        return rec
    }

    fun findDataAttr(rec: ByteArray): Int {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x80 && le16(rec, p + 9) == 0) return p
            p += len
        }
        return -1
    }

    fun mergeRuns(runs: List<Pair<Long, Long>>, newLcn: Long, addClus: Long): List<Pair<Long, Long>> {
        val list = runs.toMutableList()
        if (list.isNotEmpty() && list.last().first + list.last().second == newLcn) {
            val last = list.removeAt(list.lastIndex)
            list += last.first to (last.second + addClus)
        } else list += newLcn to addClus
        return list
    }

    fun encodeRuns(runs: List<Pair<Long, Long>>): ByteArray {
        val out = ByteArrayOutputStream()
        var prevLcn = 0L
        for ((lcn, clen) in runs) {
            val rel = lcn - prevLcn; prevLcn = lcn
            val lBytes = minBytes(clen, false); val oBytes = minBytes(rel, true)
            out.write((oBytes.size shl 4) or lBytes.size)
            out.write(lBytes); out.write(oBytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun minBytes(v: Long, signed: Boolean): ByteArray {
        val buf = ByteArray(8); var n = 0
        for (i in 0 until 8) {
            buf[i] = ((v ushr (8 * i)) and 0xFFL).toByte()
            n = i + 1
            val rem = v shr (8 * (i + 1))
            if (!signed && rem == 0L) break
            if (signed && ((rem == 0L && (buf[i].toInt() and 0x80) == 0) || (rem == -1L && (buf[i].toInt() and 0x80) != 0))) break
        }
        return buf.copyOf(n)
    }

    fun updateFnSize(rec: ByteArray, sz: Long) {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x30) { val v = p + le16(rec, p + 20); putLe64(rec, v + 40, sz); putLe64(rec, v + 48, sz) }
            p += len
        }
    }

    fun getParentMft(rec: ByteArray): Long {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x30) return le64(rec, p + le16(rec, p + 20)) and 0x0000FFFFFFFFFFFFL
            p += len
        }
        return 5L
    }

    fun getEntryName(rec: ByteArray): String? {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x30) {
                val v = p + le16(rec, p + 20)
                val nLen = rec[v + 64].toInt() and 0xFF
                return String(rec, v + 66, nLen * 2, Charsets.UTF_16LE)
            }
            p += len
        }
        return null
    }

    fun getEntrySize(rec: ByteArray): Long {
        val off = findDataAttr(rec)
        return if (off >= 0 && rec[off + 8].toInt() != 0) le64(rec, off + 48) else 0L
    }

    fun updateFnName(rec: ByteArray, parentId: Long, name: String, isDir: Boolean, sz: Long, ntTime: Long) {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0 || p + len > rec.size) break
            if (t == 0x30) {
                val nameBytes = name.toByteArray(Charsets.UTF_16LE)
                val fnValLen = 66 + nameBytes.size
                val newLen = ((24 + fnValLen + 7) / 8) * 8
                val used = le32(rec, 24).toInt()
                val diff = newLen - len
                if (used + diff <= rec.size) {
                    System.arraycopy(rec, p + len, rec, p + newLen, used - (p + len))
                    Arrays.fill(rec, p + 8, p + newLen, 0.toByte())
                    putLe32(rec, p + 4, newLen.toLong()); putLe16(rec, p + 20, 24); putLe32(rec, p + 16, fnValLen.toLong())
                    val v = p + 24
                    putLe64(rec, v, parentId or (1L shl 48))
                    putLe64(rec, v + 8, ntTime); putLe64(rec, v + 16, ntTime); putLe64(rec, v + 24, ntTime); putLe64(rec, v + 32, ntTime)
                    putLe64(rec, v + 40, sz); putLe64(rec, v + 48, sz)
                    if (isDir) putLe32(rec, v + 56, 0x10000000L)
                    rec[v + 64] = name.length.toByte(); rec[v + 65] = 3
                    System.arraycopy(nameBytes, 0, rec, v + 66, nameBytes.size)
                    putLe32(rec, 24, (used + diff).toLong())
                }
                return
            }
            p += len
        }
    }
    fun updateNonResidentData(rec: ByteArray, attrOff: Int, runs: List<Pair<Long, Long>>, sz: Long, spc: Int, bps: Int): Boolean {
        val runBytes = encodeRuns(runs)
        val newAttrLen = ((64 + runBytes.size + 7) / 8) * 8
        val oldAttrLen = le32(rec, attrOff + 4).toInt()
        val used = le32(rec, 24).toInt()
        val diff = newAttrLen - oldAttrLen
        if (used + diff > rec.size) return false
        System.arraycopy(rec, attrOff + oldAttrLen, rec, attrOff + newAttrLen, used - (attrOff + oldAttrLen))
        Arrays.fill(rec, attrOff + 8, attrOff + newAttrLen, 0.toByte())
        putLe32(rec, attrOff + 4, newAttrLen.toLong()); rec[attrOff + 8] = 1
        putLe16(rec, attrOff + 32, 64)
        val totClus = runs.sumOf { it.second }
        putLe64(rec, attrOff + 24, totClus - 1)
        val allocBytes = totClus * spc * bps
        putLe64(rec, attrOff + 40, allocBytes); putLe64(rec, attrOff + 48, sz); putLe64(rec, attrOff + 56, sz)
        System.arraycopy(runBytes, 0, rec, attrOff + 64, runBytes.size)
        putLe32(rec, 24, (used + diff).toLong())
        return true
    }

    fun isNtfs(s: ByteArray) = s.size >= 512 && s.copyOfRange(3, 11).decodeToString().startsWith("NTFS")
    fun le16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    fun le64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long
    fun putLe16(b: ByteArray, o: Int, v: Int) { ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()) }
    fun putLe32(b: ByteArray, o: Int, v: Long) { ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()) }
    fun putLe64(b: ByteArray, o: Int, v: Long) { ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(v) }

    fun rawXfer(
        c: UsbDeviceConnection, o: UsbEndpoint, i: UsbEndpoint, tag: Int, cdb: ByteArray, len: Int, isOut: Boolean, outData: ByteArray? = null
    ): ByteArray? {
        val flags = if (isOut) 0x00.toByte() else 0x80.toByte()
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).putInt(0x43425355).putInt(tag).putInt(len).put(flags).put(0).put(cdb.size.toByte()).put(cdb).array()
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
}
