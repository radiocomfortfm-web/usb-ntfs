package com.usbntfs.bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder

object NtfsOps {
    fun buildMftRecord(mftId: Long, parentId: Long, name: String, isDir: Boolean, recSize: Int): ByteArray {
        val rec = ByteArray(recSize)
        "FILE".toByteArray().copyInto(rec, 0)
        put16(rec, 4, 48)
        put16(rec, 6, (recSize / 512) + 1)
        put16(rec, 16, 1)
        put16(rec, 20, 56)
        put16(rec, 22, if (isDir) 0x0003 else 0x0001)
        put32(rec, 28, recSize.toLong())
        put16(rec, 40, 1)
        put32(rec, 44, mftId)
        put16(rec, 48, 1)
        var p = 56

        // 1. $STANDARD_INFORMATION (0x10)
        val now = (System.currentTimeMillis() + 11644473600000L) * 10000L
        put32(rec, p, 0x10); put32(rec, p + 4, 96); put16(rec, p + 16, 72); put16(rec, p + 20, 24)
        for (i in 0..3) put64(rec, p + 24 + i * 8, now)
        put32(rec, p + 24 + 32, if (isDir) 0x10 else 0x20)
        p += 96

        // 2. $FILE_NAME (0x30)
        val u16 = name.toByteArray(Charsets.UTF_16LE)
        val fnBody = 66 + u16.size
        val fnAttr = (24 + fnBody + 7) and -8
        put32(rec, p, 0x30); put32(rec, p + 4, fnAttr.toLong()); put16(rec, p + 16, fnBody); put16(rec, p + 20, 24)
        val b = p + 24
        put64(rec, b, parentId or (1L shl 48))
        for (i in 0..3) put64(rec, b + 8 + i * 8, now)
        put32(rec, b + 56, if (isDir) 0x10000000L else 0x20L)
        rec[b + 64] = name.length.toByte()
        rec[b + 65] = 1
        u16.copyInto(rec, b + 66)
        p += fnAttr

        // 3. $DATA (0x80) или пустой $INDEX_ROOT (0x90)
        if (!isDir) {
            put32(rec, p, 0x80); put32(rec, p + 4, 24); put16(rec, p + 20, 24)
            p += 24
        } else {
            val irName = "\$I30".toByteArray(Charsets.UTF_16LE)
            put32(rec, p, 0x90); put32(rec, p + 4, 64); rec[p + 9] = 4; put16(rec, p + 10, 24)
            put32(rec, p + 16, 32); put16(rec, p + 20, 32)
            irName.copyInto(rec, p + 24)
            val ib = p + 32
            put32(rec, ib, 0x30); put32(rec, ib + 4, 1); put32(rec, ib + 8, 4096); rec[ib + 12] = 1
            put32(rec, ib + 16, 16); put32(rec, ib + 20, 32); put32(rec, ib + 24, 32)
            put16(rec, ib + 24, 16); put16(rec, ib + 28, 2)
            p += 64
        }
        put32(rec, p, 0xFFFFFFFFL)
        put32(rec, 24, (p + 8).toLong())
        return rec
    }

    fun updateNonResidentData(rec: ByteArray, newSize: Long, runs: List<Pair<Long, Long>>, clusBytes: Int): Boolean {
        var p = le16(rec, 20)
        while (p + 8 <= rec.size) {
            val t = le32(rec, p).toInt(); if (t == -1) break
            val len = le32(rec, p + 4).toInt(); if (len <= 0) break
            if (t == 0x80 && le16(rec, p + 9) == 0) {
                val runBytes = encodeRuns(runs)
                val attrLen = (64 + runBytes.size + 7) and -8
                if (p + attrLen + 8 > rec.size) return false
                for (i in p until rec.size) rec[i] = 0
                put32(rec, p, 0x80); put32(rec, p + 4, attrLen.toLong()); rec[p + 8] = 1
                put16(rec, p + 32, 64)
                val totalClus = runs.sumOf { it.second }
                put64(rec, p + 24, (totalClus - 1).coerceAtLeast(0))
                put64(rec, p + 40, totalClus * clusBytes)
                put64(rec, p + 48, newSize)
                put64(rec, p + 56, newSize)
                runBytes.copyInto(rec, p + 64)
                put32(rec, p + attrLen, 0xFFFFFFFFL)
                put32(rec, 24, (p + attrLen + 8).toLong())
                return true
            }
            p += len
        }
        return false
    }

    private fun encodeRuns(runs: List<Pair<Long, Long>>): ByteArray {
        val out = ArrayList<Byte>()
        var prevLcn = 0L
        for ((lcn, len) in runs) {
            val delta = lcn - prevLcn
            prevLcn = lcn
            val lb = minBytesUnsigned(len)
            val ob = minBytesSigned(delta)
            out.add(((ob shl 4) or lb).toByte())
            for (i in 0 until lb) out.add(((len shr (i * 8)) and 0xFF).toByte())
            for (i in 0 until ob) out.add(((delta shr (i * 8)) and 0xFF).toByte())
        }
        out.add(0)
        return out.toByteArray()
    }

    private fun minBytesUnsigned(v: Long): Int {
        var n = 1; var x = v ushr 8; while (x > 0) { n++; x = x ushr 8 }; return n
    }

    private fun minBytesSigned(v: Long): Int {
        for (n in 1..8) {
            val shift = (8 - n) * 8
            if ((v shl shift) shr shift == v) return n
        }
        return 8
    }

    fun le16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8))
    fun le32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v shr 8) and 0xFF).toByte() }
    fun put32(b: ByteArray, o: Int, v: Long) { ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()) }
    fun put64(b: ByteArray, o: Int, v: Long) { ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(v) }
}
