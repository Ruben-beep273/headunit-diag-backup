package com.headunit.diagbackup

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LocalHttpServer(
    private val backupFileProvider: () -> File,
    private val onLog: (String) -> Unit
) {

    companion object {
        const val DEFAULT_PORT = 8080
        private const val STREAM_BUFFER_SIZE = 64 * 1024
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    suspend fun start(port: Int = DEFAULT_PORT): Boolean = withContext(Dispatchers.IO) {
        if (isRunning) return@withContext true
        return@withContext try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = socket
            isRunning = true

            acceptJob = scope.launch {
                onLog("HTTP server listening on port $port")
                while (isActive && isRunning) {
                    try {
                        val client = socket.accept()
                        launch { handleClient(client) }
                    } catch (e: SocketException) {
                        if (isRunning) {
                            onLog("! Server socket error: ${e.message}")
                        }
                        break
                    } catch (e: Throwable) {
                        if (isRunning) {
                            onLog("! Accept error: ${e.message}")
                        }
                    }
                }
            }
            true
        } catch (e: Throwable) {
            onLog("! Failed to start HTTP server on port $port: ${e.message}")
            stopInternal()
            false
        }
    }

    fun stop() {
        stopInternal()
        onLog("HTTP server stopped.")
    }

    private fun stopInternal() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
    }

    private fun handleClient(client: Socket) {
        val remoteIp = try {
            client.inetAddress?.hostAddress ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }

        try {
            client.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return

            // Drain remaining request headers
            while (true) {
                val headerLine = reader.readLine() ?: break
                if (headerLine.isEmpty()) break
            }

            val parts = requestLine.trim().split(" ")
            val method = parts.getOrNull(0)?.uppercase(Locale.US) ?: "GET"
            val rawPath = parts.getOrNull(1) ?: "/"
            val path = rawPath.substringBefore('?')

            val out = client.getOutputStream()

            when {
                (method == "GET" || method == "HEAD") && (path == "/" || path == "/index.html") -> {
                    onLog("HTTP $method $path <- $remoteIp")
                    serveIndexPage(out, includeBody = method == "GET")
                }

                (method == "GET" || method == "HEAD") && path == "/${BackupEngine.BACKUP_FILENAME}" -> {
                    onLog("HTTP $method $path <- $remoteIp")
                    serveBackupZip(out, remoteIp, includeBody = method == "GET")
                }

                else -> {
                    sendTextResponse(
                        out = out,
                        statusLine = "404 Not Found",
                        contentType = "text/plain; charset=utf-8",
                        body = "404 Not Found: $path\n",
                        includeBody = method != "HEAD"
                    )
                }
            }
        } catch (e: Throwable) {
            onLog("! HTTP client error ($remoteIp): ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun serveIndexPage(out: OutputStream, includeBody: Boolean) {
        val zipFile = backupFileProvider()
        val exists = zipFile.exists() && zipFile.isFile && zipFile.canRead()
        val statusHtml = if (exists) {
            val sizeStr = BackupEngine.formatBytes(zipFile.length())
            val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(Date(zipFile.lastModified()))
            """
            <p class="meta">Ready: <strong>${BackupEngine.BACKUP_FILENAME}</strong> ($sizeStr)<br>Updated: $timeStr</p>
            <a class="btn" href="/${BackupEngine.BACKUP_FILENAME}">Download headunit_backup.zip</a>
            """.trimIndent()
        } else {
            """
            <p class="warn">Backup ZIP has not been created yet.<br>Tap <strong>Create Backup ZIP</strong> on the head unit, then refresh this page.</p>
            <a class="btn disabled" href="/${BackupEngine.BACKUP_FILENAME}">Download headunit_backup.zip</a>
            """.trimIndent()
        }

        val html = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>HeadUnit Diag &amp; Backup</title>
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: #101419; color: #ecf2f8; margin: 0; padding: 24px; display: flex; justify-content: center; }
                .card { max-width: 520px; width: 100%; background: #181e26; border: 1px solid #2a3442; border-radius: 14px; padding: 24px; box-sizing: border-box; text-align: center; }
                h1 { margin: 0 0 8px 0; font-size: 24px; }
                .device { color: #94a3b8; font-size: 14px; margin-bottom: 20px; }
                .meta { background: #0b0e12; border-radius: 10px; padding: 14px; font-size: 15px; line-height: 1.5; margin-bottom: 20px; }
                .warn { background: #2d1f16; border: 1px solid #8a4b20; color: #ffd7b5; border-radius: 10px; padding: 14px; font-size: 15px; line-height: 1.5; margin-bottom: 20px; }
                .btn { display: block; width: 100%; box-sizing: border-box; padding: 18px 20px; background: #1d6fe2; color: #ffffff; text-decoration: none; font-size: 20px; font-weight: 700; border-radius: 12px; }
                .btn:active { background: #1557b5; }
                .btn.disabled { background: #334155; color: #cbd5e1; }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>HeadUnit Diag &amp; Backup</h1>
                <div class="device">${escapeHtml(Build.MANUFACTURER)} ${escapeHtml(Build.MODEL)} &bull; Android ${escapeHtml(Build.VERSION.RELEASE)} (API ${Build.VERSION.SDK_INT})</div>
                $statusHtml
              </div>
            </body>
            </html>
        """.trimIndent()

        sendTextResponse(
            out = out,
            statusLine = "200 OK",
            contentType = "text/html; charset=utf-8",
            body = html,
            includeBody = includeBody
        )
    }

    private fun serveBackupZip(out: OutputStream, remoteIp: String, includeBody: Boolean) {
        val zipFile = backupFileProvider()
        if (!zipFile.exists() || !zipFile.isFile || !zipFile.canRead()) {
            sendTextResponse(
                out = out,
                statusLine = "404 Not Found",
                contentType = "text/plain; charset=utf-8",
                body = "Backup ZIP not found. Tap 'Create Backup ZIP' on the head unit first.\n",
                includeBody = includeBody
            )
            return
        }

        val length = zipFile.length()
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/zip\r\n")
            append("Content-Disposition: attachment; filename=\"${BackupEngine.BACKUP_FILENAME}\"\r\n")
            append("Content-Length: $length\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))

        if (includeBody) {
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var sent = 0L
            BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE).use { input ->
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                    sent += read
                }
            }
            out.flush()
            onLog("Sent ${BackupEngine.BACKUP_FILENAME} (${BackupEngine.formatBytes(sent)}) -> $remoteIp")
        } else {
            out.flush()
        }
    }

    private fun sendTextResponse(
        out: OutputStream,
        statusLine: String,
        contentType: String,
        body: String,
        includeBody: Boolean
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $statusLine\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (includeBody) {
            out.write(bodyBytes)
        }
        out.flush()
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
