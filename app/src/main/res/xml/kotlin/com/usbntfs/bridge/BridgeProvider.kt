package com.usbntfs.bridge

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File

class BridgeProvider : DocumentsProvider() {
    private val rootCols = arrayOf(
        Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID
    )
    private val docCols = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS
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
        parentDocumentId == "root" && documentId != "root"

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: docCols).apply {
            if (documentId == "root") addRow(this, "root", "USB NTFS", Document.MIME_TYPE_DIR, 0L)
            else addRow(this, documentId, documentId.removePrefix("[").removeSuffix("]"), mime(documentId), 0L)
        }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor = MatrixCursor(projection ?: docCols).apply {
        if (parentDocumentId != "root") return@apply
        val cached = context!!.getSharedPreferences("usb_cache", Context.MODE_PRIVATE)
            .getString("last_scan", "") ?: ""
        val ntfsBlock = cached.split("\n\n").firstOrNull { it.contains("NTFS LBA=") }
        val lines = ntfsBlock?.lines()?.drop(1)?.filter { it.isNotBlank() }.orEmpty()
        if (lines.isEmpty()) addRow(this, "empty.txt", "Сначала нажми Сканировать диск", "text/plain", 0L)
        else lines.forEach { raw ->
            val isDir = raw.startsWith("[") && raw.endsWith("]")
            val clean = raw.removePrefix("[").removeSuffix("]")
            addRow(this, raw, clean, if (isDir) Document.MIME_TYPE_DIR else mime(clean), 0L)
        }
    }

    override fun openDocument(
        documentId: String, mode: String, signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val f = File(context!!.cacheDir, "info.txt")
        f.writeText("Файл: $documentId\n")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun mime(n: String) =
        if (n.lowercase().endsWith(".mp3")) "audio/mpeg" else "application/octet-stream"

    private fun addRow(c: MatrixCursor, id: String, name: String, mime: String, size: Long) {
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, mime)
            .add(Document.COLUMN_SIZE, size)
            .add(Document.COLUMN_FLAGS, 0)
    }
}
