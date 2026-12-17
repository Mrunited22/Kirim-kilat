package com.mrunited.kirimkilat

import android.app.ActivityManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.min

/**
 * Protokol transfer KirimKilat (TCP, DataInputStream/DataOutputStream.writeUTF).
 *
 * Alur:
 * 1. Koneksi kontrol (1 koneksi):
 *    Sender   -> "KIRIMKILAT1", deviceName, int jumlahFile,
 *                per file: name, long size, relativePath, sha256hex
 *                (sha256 dihitung sender dari uri sebelum menghubungi penerima).
 *    Receiver -> "REJECT"
 *             atau "ACCEPT", per file long offsetResume, UTF sessionId.
 *                offsetResume = ukuran file .part yang sudah ada di penerima
 *                (0 bila tidak ada atau lebih besar dari ukuran file).
 *    Di akhir sender mengirim "FINISH" + boolean sukses di koneksi kontrol
 *    (best-effort; penerima juga selesai sendiri bila semua file DONE).
 *
 * 2. Koneksi data per file (paralel, maks 4 stream bersamaan, file terbesar
 *    didahulukan). Tiap stream adalah koneksi TCP terpisah:
 *    Sender   -> "KIRIMKILAT1-STREAM", sessionId, int fileIndex
 *    Receiver -> "OFFSET", long offsetResumeTerkini
 *                (dibaca ulang dari .part, jadi reconnect selalu resume dari
 *                posisi terakhir yang benar-benar tersimpan)
 *    Sender   -> boolean terkompresGzip, long ukuranAsli, long ukuranKirim
 *                (ukuranKirim = ukuranAsli - offset untuk kiriman mentah;
 *                 -1 untuk GZIP karena ukuran hasil kompresi baru diketahui
 *                 sambil streaming, akhir stream ditandai gzip EOF +
 *                 shutdownOutput)
 *    Receiver -> "READY" atau "ERROR <pesan>"
 *    Sender   -> data (chunk 256KB), lalu shutdownOutput
 *    Receiver -> "DONE" | "BADCHECKSUM <name>" | "RETRY <pesan>" | "ERROR <pesan>"
 *                setelah file lengkap, SHA-256 file asli terverifikasi, dan
 *                .part di-rename menjadi nama asli.
 *
 * Kecepatan (target desain, bukan jaminan angka; hasil nyata tergantung
 * WiFi, storage, dan HP kedua pihak): TCP_NODELAY, buffer socket 1MB,
 * BufferedInput/OutputStream 256KB, chunk streaming 256KB, sampai 4 file
 * paralel lewat koneksi terpisah, checksum dihitung paralel (maks 4 thread),
 * dan GZIP level tercepat hanya untuk ekstensi yang memang bisa dikompres
 * (txt, csv, json, xml, log, doc, xls, ppt, bmp, wav) dan hanya bila mulai
 * dari offset 0. Video/foto/zip/mp3 dan format terkompres lain dikirim
 * mentah apa adanya. Checksum selalu atas file asli (sebelum kompresi /
 * sesudah dekompresi).
 *
 * File tunggal yang sangat besar TIDAK dipecah menjadi range paralel:
 * resume .part di MediaStore tidak mendukung tulis acak (random access)
 * yang andal, dan memecah range akan membuat resume + verifikasi checksum
 * jauh lebih rawan rusak. Paralel dilakukan antar-file saja.
 *
 * Auto-reconnect: bila koneksi data putus di tengah (atau checksum gagal),
 * sender menyambung ulang maks 3x per file dan melanjutkan dari offset
 * .part terbaru yang dilaporkan penerima. File .part tidak dihapus saat
 * gagal, jadi transfer berikutnya ke penerima yang sama bisa resume.
 *
 * Tujuan simpan: Download/KirimKilat/<namaPengirim>/<relativePath>.
 * relativePath adalah path tujuan relatif TERMASUK nama file
 * (mis. "FolderKu/foto.jpg"); bila kosong dipakai name, bila berakhiran "/"
 * ditambah name. API 29+ memakai MediaStore Downloads (RELATIVE_PATH),
 * di bawahnya folder Download publik langsung.
 * Resume .part di path file langsung (< API 29) selalu akurat. Di
 * MediaStore resume bersifat best-effort: entri .part yang sudah ada dicari
 * berdasarkan RELATIVE_PATH + DISPLAY_NAME, ukurannya dibaca dari file
 * descriptor, lalu dibuka mode append ("wa"); bila entri tidak ketemu atau
 * append ditolak perangkat, offset kembali 0 dan file dikirim ulang dari
 * awal (tetap benar, hanya tidak hemat).
 *
 * Progress: bytesDone/bytesTotal adalah total KESELURUHAN transfer
 * (semua file), sedangkan fileIndex/fileName menunjuk file aktif yang
 * memicu callback. speedBps adalah kecepatan efektif agregat semua stream
 * dalam byte file-asli per detik (dengan GZIP bisa di atas kecepatan
 * jaringan mentah), etaSec perkiraan sisa seluruh transfer (-1 bila belum
 * bisa diperkirakan). Callback dibatasi ~200ms dan dipanggil dari thread
 * latar (bukan UI thread); pemanggil wajib memposting ke UI sendiri.
 * Semua IO blocking di thread pemanggil, kecuali stream paralel penerima
 * dan penghitung checksum sender yang memakai thread pekerja internal.
 */

data class SendItem(val uri: android.net.Uri, val name: String, val size: Long, val relativePath: String)

data class IncomingFile(val name: String, val size: Long, val relativePath: String, val sha256: String)

interface TransferListener {
    fun onProgress(fileIndex: Int, totalFiles: Int, fileName: String, bytesDone: Long, bytesTotal: Long, speedBps: Long, etaSec: Long)
    fun onDone(success: Boolean, message: String)
    fun onLog(msg: String)
}

object Protocol {
    const val TCP_PORT = 47821
    const val UDP_PORT = 47822
}

// ---------- konstanta internal ----------

private const val MAGIC = "KIRIMKILAT1"
private const val STREAM_MAGIC = "KIRIMKILAT1-STREAM"
private const val CHUNK = 256 * 1024            // chunk streaming + buffer IO
private const val SOCKET_BUFFER = 1024 * 1024   // buffer kirim/terima socket
private const val MAX_STREAMS = 4               // stream paralel maksimum

