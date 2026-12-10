package com.usbntfs.bridge

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

object WebDavServer {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var starting = false
    val isRunning get() = server != null && !server!!.isClosed

    fun start(context: Context) {
        if (isRunning || starting) return
        starting = true
        val appCtx = context.applicationContext
        thread(isDaemon = true) {
            try {
                val ss = ServerSocket(8080, 16, InetAddress.getByName("127.0.0.1"))
                server = ss
                while (!ss.isClosed) {
                    val client = try { ss.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { handle(appCtx, client) }
                }
            } catch (_: Exception) {
            } finally {
                starting = false
            }
        }
    }

    private fun handle(ctx: Context, s: Socket) {
        s.use { sock ->
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val head = readHeaders(inp) ?: return
            val parts = head.first().split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore("?")
            val path = URLDecoder.decode(rawPath, "UTF-8")

            when (method) {
                "OPTIONS" -> {
                    val h = "HTTP/1.1 200 OK\r\nDAV: 1, 2\r\nAllow: OPTIONS, PROPFIND, GET, HEAD\r\nContent-Length: 0\r\n\r\n"
                    out.write(h.toByteArray())
                }
                "PROPFIND" -> {
                    val items = if (path == "/" || path.isEmpty()) {
                        UsbProbe.scan(ctx).lines().drop(1).filter { it.isNotBlank() }
                    } else emptyList()
                    val xml = buildPropfind(rawPath, items)
                    val body = xml.toByteArray(Charsets.UTF_8)
                    val h = "HTTP/1.1 207 Multi-Status\r\nContent-Type: text/xml; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n"
                    out.write(h.toByteArray())
                    out.write(body)
                }
                "GET", "HEAD" -> {
                    val body = "Файл: $path\nЧтение содержимого добавим следующим шагом.\n".toByteArray()
                    val h = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n"
                    out.write(h.toByteArray())
                    if (method == "GET") out.write(body)
                }
                else -> out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
            out.flush()
        }
    }

    private fun buildPropfind(reqPath: String, items: List<String>): String {
        val base = if (reqPath.endsWith("/")) reqPath else "$reqPath/"
        val sb = StringBuilder("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
        sb.append(entryXml(base, "USB NTFS", true, 0L))
        if (reqPath == "/" || reqPath.isEmpty()) {
            for (raw in items) {
                val isDir = raw.startsWith("[") && raw.endsWith("]")
                val name = raw.removePrefix("[").removeSuffix("]")
                val enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                val href = if (isDir) "$base$enc/" else "$base$enc"
                sb.append(entryXml(href, name, isDir, 0L))
            }
        }
        sb.append("</D:multistatus>")
        return sb.toString()
    }

    private fun entryXml(href: String, name: String, isDir: Boolean, size: Long): String {
        val type = if (isDir) "<D:collection/>" else ""
        val sz = if (isDir) "" else "<D:getcontentlength>$size</D:getcontentlength>"
        val safeName = name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return "<D:response><D:href>$href</D:href><D:propstat><D:prop>" +
            "<D:displayname>$safeName</D:displayname><D:resourcetype>$type</D:resourcetype>$sz" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun readHeaders(inp: BufferedInputStream): List<String>? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = inp.read()
            if (b == -1) return null
            buf.write(b)
            state = when {
                b == 13 && (state == 0 || state == 2) -> state + 1
                b == 10 && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) break
            if (buf.size() > 16384) return null
        }
        return buf.toString("UTF-8").split("\r\n").filter { it.isNotEmpty() }
    }
}
