package com.usbntfs.bridge

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import kotlin.concurrent.thread

class BridgeProvider : DocumentsProvider() {
    private val rootCols = arrayOf(
        Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID
    )
    private val docCols = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    )

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: rootCols).apply {
            newRow()
                .add(Root.COLUMN_ROOT_ID, "usb")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_CREATE)
                .add(Root.COLUMN_TITLE, "USB NTFS")
                .add(Root.COLUMN_DOCUMENT_ID, "root")
        }

    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        documentId != "root"

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: docCols).apply {
            if (documentId == "root") {
                addRow(this, "root", "USB NTFS", Document.MIME_TYPE_DIR, 0L, 0L)
            } else {
                val p = documentId.split("|")
                val isDir = p.getOrNull(1) == "d"
                val sz = p.getOrNull(2)?.toLongOrNull() ?: 0L
                val tm = p.getOrNull(3)?.toLongOrNull() ?: 0L
                val name = p.drop(4).joinToString("|").ifEmpty { documentId }
                addRow(this, documentId, name, if (isDir) Document.MIME_TYPE_DIR else mime(name), sz, tm)
            }
        }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor = MatrixCursor(projection ?: docCols).apply {
        val mftId = if (parentDocumentId == "root") 5L
        else parentDocumentId.substringBefore("|").toLongOrNull() ?: return@apply

        val items = NtfsEngine.listDir(context!!, mftId)
        for (it in items) {
            val id = "${it.mftId}|${if (it.isDir) "d" else "f"}|${it.size}|${it.time}|${it.name}"
            addRow(this, id, it.name, if (it.isDir) Document.MIME_TYPE_DIR else mime(it.name), it.size, it.time)
        }
    }

    override fun openDocument(
        documentId: String, mode: String, signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val mftId = documentId.substringBefore("|").toLong()
        val pipe = ParcelFileDescriptor.createPipe()
        val appCtx = context!!.applicationContext
        thread(isDaemon = true) {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                try {
                    NtfsEngine.streamFile(appCtx, mftId, out)
                } catch (_: Exception) {
                }
            }
        }
        return pipe[0]
    }

    private fun mime(n: String): String {
        val l = n.lowercase()
        return when {
            l.endsWith(".mp3") -> "audio/mpeg"
            l.endsWith(".mp4") || l.endsWith(".mkv") || l.endsWith(".avi") -> "video/*"
            l.endsWith(".jpg") || l.endsWith(".jpeg") -> "image/jpeg"
            l.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
    }

    private fun addRow(c: MatrixCursor, id: String, name: String, mime: String, size: Long, time: Long) {
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, mime)
            .add(Document.COLUMN_SIZE, size)
            .add(Document.COLUMN_LAST_MODIFIED, time)
            .add(Document.COLUMN_FLAGS, 0)
    }
}