/**
 * Jumlah stream adaptif 1-4 menurut RAM + core HP ini, supaya HP lemah
 * tidak freeze saat transfer. Protokol tidak berubah: tiap stream tetap
 * koneksi terpisah, pihak lawan tidak peduli jumlahnya.
 */
private fun adaptiveStreams(context: Context): Int {
    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    var totalMem = 0L
    var lowRam = false
    try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null) {
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            totalMem = info.totalMem
            lowRam = am.isLowRamDevice
        }
    } catch (e: Exception) { }
    val byRam = when {
        lowRam || (totalMem in 1 until 2_000_000_000L) -> 1
        totalMem in 1 until 3_500_000_000L -> 2
        totalMem in 1 until 6_500_000_000L -> 3
        else -> MAX_STREAMS
    }
    return minOf(byRam, cores, MAX_STREAMS).coerceAtLeast(1)
}
private const val MAX_RECONNECT = 3             // sambung ulang per file
private const val MAX_FILES = 10_000
private const val GZIP_MIN_SIZE = 64L * 1024    // di bawah ini GZIP tidak sepadan
private const val PROGRESS_THROTTLE_MS = 250L  // maks ~4x/detik ke UI
private const val CONNECT_TIMEOUT_MS = 15_000
private const val HANDSHAKE_TIMEOUT_MS = 30_000
private const val ACCEPT_WAIT_TIMEOUT_MS = 300_000  // menunggu user penerima menekan TERIMA
private const val STREAM_IDLE_TIMEOUT_MS = 60_000   // tidak ada data masuk selama ini = putus
private const val DONE_WAIT_TIMEOUT_MS = 600_000    // penerima memverifikasi checksum file besar
private const val RECEIVER_IDLE_LIMIT_MS = 180_000L // penerima menyerah bila tidak ada aktivitas

private val COMPRESSIBLE_EXTENSIONS = setOf(
    "txt", "csv", "json", "xml", "log", "doc", "xls", "ppt", "bmp", "wav"
)

private class FatalTransferException(message: String) : Exception(message)
private class RetryableTransferException(message: String) : Exception(message)

private data class PreparedItem(val item: SendItem, val size: Long, val sha256: String)

// ---------- util ----------

private fun extensionOf(name: String): String =
    name.substringAfterLast('.', "").lowercase(Locale.US)

private fun isCompressible(name: String): Boolean = extensionOf(name) in COMPRESSIBLE_EXTENSIONS

private val UNSAFE_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

/** Satu segmen path yang aman: tanpa pemisah folder, tanpa "..", panjang wajar. */
private fun sanitizeSegment(raw: String): String {
    var s = raw.replace(UNSAFE_CHARS, "_").trim().trimEnd('.', ' ')
    if (s.isEmpty() || s == "." || s == "..") return "_"
    if (s.length > 180) {
        val ext = s.substringAfterLast('.', "")
        s = if (ext.isNotEmpty() && ext.length <= 10) {
            s.take(180 - ext.length - 1) + "." + ext
        } else {
            s.take(180)
        }
    }
    return s
}

/** Path tujuan relatif (termasuk nama file), sudah disanitasi per segmen. */
private fun destRelativePath(name: String, relativePath: String): String {
    val raw = relativePath.trim().replace('\\', '/')
    val path = when {
        raw.isEmpty() -> name
        raw.endsWith("/") -> raw + name
        else -> raw
    }
    val segments = path.split('/')
        .filter { it.isNotEmpty() && it != "." && it != ".." }
        .map { sanitizeSegment(it) }
    return if (segments.isEmpty()) sanitizeSegment(name) else segments.joinToString("/")
}

private fun hexOf(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        sb.append(digits[v shr 4]).append(digits[v and 0x0F])
    }
    return sb.toString()
}

/** Baca stream sampai habis sambil menghitung SHA-256. Return (hex, jumlahByte). */
private fun sha256Of(input: InputStream): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(CHUNK)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        if (n > 0) {
            digest.update(buffer, 0, n)
            total += n
        }
    }
    return Pair(hexOf(digest.digest()), total)
}

/** Lewati tepat [count] byte; lempar IOException bila stream habis duluan. */
private fun skipFully(input: InputStream, count: Long) {
    var remaining = count
    val scratch = ByteArray(min(CHUNK.toLong(), maxOf(1L, count)).toInt())
    while (remaining > 0) {
        val skipped = input.skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            val n = input.read(scratch, 0, min(scratch.size.toLong(), remaining).toInt())
            if (n < 0) throw IOException("File berubah/berakhir sebelum posisi resume")
            remaining -= n
        }
    }
}

private fun configureSocket(socket: Socket) {
    runCatching { socket.tcpNoDelay = true }
    runCatching { socket.sendBufferSize = SOCKET_BUFFER }
    runCatching { socket.receiveBufferSize = SOCKET_BUFFER }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024 && unit < units.size - 1) {
        value /= 1024
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit]).replace('.', ',')
}

private fun safeLog(listener: TransferListener, lock: Any, msg: String) {
    synchronized(lock) { runCatching { listener.onLog(msg) } }
}

private fun gzipOutput(out: OutputStream): GZIPOutputStream =
    object : GZIPOutputStream(out, CHUNK) {
        init {
            // Level tercepat: di LAN, CPU kompresi lebih menentukan daripada rasio.
            def.setLevel(Deflater.BEST_SPEED)
        }
    }

/**
 * Penghitung progress agregat yang aman dipanggil dari banyak stream.
 * Callback ke listener diserialkan dan dibatasi ~200ms (kecuali force).
 */
