package com.mrunited.kirimkilat

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Server HTTP kecil untuk berbagi file dengan browser di jaringan yang sama
 * (WiFi / hotspot), tanpa internet.
 *
 * - GET  /          -> halaman HTML: daftar file yang dibagikan + form upload
 * - GET  /file/<i>  -> unduh file ke-i dari daftar shareItems
 * - POST /upload    -> terima file dari browser (multipart/form-data),
 *                      disimpan ke Download/KirimKilat/Dari Browser/
 *
 * CATATAN THREAD: [onLog] dan [onReceived] dipanggil dari thread server,
 * BUKAN main thread. Pemanggil wajib mem-post ke UI thread sendiri
 * (mis. runOnUiThread / Handler) sebelum menyentuh View.
 *
 * Di bawah API 29 penyimpanan upload memakai folder Download publik dan
 * membutuhkan izin WRITE_EXTERNAL_STORAGE dari pemanggil. API 29+ memakai
 * MediaStore dan tidak butuh izin apa pun.
 */
class HttpShare(private val context: Context) {

    /** Log sederhana untuk ditampilkan ke pengguna. Dipanggil dari thread server. */
    var onLog: ((String) -> Unit)? = null

    /** Nama file yang baru diterima dari browser. Dipanggil dari thread server. */
    var onReceived: ((String) -> Unit)? = null

    @Volatile
    private var running = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    private var items: List<SendItem> = emptyList()

    /**
     * Mulai server di [port] dengan daftar file [shareItems].
     * Mengembalikan URL yang dibuka di browser, mis. "http://192.168.1.5:47823/",
     * atau null bila gagal (port terpakai / tidak ada IP lokal / tidak ada WiFi).
     * Bila server sudah jalan, server lama dihentikan dulu.
     */
    @Synchronized
    fun start(port: Int = 47823, shareItems: List<SendItem>): String? {
        stop()
        items = ArrayList(shareItems)

        val ip = localIpv4()
        if (ip == null) {
            log("Tidak ada IP lokal. Nyalakan WiFi atau hotspot dulu.")
            return null
        }

        val socket: ServerSocket = try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(java.net.InetSocketAddress(port))
            s
        } catch (e: Exception) {
            log("Gagal membuka port $port: ${e.message}")
            return null
        }

        serverSocket = socket
        pool = Executors.newFixedThreadPool(4, DaemonThreadFactory("kirimkilat-http"))
        running = true

        val thread = Thread({ acceptLoop(socket) }, "kirimkilat-http-accept")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()

