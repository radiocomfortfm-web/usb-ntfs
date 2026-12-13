package com.usbntfs.bridge

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider

class BridgeProvider : DocumentsProvider() {
    private val rootCols = arrayOf(
        Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID
    )
    private val docCols = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    )
    private var ioHandler: Handler? = null

    override fun onCreate(): Boolean {
        val ht = HandlerThread("NtfsIo").apply { start() }
        ioHandler = Handler(ht.looper)
        return true
    }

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
                addRow(this, "root", "USB NTFS", Document.MIME_TYPE_DIR, 0L, true)
            } else {
                val p = documentId.split("|", limit = 4)
                val isDir = p.getOrNull(0) == "d"
                val sz = p.getOrNull(2)?.toLongOrNull() ?: 0L
                val name = p.getOrNull(3) ?: "USB NTFS"
                addRow(this, documentId, name, if (isDir) Document.MIME_TYPE_DIR else mime(name), sz, isDir)
            }
        }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor = MatrixCursor(projection ?: docCols).apply {
        val dirId = if (parentDocumentId == "root") 5L
        else parentDocumentId.split("|", limit = 4).getOrNull(1)?.toLongOrNull() ?: 5L

        val list = try { NtfsEngine.listDir(context!!, dirId) } catch (e: Throwable) {
            addRow(this, "err", "ERR: ${e.message}", "text/plain", 0L, false); emptyList()
        }
        if (list.isEmpty()) addRow(this, "empty", "EMPTY parent=$parentDocumentId dir=$dirId", "text/plain", 0L, false)
        for (item in list) {
            val id = "${if (item.isDir) "d" else "f"}|${item.mftId}|${item.size}|${item.name}"
            addRow(this, id, item.name, if (item.isDir) Document.MIME_TYPE_DIR else mime(item.name), item.size, item.isDir)
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parentId = if (parentDocumentId == "root") 5L
        else parentDocumentId.split("|", limit = 4).getOrNull(1)?.toLongOrNull() ?: 5L
        val isDir = mimeType == Document.MIME_TYPE_DIR
        val item = NtfsEngine.createEntry(context!!, parentId, displayName, isDir)
            ?: throw IllegalStateException("Ошибка создания $displayName")
        return "${if (isDir) "d" else "f"}|${item.mftId}|0|$displayName"
    }

    override fun deleteDocument(documentId: String) {
        val p = documentId.split("|", limit = 4)
        val mftId = p.getOrNull(1)?.toLongOrNull() ?: return
        if (!NtfsEngine.deleteEntry(context!!, 5L, mftId)) {
            throw IllegalStateException("Ошибка удаления")
        }
    }

    override fun openDocument(
        documentId: String, mode: String, signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val p = documentId.split("|", limit = 4)
        val mftId = p.getOrNull(1)?.toLongOrNull() ?: 5L
        val initialSize = p.getOrNull(2)?.toLongOrNull() ?: 0L
        val isWrite = mode.contains("w")
        val appCtx = context!!.applicationContext

        if (Build.VERSION.SDK_INT >= 26) {
            val sm = appCtx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            val fdMode = if (isWrite) ParcelFileDescriptor.MODE_READ_WRITE else ParcelFileDescriptor.MODE_READ_ONLY
            return sm.openProxyFileDescriptor(
                fdMode,
                object : ProxyFileDescriptorCallback() {
                    private var curSize = initialSize
                    override fun onGetSize() = curSize
                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int =
                        NtfsEngine.readAt(appCtx, mftId, offset, size, data)
                    override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                        val written = NtfsEngine.writeAt(appCtx, mftId, offset, size, data)
                        if (offset + written > curSize) curSize = offset + written
                        return written
                    }
                    override fun onFsync() {}
                    override fun onRelease() {}
                },
                ioHandler!!
            )
        }
        throw UnsupportedOperationException("Android 8+ required")
    }

    private fun mime(n: String): String {
        val l = n.lowercase()
        return when {
            l.endsWith(".mp3") -> "audio/mpeg"
            l.endsWith(".mp4") -> "video/mp4"
            l.endsWith(".mkv") -> "video/x-matroska"
            l.endsWith(".avi") -> "video/x-msvideo"
            l.endsWith(".mov") -> "video/quicktime"
            l.endsWith(".wmv") -> "video/x-ms-wmv"
            l.endsWith(".jpg") || l.endsWith(".jpeg") -> "image/jpeg"
            l.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
    }

    private fun addRow(c: MatrixCursor, id: String, name: String, mime: String, size: Long, isDir: Boolean) {
        val flags = if (isDir) {
            Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_DELETE
        } else {
            Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE
        }
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, mime)
            .add(Document.COLUMN_SIZE, size)
            .add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
            .add(Document.COLUMN_FLAGS, flags)
    }
}