private class ProgressTracker(
    private val totalFiles: Int,
    private val totalBytes: Long,
    private val listener: TransferListener
) {
    private val perFile = AtomicLongArray(totalFiles)
    private val lock = Any()
    private var baseBytes = 0L                 // byte yang sudah ada dari resume
    private var startNanos = System.nanoTime()
    private var lastCallbackNanos = 0L
    private var lastCallbackBytes = 0L
    private var speedEma = 0.0

    fun setInitial(index: Int, bytes: Long) {
        perFile.set(index, bytes.coerceAtLeast(0))
        synchronized(lock) {
            baseBytes = sumDone()
            lastCallbackBytes = baseBytes
            lastCallbackNanos = System.nanoTime()
            startNanos = lastCallbackNanos
        }
    }

    fun update(index: Int, fileName: String, bytes: Long, force: Boolean = false) {
        perFile.set(index, bytes.coerceAtLeast(0))
        synchronized(lock) {
            val now = System.nanoTime()
            if (!force && lastCallbackNanos != 0L &&
                now - lastCallbackNanos < PROGRESS_THROTTLE_MS * 1_000_000L
            ) return
            val done = sumDone()
            if (lastCallbackNanos != 0L) {
                val elapsedSec = (now - lastCallbackNanos) / 1_000_000_000.0
                if (elapsedSec >= 0.1) {
                    val instant = (done - lastCallbackBytes) / elapsedSec
                    if (instant >= 0) {
                        speedEma = if (speedEma == 0.0) instant else speedEma * 0.7 + instant * 0.3
                    }
                }
            }
            lastCallbackNanos = now
            lastCallbackBytes = done
            var speed = speedEma
            if (speed <= 0.0) {
                // Cadangan: kecepatan rata-rata sejak mulai (di luar byte resume).
                val elapsedSec = (now - startNanos) / 1_000_000_000.0
                if (elapsedSec > 0 && done > baseBytes) speed = (done - baseBytes) / elapsedSec
            }
            val remaining = (totalBytes - done).coerceAtLeast(0)
            val eta = when {
                remaining == 0L -> 0L
                speed > 0 -> (remaining / speed).toLong()
                else -> -1L
            }
            runCatching {
                listener.onProgress(
                    index, totalFiles, fileName, done, totalBytes, speed.toLong(), eta
                )
            }
        }
    }

    private fun sumDone(): Long {
        var sum = 0L
        for (i in 0 until totalFiles) sum += perFile.get(i)
        return sum
    }
}

// ---------- tujuan simpan (.part) ----------

/**
 * Satu file tujuan dalam keadaan .part. Implementasi file langsung (< API 29)
 * dan MediaStore Downloads (API 29+). Semua method dipanggil dari satu
 * stream pada satu waktu untuk file yang sama.
 */
private interface PartSink {
    /** Ukuran .part saat ini (0 bila belum ada). */
    fun currentSize(): Long

    /**
     * Buka .part untuk ditulis mulai [offset]: offset 0 = potong/buat baru,
     * offset > 0 = append. Bila append gagal, pemanggil mencoba offset 0.
     */
    fun openForWrite(offset: Long): OutputStream

    fun openForRead(): InputStream?

    /** Rename .part menjadi nama asli (menimpa file lama bernama sama). */
    fun finalizeFile(): Boolean

    fun deletePart()
}

private class FilePartSink(dir: File, private val finalName: String) : PartSink {
    private val partFile = File(dir, "$finalName.part")
    private val finalFile = File(dir, finalName)

    override fun currentSize(): Long = if (partFile.isFile) partFile.length() else 0L

    override fun openForWrite(offset: Long): OutputStream {
        val parent = partFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        return FileOutputStream(partFile, offset > 0)
    }

    override fun openForRead(): InputStream? =
        if (partFile.isFile) FileInputStream(partFile) else null

    override fun finalizeFile(): Boolean {
        if (!partFile.isFile) return false
        if (finalFile.exists()) finalFile.delete()
        return partFile.renameTo(finalFile)
    }

    override fun deletePart() {
        runCatching { partFile.delete() }
    }
}

/**
 * MediaStore Downloads (hanya dipakai bila SDK >= 29). Resume best-effort:
 * entri .part dicari dari RELATIVE_PATH + DISPLAY_NAME; bila tidak ketemu
 * atau mode append "wa" ditolak, pemanggil mengulang dari offset 0.
 */
private class MediaPartSink(
    private val context: Context,
    private val relativeDir: String,   // mis. "Download/KirimKilat/Budi/FolderKu"
    private val finalName: String
) : PartSink {
    private val partName = "$finalName.part"
    private var partUri: Uri? = null

    private fun queryEntry(displayName: String): Pair<Uri, Long?>? {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE
        )
        // RELATIVE_PATH tersimpan bisa dengan atau tanpa "/" di akhir.
        val selection = "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH}=?) AND " +
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(relativeDir, "$relativeDir/", displayName)
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val size = if (cursor.isNull(2)) null else cursor.getLong(2)
                val uri = ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                )
                return Pair(uri, size)
            }
        }
        return null
    }

    override fun currentSize(): Long {
        val found = runCatching { queryEntry(partName) }.getOrNull()
        if (found != null) partUri = found.first
        val uri = partUri ?: return 0L
        // Ukuran dari file descriptor paling akurat (kolom SIZE bisa basi).
        val statSize = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull()
        if (statSize != null && statSize >= 0) return statSize
        if (found?.second != null && found.second!! >= 0) return found.second!!
        // Terakhir: hitung manual. Bila gagal, anggap 0 (kirim ulang dari awal).
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(CHUNK)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                }
                total
            } ?: 0L
        }.getOrElse {
            partUri = null
            0L
        }
    }

    override fun openForWrite(offset: Long): OutputStream {
        val resolver = context.contentResolver
        var uri = partUri
        if (uri == null) {
            uri = runCatching { queryEntry(partName)?.first }.getOrNull()
            if (uri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, partName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                }
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Tidak bisa membuat file di folder Download")
            }
            partUri = uri
        }
        val mode = if (offset > 0) "wa" else "wt"
        return resolver.openOutputStream(uri, mode)
            ?: throw IOException("Tidak bisa membuka file tujuan untuk ditulis")
    }

    override fun openForRead(): InputStream? {
        val uri = partUri ?: runCatching { queryEntry(partName)?.first }.getOrNull()
            ?.also { partUri = it }
            ?: return null
        return context.contentResolver.openInputStream(uri)
    }

    override fun finalizeFile(): Boolean {
        val uri = partUri ?: return false
        // Timpa file lama bernama sama bila bisa dihapus; bila tidak bisa
        // (milik aplikasi lain), MediaStore mungkin memberi nama "(1)".
        runCatching {
            val existing = queryEntry(finalName)
            if (existing != null && existing.first != uri) {
                context.contentResolver.delete(existing.first, null, null)
            }
        }
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extensionOf(finalName))
            ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
        }
        return runCatching {
            context.contentResolver.update(uri, values, null, null) > 0
        }.getOrDefault(false)
    }

    override fun deletePart() {
        val uri = partUri
        partUri = null
        if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
    }
}