        val url = "http://$ip:${socket.localPort}/"
        log("Server browser jalan di $url")
        return url
    }

    /** Hentikan server. Aman dipanggil berkali-kali / saat belum jalan. */
    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // abaikan
        }
        serverSocket = null
        try {
            pool?.shutdownNow()
        } catch (e: Exception) {
            // abaikan
        }
        pool = null
        acceptThread = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client: Socket = try {
                socket.accept()
            } catch (e: Exception) {
                if (running) log("Server berhenti: ${e.message}")
                break
            }
            val executor = pool
            if (executor == null) {
                closeQuietly(client)
                break
            }
            try {
                executor.execute { handleClient(client) }
            } catch (e: Exception) {
                closeQuietly(client)
            }
        }
    }

    // ------------------------------------------------------------------
    // Penanganan satu koneksi HTTP
    // ------------------------------------------------------------------

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 120_000
            val input = BufferedInputStream(client.getInputStream(), 64 * 1024)
            val output = BufferedOutputStream(client.getOutputStream(), 64 * 1024)

            val requestLine = readLine(input)
            if (requestLine.isNullOrEmpty()) {
                closeQuietly(client)
                return
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendHtml(output, 400, "Bad Request", pageError("Permintaan tidak dikenali."))
                closeQuietly(client)
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val rawPath = parts[1].substringBefore('?')

            val headers = HashMap<String, String>()
            var headerCount = 0
            while (headerCount < 100) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
                headerCount++
            }

            when {
                method == "GET" && (rawPath == "/" || rawPath == "/index.html") -> {
                    sendHtml(output, 200, "OK", pageHome())
                }
                method == "GET" && rawPath.startsWith("/file/") -> {
                    val index = rawPath.removePrefix("/file/").toIntOrNull()
                    val item = if (index != null) items.getOrNull(index) else null
                    if (item == null) {
                        sendHtml(output, 404, "Not Found", pageError("File tidak ditemukan."))
                    } else {
                        sendFile(output, item)
                    }
                }
                method == "POST" && rawPath == "/upload" -> {
                    handleUpload(input, output, headers)
                }
                method == "GET" || method == "POST" -> {
                    sendHtml(output, 404, "Not Found", pageError("Halaman tidak ditemukan."))
                }
                else -> {
                    sendHtml(output, 405, "Method Not Allowed", pageError("Metode tidak didukung."))
                }
            }
            try {
                output.flush()
            } catch (e: Exception) {
                // abaikan
            }
        } catch (e: Exception) {
            // Koneksi putus di tengah jalan itu wajar (browser ditutup dsb).
            log("Koneksi browser terputus: ${e.message}")
        } finally {
            closeQuietly(client)
        }
    }

    private fun sendFile(output: OutputStream, item: SendItem) {
        val stream: InputStream? = try {
            context.contentResolver.openInputStream(item.uri)
        } catch (e: Exception) {
            null
        }
        if (stream == null) {
            sendHtml(output, 404, "Not Found", pageError("File sudah tidak bisa dibaca di HP."))
            return
        }
        log("Browser mengunduh: ${item.name}")
        stream.use { input ->
            val head = StringBuilder()
            head.append("HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: ").append(mimeOf(item.name)).append("\r\n")
            if (item.size > 0) {
                head.append("Content-Length: ").append(item.size).append("\r\n")
            }
            head.append("Content-Disposition: attachment; filename=\"")
                .append(asciiFallbackName(item.name))
                .append("\"; filename*=UTF-8''")
                .append(percentEncode(item.name))
                .append("\r\n")
            head.append("Connection: close\r\n")
            head.append("\r\n")
            output.write(head.toString().toByteArray(Charsets.UTF_8))

            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }
    }

    // ------------------------------------------------------------------
    // Upload dari browser (POST /upload, multipart/form-data)
    // ------------------------------------------------------------------

    private fun handleUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val contentType = headers["content-type"] ?: ""
        val boundary = extractBoundary(contentType)
        if (boundary.isNullOrEmpty()) {
            sendHtml(output, 400, "Bad Request", pageError("Format upload tidak dikenali."))
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength == null || contentLength < 0) {
            // Transfer-Encoding: chunked tidak didukung parser sederhana ini.
            sendHtml(output, 411, "Length Required", pageError("Upload tanpa Content-Length tidak didukung."))
            return
        }

        // Badan request ditampung dulu ke file sementara supaya file besar
        // tidak memenuhi memori, baru diurai dari disk.
        val temp = File.createTempFile("upload-", ".tmp", context.cacheDir)
        try {
            FileOutputStream(temp).use { fileOut ->
                var remaining = contentLength
                val buffer = ByteArray(64 * 1024)
                while (remaining > 0) {
                    val toRead = if (remaining > buffer.size) buffer.size else remaining.toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read < 0) break
                    fileOut.write(buffer, 0, read)
                    remaining -= read
                }
            }

            val saved = parseMultipart(temp, boundary)
            if (saved.isEmpty()) {
                sendHtml(output, 400, "Bad Request", pageError("Tidak ada file yang diterima. Pilih file dulu, lalu tekan Kirim."))
            } else {
                for (name in saved) {
                    log("Diterima dari browser: $name")
                    try {
                        onReceived?.invoke(name)
                    } catch (e: Exception) {
                        // callback pemanggil error jangan sampai menjatuhkan server
                    }
                }
                sendHtml(output, 200, "OK", pageUploaded(saved))
            }
        } catch (e: Exception) {
            log("Upload dari browser gagal: ${e.message}")
            try {
                sendHtml(output, 500, "Internal Server Error", pageError("Gagal menyimpan file di HP."))
            } catch (ignored: Exception) {
                // abaikan
            }
        } finally {
            try {
                temp.delete()
            } catch (e: Exception) {
                // abaikan
            }
        }
    }

    private fun extractBoundary(contentType: String): String? {
        if (!contentType.lowercase(Locale.US).startsWith("multipart/form-data")) return null
        for (part in contentType.split(";")) {
            val trimmed = part.trim()
            if (trimmed.lowercase(Locale.US).startsWith("boundary=")) {
                var value = trimmed.substring("boundary=".length).trim()
                if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length - 1)
                }
                return value.ifEmpty { null }
            }
        }
        return null
    }

    /**
     * Urai file multipart di [temp], simpan setiap bagian yang punya filename,
     * kembalikan daftar nama file yang berhasil disimpan.
     */
    private fun parseMultipart(temp: File, boundary: String): List<String> {
        val delimiter = "--$boundary".toByteArray(Charsets.UTF_8)
        val saved = ArrayList<String>()
        RandomAccessFile(temp, "r").use { raf ->
            val offsets = findDelimiterOffsets(raf, delimiter)
            if (offsets.size < 2) return saved

            for (i in 0 until offsets.size - 1) {
                val delimStart = offsets[i]
                val afterDelim = delimStart + delimiter.size
                // "--" setelah delimiter = penanda akhir, bukan bagian baru.
                if (byteAt(raf, afterDelim) == '-'.code && byteAt(raf, afterDelim + 1) == '-'.code) {
                    break
                }
                // Lewati CRLF setelah delimiter.
                var partStart = afterDelim
                if (byteAt(raf, partStart) == '\r'.code && byteAt(raf, partStart + 1) == '\n'.code) {
                    partStart += 2
                }
                // Data bagian berakhir tepat sebelum CRLF milik delimiter berikutnya.
                val partEnd = offsets[i + 1] - 2
                if (partEnd <= partStart) continue

                val headerEnd = findHeaderEnd(raf, partStart, partEnd) ?: continue
                val headerBytes = readRange(raf, partStart, headerEnd - partStart)
                val headerText = String(headerBytes, Charsets.UTF_8)
                val fileName = fileNameFromHeaders(headerText) ?: continue
                val cleanName = sanitizeFileName(fileName)
                if (cleanName.isEmpty()) continue

                val dataStart = headerEnd + 4 // lewati \r\n\r\n
                val dataLength = partEnd - dataStart
                if (dataLength < 0) continue

                val storedName = saveToDownloads(cleanName) { out ->
                    copyRange(raf, dataStart, dataLength, out)
                }
                if (storedName != null) saved.add(storedName)
            }
        }
        return saved
    }

    /**
     * Cari semua posisi delimiter "--boundary" yang sah: di awal badan atau
     * didahului CRLF, dan diikuti CRLF (bagian berikutnya) atau "--" (akhir).
     * Syarat ini membuat kemunculan boundary di tengah isi file yang tidak
     * diawali CRLF tidak ikut terhitung.
     */
    private fun findDelimiterOffsets(raf: RandomAccessFile, delimiter: ByteArray): List<Long> {
        val length = raf.length()
        val candidates = ArrayList<Long>()
        val seen = HashSet<Long>()
        val chunk = ByteArray(64 * 1024)
        var carry = ByteArray(0)
        var pos = 0L
        raf.seek(0)
        while (pos < length) {
            val read = raf.read(chunk)
            if (read < 0) break
            val combined = ByteArray(carry.size + read)
            System.arraycopy(carry, 0, combined, 0, carry.size)
            System.arraycopy(chunk, 0, combined, carry.size, read)
            val baseOffset = pos - carry.size

            var searchFrom = 0
            while (true) {
                val idx = indexOf(combined, delimiter, searchFrom)
                if (idx < 0) break
                val absolute = baseOffset + idx
                if (seen.add(absolute)) {
                    candidates.add(absolute)
                }
                searchFrom = idx + 1
            }

            val keep = minOf(delimiter.size - 1, combined.size)
            carry = combined.copyOfRange(combined.size - keep, combined.size)
            pos += read
        }

        val valid = ArrayList<Long>()
        for (offset in candidates) {
            val beforeOk = offset == 0L ||
                (byteAt(raf, offset - 2) == '\r'.code && byteAt(raf, offset - 1) == '\n'.code)
            if (!beforeOk) continue
            val after = offset + delimiter.size
            val afterOk =
                (byteAt(raf, after) == '\r'.code && byteAt(raf, after + 1) == '\n'.code) ||
                    (byteAt(raf, after) == '-'.code && byteAt(raf, after + 1) == '-'.code)
            if (afterOk) valid.add(offset)
        }
        return valid
    }

    /** Posisi awal "\r\n\r\n" pemisah header dan data, dicari maks 16 KB pertama bagian. */
    private fun findHeaderEnd(raf: RandomAccessFile, partStart: Long, partEnd: Long): Long? {
        val scanLength = minOf(partEnd - partStart, 16 * 1024L)
        if (scanLength < 4) return null
        val bytes = readRange(raf, partStart, scanLength)
        val marker = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        val idx = indexOf(bytes, marker, 0)
        return if (idx < 0) null else partStart + idx
    }

    private fun fileNameFromHeaders(headerText: String): String? {
        for (line in headerText.split("\r\n")) {
            if (!line.lowercase(Locale.US).startsWith("content-disposition:")) continue
            // Bentuk RFC 5987: filename*=UTF-8''nama%20file.pdf
            val star = Regex("filename\\*=([^;]+)").find(line)
            if (star != null) {
                var value = star.groupValues[1].trim().trim('"')
                val firstQuote = value.indexOf('\'')
                val secondQuote = if (firstQuote >= 0) value.indexOf('\'', firstQuote + 1) else -1
                if (secondQuote >= 0) value = value.substring(secondQuote + 1)
                val decoded = percentDecode(value)
                if (decoded.isNotEmpty()) return decoded
            }
            val quoted = Regex("filename=\"([^\"]*)\"").find(line)
            if (quoted != null) {
                val value = quoted.groupValues[1]
                return if (value.isEmpty()) null else value
            }
            val bare = Regex("filename=([^;]+)").find(line)
            if (bare != null) {
                val value = bare.groupValues[1].trim().trim('"')
                return if (value.isEmpty()) null else value
            }
            return null
        }
        return null
    }

    /**
     * Simpan isi file (ditulis oleh [writeBody]) ke
     * Download/KirimKilat/Dari Browser/. Mengembalikan nama akhir yang
     * tersimpan, atau null bila gagal.
     */
    private fun saveToDownloads(fileName: String, writeBody: (OutputStream) -> Unit): String? {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                saveViaMediaStore(fileName, writeBody)
            } else {
                saveViaPublicPath(fileName, writeBody)
            }
        } catch (e: Exception) {
            log("Gagal menyimpan $fileName: ${e.message}")
            null
        }
    }

    private fun saveViaMediaStore(fileName: String, writeBody: (OutputStream) -> Unit): String? {
        val resolver = context.contentResolver
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(fileName))
        values.put(
            MediaStore.MediaColumns.RELATIVE_PATH,
            Environment.DIRECTORY_DOWNLOADS + "/KirimKilat/Dari Browser"
        )
        values.put(MediaStore.MediaColumns.IS_PENDING, 1)

        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("stream kosong")
            BufferedOutputStream(out, 64 * 1024).use { buffered -> writeBody(buffered) }

            val done = ContentValues()
            done.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, done, null, null)

            // MediaStore bisa mengganti nama bila sudah ada file senama;
            // baca nama aslinya supaya laporan ke pengguna akurat.
            return queryDisplayName(uri) ?: fileName
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                // abaikan
            }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaPublicPath(fileName: String, writeBody: (OutputStream) -> Unit): String? {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(File(downloads, "KirimKilat"), "Dari Browser")
        if (!dir.exists() && !dir.mkdirs()) {
            log("Tidak bisa membuat folder ${dir.absolutePath}. Izin penyimpanan belum diberikan?")
            return null
        }
        val target = uniqueFile(dir, fileName)
        BufferedOutputStream(FileOutputStream(target), 64 * 1024).use { out -> writeBody(out) }
        return target.name
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val first = File(dir, fileName)
        if (!first.exists()) return first
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 1
        while (true) {
            val candidate = File(dir, "$base ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Halaman HTML
    // ------------------------------------------------------------------

    private fun pageHome(): String {
        val sb = StringBuilder()
        sb.append("<h1>KirimKilat</h1>")
        sb.append("<p>HP dan komputer harus terhubung ke WiFi / hotspot yang sama.</p>")

        sb.append("<h2>Unduh dari HP</h2>")
        val current = items
        if (current.isEmpty()) {
            sb.append("<p>Belum ada file yang dibagikan dari HP.</p>")
        } else {
            sb.append("<ul>")
            for ((index, item) in current.withIndex()) {
                sb.append("<li><a href=\"/file/").append(index).append("\">")
                    .append(escapeHtml(item.name)).append("</a>")
                if (item.size > 0) {
                    sb.append(" <small>(").append(humanSize(item.size)).append(")</small>")
                }
                if (item.relativePath.isNotEmpty() && item.relativePath != item.name) {
                    sb.append("<br><small>").append(escapeHtml(item.relativePath)).append("</small>")
                }
                sb.append("</li>")
            }
            sb.append("</ul>")
        }

        sb.append("<h2>Kirim ke HP</h2>")
        sb.append("<form method=\"post\" action=\"/upload\" enctype=\"multipart/form-data\">")
        sb.append("<p><input type=\"file\" name=\"file\" multiple></p>")
        sb.append("<p><button type=\"submit\">Kirim ke HP</button></p>")
        sb.append("</form>")
        sb.append("<p><small>File yang dikirim masuk ke folder Download/KirimKilat/Dari Browser di HP.</small></p>")
        return wrapPage("KirimKilat", sb.toString())
    }

    private fun pageUploaded(names: List<String>): String {
        val sb = StringBuilder()
        sb.append("<h1>Berhasil terkirim</h1>")
        sb.append("<p>File berikut sudah masuk ke HP (folder Download/KirimKilat/Dari Browser):</p><ul>")
        for (name in names) {
            sb.append("<li>").append(escapeHtml(name)).append("</li>")
        }
        sb.append("</ul><p><a href=\"/\">Kembali</a></p>")
        return wrapPage("Berhasil terkirim", sb.toString())
    }

    private fun pageError(message: String): String {
        return wrapPage(
            "KirimKilat",
            "<h1>KirimKilat</h1><p>" + escapeHtml(message) + "</p><p><a href=\"/\">Kembali</a></p>"
        )
    }

    private fun wrapPage(title: String, body: String): String {
        return "<!DOCTYPE html>\n" +
            "<html lang=\"id\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>" + escapeHtml(title) + "</title>" +
            "<style>body{font-family:sans-serif;margin:24px;line-height:1.5;color:#222}" +
            "h1{font-size:24px}h2{font-size:18px;margin-top:28px}" +
            "button{font-size:16px;padding:10px 20px}li{margin:6px 0}" +
            "small{color:#666}</style></head><body>" + body + "</body></html>"
    }

    private fun sendHtml(output: OutputStream, code: Int, reason: String, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    // ------------------------------------------------------------------
    // Helper kecil
    // ------------------------------------------------------------------

    private fun log(message: String) {
        try {
            onLog?.invoke(message)
        } catch (e: Exception) {
            // abaikan
        }
    }

    /** Baca satu baris header (diakhiri \n), tanpa CRLF. Null bila stream habis. */
    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var count = 0
        while (count < 8192) {
            val b = input.read()
            if (b < 0) {
                return if (bytes.size() == 0) null else String(bytes.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) break
            bytes.write(b)
            count++
        }
        var line = String(bytes.toByteArray(), Charsets.UTF_8)
        if (line.endsWith("\r")) line = line.substring(0, line.length - 1)
        return line
    }

    private fun byteAt(raf: RandomAccessFile, position: Long): Int {
        if (position < 0 || position >= raf.length()) return -1
        raf.seek(position)
        return raf.read()
    }

    private fun readRange(raf: RandomAccessFile, start: Long, length: Long): ByteArray {
        val size = length.toInt()
        val bytes = ByteArray(size)
        raf.seek(start)
        raf.readFully(bytes)
        return bytes
    }

    private fun copyRange(raf: RandomAccessFile, start: Long, length: Long, out: OutputStream) {
        raf.seek(start)
        var remaining = length
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val toRead = if (remaining > buffer.size) buffer.size else remaining.toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val lastStart = haystack.size - needle.size
        var i = if (from < 0) 0 else from
        while (i <= lastStart) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun sanitizeFileName(raw: String): String {
        var name = raw.replace('\\', '/')
        name = name.substringAfterLast('/')
        val cleaned = StringBuilder()
        for (ch in name) {
            if (ch.code < 32 || ch == '/' || ch == '\\' || ch == '"' || ch == ':') {
                cleaned.append('_')
            } else {
                cleaned.append(ch)
            }
        }
        var result = cleaned.toString().trim().trim('.')
        if (result.isEmpty() || result == "." || result == "..") result = "file"
        if (result.length > 180) result = result.substring(0, 180)
        return result
    }

    private fun asciiFallbackName(name: String): String {
        val sb = StringBuilder()
        for (ch in name) {
            if (ch.code in 32..126 && ch != '"' && ch != '\\') sb.append(ch) else sb.append('_')
        }
        val result = sb.toString().trim()
        return if (result.isEmpty()) "file" else result
    }

    private fun percentEncode(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(String.format(Locale.US, "%02X", c))
            }
        }
        return sb.toString()
    }

    private fun percentDecode(value: String): String {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.write(hex)
                    i += 3
                    continue
                }
            }
            bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun escapeHtml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }

    private fun humanSize(size: Long): String {
        if (size < 1024) return "$size B"
        val kb = size / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun mimeOf(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (e: Exception) {
            // abaikan
        }
    }

    /**
     * IP IPv4 lokal terbaik untuk dibuka dari perangkat lain:
     * utamakan interface WiFi (wlan) / hotspot (ap), alamat privat 192.168.x.x.
     */
    private fun localIpv4(): String? {
        var best: String? = null
        var bestScore = -1
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                try {
                    if (!iface.isUp || iface.isLoopback) continue
                } catch (e: Exception) {
                    continue
                }
                val ifaceName = (iface.name ?: "").lowercase(Locale.US)
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address: InetAddress = addresses.nextElement()
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val host = address.hostAddress ?: continue

                    var score = 0
                    if (ifaceName.startsWith("wlan")) score += 40
                    if (ifaceName.startsWith("ap")) score += 35
                    if (ifaceName.startsWith("eth")) score += 20
                    if (address.isSiteLocalAddress) score += 10
                    if (host.startsWith("192.168.")) score += 5
                    if (score > bestScore) {
                        bestScore = score
                        best = host
                    }
                }
            }
        } catch (e: Exception) {
            log("Gagal membaca IP lokal: ${e.message}")
        }
        return best
    }

    private class DaemonThreadFactory(private val prefix: String) : ThreadFactory {
        private var counter = 0
        override fun newThread(runnable: Runnable): Thread {
            counter++
            val thread = Thread(runnable, "$prefix-$counter")
            thread.isDaemon = true
            return thread
        }
    }
}
