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
                val p = documentId.split("|", limit = 3)
                val isDir = p.getOrNull(0) == "d"
                val sz = p.getOrNull(1)?.toLongOrNull() ?: 0L
                val path = p.getOrNull(2) ?: "/"
                val name = path.substringAfterLast('/').ifEmpty { "USB NTFS" }
                addRow(this, documentId, name, if (isDir) Document.MIME_TYPE_DIR else mime(name), sz, isDir)
            }
        }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor = MatrixCursor(projection ?: docCols).apply {
        if (!NtfsNative.ensureMounted(context!!)) return@apply
        val parentPath = if (parentDocumentId == "root") "/"
        else parentDocumentId.split("|", limit = 3).getOrNull(2) ?: "/"

        val rawList = NtfsNative.nativeListDir(parentPath)
        val sorted = rawList.mapNotNull { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) null else Triple(parts[0] == "d", parts[1].toLongOrNull() ?: 0L, parts[2])
        }.sortedWith(compareBy({ !it.first }, { it.third.lowercase() }))

        for ((isDir, sz, name) in sorted) {
            val fullPath = if (parentPath == "/") "/$name" else "$parentPath/$name"
            val id = "${if (isDir) "d" else "f"}|$sz|$fullPath"
            addRow(this, id, name, if (isDir) Document.MIME_TYPE_DIR else mime(name), sz, isDir)
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (!NtfsNative.ensureMounted(context!!)) throw IllegalStateException("Диск не подключен")
        val parentPath = if (parentDocumentId == "root") "/"
        else parentDocumentId.split("|", limit = 3).getOrNull(2) ?: "/"
        val isDir = mimeType == Document.MIME_TYPE_DIR
        if (!NtfsNative.nativeCreate(parentPath, displayName, isDir)) {
            throw IllegalStateException("Ошибка создания $displayName")
        }
        val fullPath = if (parentPath == "/") "/$displayName" else "$parentPath/$displayName"
        return "${if (isDir) "d" else "f"}|0|$fullPath"
    }

    override fun deleteDocument(documentId: String) {
        if (!NtfsNative.ensureMounted(context!!)) throw IllegalStateException("Диск не подключен")
        val fullPath = documentId.split("|", limit = 3).getOrNull(2) ?: return
        val parentPath = fullPath.substringBeforeLast('/').ifEmpty { "/" }
        val name = fullPath.substringAfterLast('/')
        if (!NtfsNative.nativeDelete(parentPath, name, fullPath)) {
            throw IllegalStateException("Ошибка удаления $name")
        }
    }

    override fun openDocument(
        documentId: String, mode: String, signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val p = documentId.split("|", limit = 3)
        val initialSize = p.getOrNull(1)?.toLongOrNull() ?: 0L
        val path = p.getOrNull(2) ?: "/"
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
                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                        if (!NtfsNative.ensureMounted(appCtx)) return 0
                        return NtfsNative.nativeReadAt(path, offset, size, data)
                    }
                    override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                        if (!NtfsNative.ensureMounted(appCtx)) return 0
                        val written = NtfsNative.nativeWriteAt(path, offset, size, data)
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