private fun createSink(context: Context, senderName: String, destRel: String): PartSink {
    val segments = destRel.split('/')
    val finalName = segments.last()
    val dirSegments = segments.dropLast(1)
    return if (Build.VERSION.SDK_INT >= 29) {
        val relativeDir = buildString {
            append(Environment.DIRECTORY_DOWNLOADS)
            append("/KirimKilat/")
            append(sanitizeSegment(senderName))
            for (segment in dirSegments) {
                append('/')
                append(segment)
            }
        }
        MediaPartSink(context, relativeDir, finalName)
    } else {
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        ) ?: throw IOException("Folder Download tidak tersedia")
        var dir = File(File(downloads, "KirimKilat"), sanitizeSegment(senderName))
        for (segment in dirSegments) dir = File(dir, segment)
        FilePartSink(dir, finalName)
    }
}

// ---------- pengirim ----------

class Sender(private val context: android.content.Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val logLock = Any()

    /** Blocking; panggil dari thread latar. */
    fun send(
        host: String,
        port: Int = Protocol.TCP_PORT,
        deviceName: String,
        items: List<SendItem>,
        listener: TransferListener
    ) {
        var success = false
        var message = "Gagal mengirim"
        var control: Socket? = null
        try {
            if (items.isEmpty()) throw FatalTransferException("Tidak ada file yang dipilih")
            if (items.size > MAX_FILES) {
                throw FatalTransferException("Terlalu banyak file (maks $MAX_FILES)")
            }
            safeLog(listener, logLock, "Menyiapkan ${items.size} file (menghitung checksum)…")
            val prepared = prepare(items)
            val totalBytes = prepared.sumOf { it.size }

            safeLog(listener, logLock, "Menghubungi $host:$port…")
            val socket = Socket()
            control = socket
            configureSocket(socket)
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = ACCEPT_WAIT_TIMEOUT_MS
            val controlIn = DataInputStream(
                BufferedInputStream(socket.getInputStream(), CHUNK)
            )
            val controlOut = DataOutputStream(
                BufferedOutputStream(socket.getOutputStream(), CHUNK)
            )
            controlOut.writeUTF(MAGIC)
            controlOut.writeUTF(deviceName.take(200))
            controlOut.writeInt(prepared.size)
            for (p in prepared) {
                controlOut.writeUTF(p.item.name.take(500))
                controlOut.writeLong(p.size)
                controlOut.writeUTF(p.item.relativePath.take(4000))
                controlOut.writeUTF(p.sha256)
            }
            controlOut.flush()

            when (val reply = controlIn.readUTF()) {
                "REJECT" -> throw FatalTransferException("Penerima menolak transfer")
                "ACCEPT" -> Unit
                else -> throw FatalTransferException("Jawaban penerima tidak dikenal: $reply")
            }
            val offsets = LongArray(prepared.size) { controlIn.readLong() }
            val sessionId = controlIn.readUTF()
            socket.soTimeout = 0 // koneksi kontrol tidak dibaca lagi oleh sender

            val tracker = ProgressTracker(prepared.size, totalBytes, listener)
            for (i in prepared.indices) {
                val offset = offsets[i]
                tracker.setInitial(i, if (offset in 0..prepared[i].size) offset else 0)
            }
            val resumed = offsets.count { it > 0 }
            val streamCount = min(adaptiveStreams(appContext), prepared.size).coerceAtLeast(1)
            safeLog(
                listener, logLock,
                "Penerima menyetujui. Mengirim ${prepared.size} file " +
                    "(${formatBytes(totalBytes)}), maks $streamCount stream paralel" +
                    if (resumed > 0) ", $resumed file melanjutkan dari posisi sebelumnya." else "."
            )

            // File terbesar didahulukan agar stream paralel selesai berbarengan.
            val executor = Executors.newFixedThreadPool(streamCount) { r ->
                Thread(r, "KirimKilat-Sender").apply { isDaemon = true }
            }
            var firstError: String? = null
            try {
                val futures = prepared.indices
                    .sortedByDescending { prepared[it].size }
                    .map { index ->
                        executor.submit(Callable {
                            sendFileWithRetry(
                                host, port, sessionId, index, prepared[index], tracker, listener
                            )
                            true
                        })
                    }
                for (future in futures) {
                    try {
                        future.get()
                    } catch (e: ExecutionException) {
                        if (firstError == null) {
                            firstError = e.cause?.message ?: "Gagal mengirim salah satu file"
                        }
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        if (firstError == null) firstError = "Pengiriman dibatalkan"
                    }
                }
            } finally {
                executor.shutdownNow()
            }

            if (firstError == null) {
                success = true
                message = "Berhasil mengirim ${prepared.size} file (${formatBytes(totalBytes)})"
            } else {
                message = firstError
            }
            runCatching {
                controlOut.writeUTF("FINISH")
                controlOut.writeBoolean(success)
                controlOut.flush()
            }
        } catch (e: FatalTransferException) {
            message = e.message ?: message
        } catch (e: IOException) {
            message = "Gagal terhubung/mengirim: ${e.message ?: "koneksi bermasalah"}"
        } catch (e: Exception) {
            message = "Gagal mengirim: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { control?.close() }
        }
        runCatching { listener.onDone(success, message) }
    }

    /** Hitung SHA-256 + ukuran sebenarnya di background, maks 2 thread
     *  (lebih dari itu cuma rebutan baca storage di HP lemah). */
    private fun prepare(items: List<SendItem>): List<PreparedItem> {
        val hashThreads = min(min(adaptiveStreams(appContext), 2), items.size).coerceAtLeast(1)
        val executor = Executors.newFixedThreadPool(hashThreads) { r ->
            Thread(r, "KirimKilat-Hash").apply { isDaemon = true }
        }
        try {
            val futures = items.map { item ->
                executor.submit(Callable {
                    val raw = appContext.contentResolver.openInputStream(item.uri)
                        ?: throw FatalTransferException(
                            "Tidak bisa membaca file ${item.name}"
                        )
                    val (sha, count) = BufferedInputStream(raw, CHUNK).use { sha256Of(it) }
                    // Ukuran hasil hitung lebih dipercaya daripada metadata,
                    // karena file bisa berubah sejak dipilih.
                    PreparedItem(item, count, sha)
                })
            }
            return futures.map { future ->
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    val cause = e.cause
                    if (cause is FatalTransferException) throw cause
                    throw FatalTransferException(
                        "Gagal membaca file: ${cause?.message ?: "tidak diketahui"}"
                    )
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw FatalTransferException("Pengiriman dibatalkan")
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun sendFileWithRetry(
        host: String,
        port: Int,
        sessionId: String,
        index: Int,
        prepared: PreparedItem,
        tracker: ProgressTracker,
        listener: TransferListener
    ) {
        var attempt = 0
        while (true) {
            try {
                streamOnce(host, port, sessionId, index, prepared, tracker, listener)
                return
            } catch (e: RetryableTransferException) {
                if (attempt >= MAX_RECONNECT) {
                    throw FatalTransferException(
                        "Gagal mengirim ${prepared.item.name} setelah " +
                            "${MAX_RECONNECT + 1} percobaan: ${e.message}. " +
                            "Bagian yang sudah sampai disimpan penerima untuk dilanjutkan nanti."
                    )
                }
                attempt++
                safeLog(
                    listener, logLock,
                    "Koneksi ${prepared.item.name} terputus (${e.message}). " +
                        "Menyambung ulang $attempt/$MAX_RECONNECT, melanjutkan dari posisi terakhir…"
                )
                try {
                    Thread.sleep(1000L shl (attempt - 1)) // 1, 2, 4 detik
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw FatalTransferException("Pengiriman dibatalkan")
                }
            }
        }
    }

    private fun streamOnce(
        host: String,
        port: Int,
        sessionId: String,
        index: Int,
        prepared: PreparedItem,
        tracker: ProgressTracker,
        listener: TransferListener
    ) {
        val name = prepared.item.name
        val size = prepared.size
        val socket = Socket()
        try {
            configureSocket(socket)
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                throw RetryableTransferException("tidak bisa menyambung (${e.message})")
            }
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val bufferedIn = BufferedInputStream(socket.getInputStream(), CHUNK)
            val bufferedOut = BufferedOutputStream(socket.getOutputStream(), CHUNK)
            val dataIn = DataInputStream(bufferedIn)
            val dataOut = DataOutputStream(bufferedOut)

            try {
                dataOut.writeUTF(STREAM_MAGIC)
                dataOut.writeUTF(sessionId)
                dataOut.writeInt(index)
                dataOut.flush()
                val reply = dataIn.readUTF()
                if (reply != "OFFSET") throw parseErrorReply(reply, "handshake stream")
            } catch (e: IOException) {
                throw RetryableTransferException("handshake gagal (${e.message})")
            }
            val offset = try {
                dataIn.readLong()
            } catch (e: IOException) {
                throw RetryableTransferException("handshake gagal (${e.message})")
            }
            if (offset < 0 || offset > size) {
                throw RetryableTransferException("offset resume tidak valid dari penerima")
            }
            tracker.update(index, name, offset)

            // GZIP hanya dari awal file: stream gzip tidak bisa dilanjutkan
            // dari tengah .part, jadi resume selalu dikirim mentah.
            val compressed = offset == 0L && size >= GZIP_MIN_SIZE && isCompressible(name)
            val transmitSize = if (compressed) -1L else size - offset
            try {
                dataOut.writeBoolean(compressed)
                dataOut.writeLong(size)
                dataOut.writeLong(transmitSize)
                dataOut.flush()
                val ready = dataIn.readUTF()
                if (ready != "READY") throw parseErrorReply(ready, "penerima belum siap")
            } catch (e: IOException) {
                throw RetryableTransferException("handshake gagal (${e.message})")
            }
            if (compressed) {
                safeLog(listener, logLock, "$name dikompres GZIP sambil dikirim…")
            } else if (offset > 0) {
                safeLog(
                    listener, logLock,
                    "$name melanjutkan dari ${formatBytes(offset)} / ${formatBytes(size)}"
                )
            }

            val remaining = size - offset
            if (remaining > 0) {
                val rawInput = try {
                    appContext.contentResolver.openInputStream(prepared.item.uri)
                } catch (e: Exception) {
                    throw FatalTransferException("Tidak bisa membaca file $name: ${e.message}")
                } ?: throw FatalTransferException("Tidak bisa membaca file $name")
                BufferedInputStream(rawInput, CHUNK).use { input ->
                    try {
                        if (offset > 0) skipFully(input, offset)
                    } catch (e: IOException) {
                        throw FatalTransferException(
                            "File $name berubah sejak dipilih: ${e.message}"
                        )
                    }
                    val gzip = if (compressed) gzipOutput(bufferedOut) else null
                    val sink: OutputStream = gzip ?: bufferedOut
                    val buffer = ByteArray(CHUNK)
                    var sent = 0L
                    while (sent < remaining) {
                        val toRead = min(CHUNK.toLong(), remaining - sent).toInt()
                        val n = try {
                            input.read(buffer, 0, toRead)
                        } catch (e: IOException) {
                            throw FatalTransferException(
                                "Gagal membaca file $name: ${e.message}"
                            )
                        }
                        if (n < 0) {
                            throw FatalTransferException(
                                "File $name berubah sejak dipilih (berakhir lebih awal)"
                            )
                        }
                        if (n == 0) continue
                        try {
                            sink.write(buffer, 0, n)
                        } catch (e: IOException) {
                            throw RetryableTransferException(
                                "koneksi putus di tengah kiriman (${e.message})"
                            )
                        }
                        sent += n
                        tracker.update(index, name, offset + sent)
                    }
                    try {
                        gzip?.finish()
                        bufferedOut.flush()
                    } catch (e: IOException) {
                        throw RetryableTransferException(
                            "koneksi putus di akhir kiriman (${e.message})"
                        )
                    }
                }
            } else {
                try {
                    bufferedOut.flush()
                } catch (e: IOException) {
                    throw RetryableTransferException("koneksi putus (${e.message})")
                }
            }

            runCatching { socket.shutdownOutput() }
            socket.soTimeout = DONE_WAIT_TIMEOUT_MS
            val result = try {
                dataIn.readUTF()
            } catch (e: IOException) {
                throw RetryableTransferException(
                    "tidak ada konfirmasi penerima (${e.message})"
                )
            }
            when {
                result == "DONE" -> {
                    tracker.update(index, name, size, force = true)
                    safeLog(listener, logLock, "Selesai: $name (${formatBytes(size)})")
                }
                result.startsWith("BADCHECKSUM") ->
                    throw RetryableTransferException("checksum tidak cocok di penerima")
                result.startsWith("RETRY") ->
                    throw RetryableTransferException(
                        result.removePrefix("RETRY").trim()
                            .ifEmpty { "penerima meminta kirim ulang" }
                    )
                result.startsWith("ERROR") ->
                    throw FatalTransferException(
                        result.removePrefix("ERROR").trim()
                            .ifEmpty { "Penerima gagal menyimpan $name" }
                    )
                else ->
                    throw RetryableTransferException("jawaban penerima tidak dikenal: $result")
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    /** Ubah balasan bukan-OK saat handshake menjadi exception yang sesuai. */
    private fun parseErrorReply(reply: String, stage: String): Exception = when {
        reply.startsWith("ERROR") -> FatalTransferException(
            reply.removePrefix("ERROR").trim().ifEmpty { "Penerima menolak $stage" }
        )
        reply.startsWith("RETRY") -> RetryableTransferException(
            reply.removePrefix("RETRY").trim().ifEmpty { "penerima meminta coba lagi" }
        )
        else -> RetryableTransferException("jawaban penerima tidak dikenal: $reply")
    }
}

// ---------- penerima ----------

class Receiver(private val context: android.content.Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val logLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var stopped = false

    private val activeSockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    /** Menutup server socket (dan koneksi aktif) agar serveOnce berhenti. */
    fun stop() {
        stopped = true
        runCatching { serverSocket?.close() }
        for (socket in activeSockets.toList()) {
            runCatching { socket.close() }
        }
    }

    private class ReceiveSession(
        val senderName: String,
        val files: List<IncomingFile>,
        val sinks: List<PartSink>,
        val sessionId: String,
        val tracker: ProgressTracker,
        val listener: TransferListener
    ) {
        val completed = AtomicIntegerArray(files.size)
        val activeHandlers = AtomicInteger(0)
        val lastActivityMs = AtomicLong(System.currentTimeMillis())

        fun allCompleted(): Boolean {
            for (i in files.indices) if (completed.get(i) == 0) return false
            return true
        }

        fun touch() {
            lastActivityMs.set(System.currentTimeMillis())
        }
    }

    /**
     * Blocking menunggu 1 koneksi kontrol + stream datanya.
     * Return true hanya bila semua file diterima dan terverifikasi.
     */
    fun serveOnce(
        deviceName: String,
        accept: (senderName: String, files: List<IncomingFile>) -> Boolean,
        listener: TransferListener
    ): Boolean {
        stopped = false
        var success = false
        var message = "Penerimaan gagal"
        var server: ServerSocket? = null
        var controlSocket: Socket? = null
        var executor: java.util.concurrent.ExecutorService? = null
        try {
            val srv = ServerSocket()
            server = srv
            srv.reuseAddress = true
            runCatching { srv.receiveBufferSize = SOCKET_BUFFER }
            srv.bind(InetSocketAddress(Protocol.TCP_PORT))
            srv.soTimeout = 1000 // bangun berkala untuk memeriksa keadaan
            serverSocket = srv
            safeLog(
                listener, logLock,
                "Menunggu kiriman masuk ($deviceName) di port ${Protocol.TCP_PORT}…"
            )

            // --- tunggu koneksi kontrol yang valid ---
            var senderName = ""
            var files: List<IncomingFile> = emptyList()
            var controlIn: DataInputStream? = null
            var controlOut: DataOutputStream? = null
            while (!stopped && controlSocket == null) {
                val socket = try {
                    srv.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: IOException) {
                    if (stopped) break
                    throw e
                }
                activeSockets.add(socket)
                configureSocket(socket)
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                try {
                    val input = DataInputStream(
                        BufferedInputStream(socket.getInputStream(), CHUNK)
                    )
                    val magic = input.readUTF()
                    if (magic != MAGIC) {
                        // Bukan koneksi kontrol (mis. sisa stream / pindaian port).
                        safeLog(listener, logLock, "Koneksi masuk tidak dikenal, diabaikan.")
                        runCatching { socket.close() }
                        activeSockets.remove(socket)
                        continue
                    }
                    val name = input.readUTF()
                    val count = input.readInt()
                    if (count < 1 || count > MAX_FILES) {
                        throw IOException("Jumlah file tidak valid: $count")
                    }
                    val list = ArrayList<IncomingFile>(count)
                    for (i in 0 until count) {
                        val fileName = input.readUTF()
                        val size = input.readLong()
                        val relativePath = input.readUTF()
                        val sha = input.readUTF()
                        if (size < 0) throw IOException("Ukuran file tidak valid")
                        list.add(IncomingFile(fileName, size, relativePath, sha))
                    }
                    senderName = name
                    files = list
                    controlIn = input
                    controlOut = DataOutputStream(
                        BufferedOutputStream(socket.getOutputStream(), CHUNK)
                    )
                    controlSocket = socket
                } catch (e: IOException) {
                    runCatching { socket.close() }
                    activeSockets.remove(socket)
                    if (!stopped) {
                        safeLog(
                            listener, logLock,
                            "Koneksi masuk terputus sebelum lengkap, menunggu lagi…"
                        )
                    }
                }
            }

            if (controlSocket == null) {
                message = "Penerimaan dihentikan"
            } else {
                val control = controlSocket!!
                val cIn = controlIn!!
                val cOut = controlOut!!
                val totalBytes = files.sumOf { it.size }
                safeLog(
                    listener, logLock,
                    "$senderName mau mengirim ${files.size} file (${formatBytes(totalBytes)})"
                )
                val accepted = !stopped && try {
                    accept(senderName, files)
                } catch (e: Exception) {
                    safeLog(listener, logLock, "Gagal menampilkan persetujuan: ${e.message}")
                    false
                }
                if (!accepted) {
                    runCatching {
                        cOut.writeUTF("REJECT")
                        cOut.flush()
                    }
                    message = if (stopped) "Penerimaan dihentikan" else "Transfer ditolak"
                } else {
                    // Siapkan tujuan .part + offset resume tiap file.
                    val sinks = ArrayList<PartSink>(files.size)
                    val offsets = LongArray(files.size)
                    val usedDestinations = HashSet<String>()
                    var prepareError: String? = null
                    try {
                        for (i in files.indices) {
                            var dest = destRelativePath(files[i].name, files[i].relativePath)
                            if (!usedDestinations.add(dest)) {
                                // Dua file tujuan sama dalam satu kiriman:
                                // beri akhiran agar tidak saling menimpa.
                                var n = 2
                                var candidate: String
                                do {
                                    candidate = withSuffix(dest, n)
                                    n++
                                } while (!usedDestinations.add(candidate))
                                dest = candidate
                            }
                            val sink = createSink(appContext, senderName, dest)
                            sinks.add(sink)
                            val existing = runCatching { sink.currentSize() }.getOrDefault(0L)
                            offsets[i] = if (existing in 0..files[i].size) existing else 0L
                        }
                    } catch (e: Exception) {
                        prepareError = e.message
                    }

                    if (prepareError != null) {
                        runCatching {
                            cOut.writeUTF("REJECT")
                            cOut.flush()
                        }
                        message = "Tidak bisa menyiapkan folder Download: $prepareError"
                    } else {
                        val sessionId = UUID.randomUUID().toString()
                        val tracker = ProgressTracker(files.size, totalBytes, listener)
                        for (i in files.indices) tracker.setInitial(i, offsets[i])
                        val session = ReceiveSession(
                            senderName, files, sinks, sessionId, tracker, listener
                        )
                        cOut.writeUTF("ACCEPT")
                        for (offset in offsets) cOut.writeLong(offset)
                        cOut.writeUTF(sessionId)
                        cOut.flush()
                        safeLog(
                            listener, logLock,
                            "Menerima ${files.size} file dari $senderName " +
                                "ke Download/KirimKilat/${sanitizeSegment(senderName)}/ …"
                        )

                        // Pantau koneksi kontrol: FINISH dari sender, atau putus.
                        val finishReceived = AtomicInteger(0)
                        val controlClosed = AtomicInteger(0)
                        val monitor = Thread {
                            try {
                                control.soTimeout = 0
                                val cmd = cIn.readUTF()
                                if (cmd == "FINISH") {
                                    cIn.readBoolean()
                                    finishReceived.set(1)
                                } else {
                                    controlClosed.set(1)
                                }
                            } catch (e: Exception) {
                                controlClosed.set(1)
                            }
                        }
                        monitor.isDaemon = true
                        monitor.name = "KirimKilat-Control"
                        monitor.start()

                        val pool = Executors.newFixedThreadPool(adaptiveStreams(appContext)) { r ->
                            Thread(r, "KirimKilat-Receiver").apply { isDaemon = true }
                        }
                        executor = pool

                        while (true) {
                            if (session.allCompleted()) {
                                success = true
                                message = "Berhasil menerima ${files.size} file " +
                                    "(${formatBytes(totalBytes)}) ke " +
                                    "Download/KirimKilat/${sanitizeSegment(senderName)}/"
                                break
                            }
                            if (stopped) {
                                message = "Penerimaan dihentikan. " +
                                    "Bagian file yang sudah masuk disimpan untuk dilanjutkan nanti."
                                break
                            }
                            if ((finishReceived.get() == 1 || controlClosed.get() == 1) &&
                                session.activeHandlers.get() == 0
                            ) {
                                message = if (finishReceived.get() == 1) {
                                    "Pengirim berhenti sebelum semua file selesai. " +
                                        "Bagian yang sudah masuk disimpan untuk dilanjutkan nanti."
                                } else {
                                    "Koneksi pengirim terputus. " +
                                        "Bagian yang sudah masuk disimpan untuk dilanjutkan nanti."
                                }
                                break
                            }
                            if (session.activeHandlers.get() == 0 &&
                                System.currentTimeMillis() - session.lastActivityMs.get() >
                                RECEIVER_IDLE_LIMIT_MS
                            ) {
                                message = "Tidak ada kiriman masuk terlalu lama, penerimaan berhenti. " +
                                    "Bagian yang sudah masuk disimpan untuk dilanjutkan nanti."
                                break
                            }
                            val socket = try {
                                srv.accept()
                            } catch (e: SocketTimeoutException) {
                                continue
                            } catch (e: IOException) {
                                if (stopped) continue
                                throw e
                            }
                            activeSockets.add(socket)
                            configureSocket(socket)
                            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                            session.activeHandlers.incrementAndGet()
                            session.touch()
                            try {
                                pool.execute {
                                    try {
                                        handleStream(socket, session)
                                    } finally {
                                        session.activeHandlers.decrementAndGet()
                                        session.touch()
                                        activeSockets.remove(socket)
                                        runCatching { socket.close() }
                                    }
                                }
                            } catch (e: Exception) {
                                session.activeHandlers.decrementAndGet()
                                activeSockets.remove(socket)
                                runCatching { socket.close() }
                            }
                        }
                    }
                }
            }
        } catch (e: BindException) {
            message = "Port ${Protocol.TCP_PORT} sedang dipakai. " +
                "Mungkin mode terima sudah jalan di HP ini."
        } catch (e: IOException) {
            message = if (stopped) {
                "Penerimaan dihentikan"
            } else {
                "Gagal menerima: ${e.message ?: "koneksi bermasalah"}"
            }
        } catch (e: Exception) {
            message = "Gagal menerima: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            // Tutup koneksi aktif agar handler stream segera keluar, lalu
            // tunggu sebentar supaya .part tidak ditulis dua sesi bersamaan.
            for (socket in activeSockets.toList()) {
                runCatching { socket.close() }
            }
            executor?.shutdownNow()
            runCatching { executor?.awaitTermination(5, TimeUnit.SECONDS) }
            runCatching { controlSocket?.close() }
            runCatching { server?.close() }
            if (serverSocket === server) serverSocket = null
            activeSockets.clear()
        }
        runCatching { listener.onDone(success, message) }
        return success
    }

    private fun withSuffix(dest: String, n: Int): String {
        val slash = dest.lastIndexOf('/')
        val dir = if (slash >= 0) dest.substring(0, slash + 1) else ""
        val name = if (slash >= 0) dest.substring(slash + 1) else dest
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            dir + name.substring(0, dot) + " ($n)" + name.substring(dot)
        } else {
            "$dir$name ($n)"
        }
    }

    /** Tangani satu koneksi data (satu file, mungkin percobaan reconnect). */
    private fun handleStream(socket: Socket, session: ReceiveSession) {
        val listener = session.listener
        var fileIndex = -1
        var output: OutputStream? = null
        var dataOut: DataOutputStream? = null
        try {
            val bufferedIn = BufferedInputStream(socket.getInputStream(), CHUNK)
            val bufferedOut = BufferedOutputStream(socket.getOutputStream(), CHUNK)
            val dataIn = DataInputStream(bufferedIn)
            val out = DataOutputStream(bufferedOut)
            dataOut = out

            val magic = dataIn.readUTF()
            if (magic != STREAM_MAGIC) {
                safeLog(
                    listener, logLock,
                    "Koneksi lain masuk saat transfer berjalan, diabaikan."
                )
                return
            }
            val sessionId = dataIn.readUTF()
            fileIndex = dataIn.readInt()
            if (sessionId != session.sessionId ||
                fileIndex < 0 || fileIndex >= session.files.size
            ) {
                out.writeUTF("ERROR Sesi transfer tidak dikenal")
                out.flush()
                return
            }
            val file = session.files[fileIndex]
            val sink = session.sinks[fileIndex]
            session.touch()

            // File sudah selesai tapi konfirmasi DONE sebelumnya hilang:
            // jawab offset penuh agar sender tidak mengirim ulang isinya.
            if (session.completed.get(fileIndex) == 1) {
                out.writeUTF("OFFSET")
                out.writeLong(file.size)
                out.flush()
                dataIn.readBoolean() // terkompres
                dataIn.readLong()    // ukuran asli
                val transmit = dataIn.readLong()
                out.writeUTF("READY")
                out.flush()
                if (transmit > 0) discardFully(bufferedIn, transmit)
                out.writeUTF("DONE")
                out.flush()
                return
            }

            var offset = runCatching { sink.currentSize() }.getOrDefault(0L)
            if (offset < 0 || offset > file.size) offset = 0L
            // Buka .part SEBELUM melaporkan offset: bila append ditolak
            // (mis. MediaStore di sebagian perangkat), resume dibatalkan
            // dan file diulang dari 0 daripada rusak di tengah.
            output = try {
                sink.openForWrite(offset)
            } catch (e: Exception) {
                if (offset == 0L) throw e
                safeLog(
                    listener, logLock,
                    "Resume ${file.name} tidak bisa dilanjutkan di penyimpanan ini, " +
                        "mengulang dari awal."
                )
                offset = 0L
                sink.openForWrite(0L)
            }
            val partOut: OutputStream = output!!
            session.tracker.update(fileIndex, file.name, offset)

            out.writeUTF("OFFSET")
            out.writeLong(offset)
            out.flush()
            val compressed = dataIn.readBoolean()
            val originalSize = dataIn.readLong()
            val transmitSize = dataIn.readLong()
            val expected = file.size - offset
            val modeValid = originalSize == file.size &&
                if (compressed) {
                    offset == 0L && transmitSize == -1L
                } else {
                    transmitSize == expected
                }
            if (!modeValid) {
                out.writeUTF("ERROR Mode kiriman tidak valid untuk ${file.name}")
                out.flush()
                return
            }
            out.writeUTF("READY")
            out.flush()
            socket.soTimeout = STREAM_IDLE_TIMEOUT_MS
            if (offset > 0) {
                safeLog(
                    listener, logLock,
                    "Melanjutkan ${file.name} dari ${formatBytes(offset)} / " +
                        formatBytes(file.size)
                )
            }

            // --- terima data, tulis ke .part (dekompresi sambil jalan) ---
            var written = 0L
            val buffer = ByteArray(CHUNK)
            if (compressed) {
                val gzipIn = GZIPInputStream(bufferedIn, CHUNK)
                while (true) {
                    val n = gzipIn.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    written += n
                    if (written > expected) {
                        throw IOException("Data ${file.name} melebihi ukuran yang dijanjikan")
                    }
                    partOut.write(buffer, 0, n)
                    session.touch()
                    session.tracker.update(fileIndex, file.name, offset + written)
                }
            } else {
                var remaining = transmitSize
                while (remaining > 0) {
                    val n = bufferedIn.read(
                        buffer, 0, min(CHUNK.toLong(), remaining).toInt()
                    )
                    if (n < 0) break
                    if (n == 0) continue
                    partOut.write(buffer, 0, n)
                    written += n
                    remaining -= n
                    session.touch()
                    session.tracker.update(fileIndex, file.name, offset + written)
                }
            }
            partOut.flush()
            partOut.close()
            output = null

            if (written != expected) {
                // Pengirim terputus di tengah / data kurang. .part disimpan;
                // sender akan reconnect dan resume dari offset terbaru.
                safeLog(
                    listener, logLock,
                    "${file.name} belum lengkap (${formatBytes(offset + written)} / " +
                        "${formatBytes(file.size)}), menunggu sambungan ulang pengirim…"
                )
                runCatching {
                    out.writeUTF("RETRY Data belum lengkap, sambung ulang untuk melanjutkan")
                    out.flush()
                }
                return
            }

            // --- verifikasi checksum file asli ---
            val partInput = sink.openForRead()
                ?: throw IOException("File sementara ${file.name} tidak bisa dibaca")
            val (actualSha, actualSize) = BufferedInputStream(partInput, CHUNK)
                .use { sha256Of(it) }
            if (actualSize != file.size || !actualSha.equals(file.sha256, ignoreCase = true)) {
                sink.deletePart()
                session.tracker.update(fileIndex, file.name, 0)
                safeLog(
                    listener, logLock,
                    "Checksum ${file.name} tidak cocok, file sementara dihapus dan diminta ulang."
                )
                out.writeUTF("BADCHECKSUM ${file.name}")
                out.flush()
                return
            }

            if (!sink.finalizeFile()) {
                out.writeUTF("ERROR Gagal menyimpan ${file.name} ke folder Download")
                out.flush()
                return
            }
            session.tracker.update(fileIndex, file.name, file.size, force = true)
            safeLog(listener, logLock, "Selesai diterima: ${file.name} (${formatBytes(file.size)})")
            out.writeUTF("DONE")
            out.flush()
            session.completed.set(fileIndex, 1)
            session.touch()
        } catch (e: Exception) {
            val label = if (fileIndex in session.files.indices) {
                session.files[fileIndex].name
            } else {
                "stream"
            }
            if (!stopped) {
                safeLog(
                    listener, logLock,
                    "Stream $label terputus (${e.message ?: "koneksi bermasalah"}). " +
                        "Bagian yang sudah masuk disimpan untuk dilanjutkan."
                )
            }
            // Best-effort: bila pengirim masih tersambung, minta ia reconnect.
            runCatching {
                dataOut?.writeUTF("RETRY Stream terputus, sambung ulang untuk melanjutkan")
                dataOut?.flush()
            }
        } finally {
            runCatching { output?.close() }
        }
    }

    private fun discardFully(input: InputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(CHUNK)
        while (remaining > 0) {
            val n = input.read(buffer, 0, min(CHUNK.toLong(), remaining).toInt())
            if (n < 0) break
            remaining -= n
        }
    }
}
