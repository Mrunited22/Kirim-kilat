package com.mrunited.kirimkilat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.net.wifi.WifiManager
import android.location.LocationManager
import android.content.Context
import android.provider.OpenableColumns
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ContentUris
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import java.io.File
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * KirimKilat — kirim file antar HP tanpa internet, simple dan powerful.
 * Sambungan berlapis: satu WiFi (UDP+TCP) -> WiFi Direct -> hotspot + QR.
 */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var peerBox: LinearLayout
    private lateinit var fileBox: TextView
    private lateinit var progress: ProgressBar
    private lateinit var nameEdit: EditText
    private lateinit var searchBanner: TextView
    private lateinit var scrollView: ScrollView
    private var peerCount = 0
    private var searching = false
    private var searchStartMs = 0L
    private val uiHandler = Handler(Looper.getMainLooper())
    private val searchTicker = object : Runnable {
        override fun run() {
            if (!searching) return
            val sec = ((System.currentTimeMillis() - searchStartMs) / 1000).toInt()
            val dots = ".".repeat(sec % 4)
            searchBanner.text = if (peerCount > 0)
                "✅ $peerCount HP tujuan ditemukan di bawah, tap namanya untuk kirim."
            else
                "🔎 Mencari HP tujuan$dots (${sec} detik)\nPenerima harus tap TERIMA FILE. WiFi menyala, izin lokasi/terdekat diizinkan."
            uiHandler.postDelayed(this, 500)
        }
    }

    private lateinit var overlay: LinearLayout
    private lateinit var ovTitle: TextView
    private lateinit var ovAnim: TextView
    private lateinit var ovPercent: TextView
    private lateinit var ovDetail: TextView
    private lateinit var ovBar: ProgressBar
    private lateinit var ovButtons: LinearLayout
    private var ovAnimator: ObjectAnimator? = null
    private var lastSender = ""
    private var lastFiles: List<IncomingFile> = emptyList()

    private val selected = mutableListOf<SendItem>()
    private var discovery: Discovery? = null
    private var receiver: Receiver? = null
    private var httpShare: HttpShare? = null
    @Volatile private var receiving = false

    private val REQ_FILES = 10
    private val REQ_FOLDER = 11
    private val REQ_PERM = 12

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        requestNeededPermissions()
        // Langsung mencari sejak aplikasi dibuka, jadi HP tujuan sudah
        // muncul sebelum user tap KIRIM (dulu pencarian baru mulai
        // setelah tap dan statusnya di bawah layar, terasa diam).
        startDiscovery()
        log("Selamat datang di KirimKilat.\nPilih file lalu tap HP tujuan, atau tap TERIMA bila mau menerima.")
    }

    // ---------- UI ----------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Animasi pencet halus: tombol mengecil sedikit + ripple, tidak kaku. */
    private fun addPressAnim(b: Button) {
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f)
                    .setDuration(90).setInterpolator(DecelerateInterpolator()).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate()
                    .scaleX(1f).scaleY(1f).setDuration(160)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            false
        }
    }

    private fun bigButton(text: String, color: Int, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 20f
        b.setTextColor(Color.WHITE)
        b.typeface = Typeface.DEFAULT_BOLD
        val bg = GradientDrawable()
        bg.cornerRadius = dp(20).toFloat()
        bg.setColor(color)
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(70, 255, 255, 255)), bg, null)
        addPressAnim(b)
        b.setPadding(dp(16), dp(18), dp(16), dp(18))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(6), 0, dp(6))
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 15f
        val sbg = GradientDrawable()
        sbg.cornerRadius = dp(14).toFloat()
        sbg.setColor(Color.parseColor("#FFFFFF"))
        sbg.setStroke(dp(1), Color.parseColor("#B0BEC5"))
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(60, 46, 134, 193)), sbg, null)
        addPressAnim(b)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp.setMargins(dp(3), dp(3), dp(3), dp(3))
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun label(text: String, size: Float = 16f, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor("#263238"))
        if (bold) t.typeface = Typeface.DEFAULT_BOLD
        t.setPadding(0, dp(10), 0, dp(4))
        return t
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val grad = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#D6EAF8"), Color.parseColor("#FDEBD0"))
        )
        root.background = grad
        root.setPadding(dp(20), dp(24), dp(20), dp(24))

        val title = label("KirimKilat", 34f, true)
        title.gravity = Gravity.CENTER
        root.addView(title)
        val sub = label("Kirim file antar HP tanpa internet, cepat dan rapi", 15f)
        sub.gravity = Gravity.CENTER
        root.addView(sub)

        root.addView(label("Nama HP ini (terlihat di HP keluarga):", 14f))
        nameEdit = EditText(this)
        nameEdit.setText(History.deviceName(this))
        nameEdit.textSize = 17f
        root.addView(nameEdit)

        root.addView(bigButton("📤  KIRIM FILE", Color.parseColor("#2E86C1")) { startSendFlow() })
        root.addView(bigButton("📥  TERIMA FILE", Color.parseColor("#27AE60")) { startReceive() })
        root.addView(bigButton("💻  KE LAPTOP / DARI BROWSER", Color.parseColor("#8E44AD")) { startLaptop() })

        // Banner status pencarian: selalu terlihat di dekat tombol besar.
        searchBanner = label("🔎 Menyiapkan pencarian HP tujuan…", 15f, true)
        searchBanner.setPadding(dp(12), dp(12), dp(12), dp(12))
        val bannerBg = GradientDrawable()
        bannerBg.cornerRadius = dp(14).toFloat()
        bannerBg.setColor(Color.parseColor("#FEF9E7"))
        bannerBg.setStroke(dp(2), Color.parseColor("#F1C40F"))
        searchBanner.background = bannerBg
        root.addView(searchBanner)

        root.addView(label("Pilih file per kategori:", 15f, true))
        val row1 = LinearLayout(this); row1.orientation = LinearLayout.HORIZONTAL
        row1.addView(smallButton("🖼 Foto") { pickFiles(arrayOf("image/*")) })
        row1.addView(smallButton("🎬 Video") { pickFiles(arrayOf("video/*")) })
        row1.addView(smallButton("🎵 Musik") { pickFiles(arrayOf("audio/*")) })
        root.addView(row1)
        val row2 = LinearLayout(this); row2.orientation = LinearLayout.HORIZONTAL
        row2.addView(smallButton("📄 Dokumen") {
            pickFiles(arrayOf("application/pdf", "text/*", "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        })
        row2.addView(smallButton("📱 Aplikasi") { pickFiles(arrayOf("application/vnd.android.package-archive")) })
        row2.addView(smallButton("🗂 Semua File") { pickFiles(arrayOf("*/*")) })
        root.addView(row2)
        val row3 = LinearLayout(this); row3.orientation = LinearLayout.HORIZONTAL
        row3.addView(smallButton("📁 Kirim Folder Utuh") { pickFolder() })
        row3.addView(smallButton("🧹 Kosongkan Pilihan") {
            selected.clear(); refreshFileBox(); log("Pilihan file dikosongkan.")
        })
        root.addView(row3)

        fileBox = label("Belum ada file dipilih.", 15f)
        root.addView(fileBox)

        root.addView(label("HP tujuan yang ditemukan (tap untuk kirim):", 15f, true))
        peerBox = LinearLayout(this)
        peerBox.orientation = LinearLayout.VERTICAL
        root.addView(peerBox)

        val row4 = LinearLayout(this); row4.orientation = LinearLayout.HORIZONTAL
        row4.addView(smallButton("🔎 Cari HP Lagi") { startDiscovery() })
        row4.addView(smallButton("📶 Hotspot + QR") { startHotspotQr() })
        row4.addView(smallButton("⌨ Masukkan Kode") { manualConnect() })
        root.addView(row4)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.progress = 0
        root.addView(progress)

        status = label("", 15f)
        root.addView(status)

        val row5 = LinearLayout(this); row5.orientation = LinearLayout.HORIZONTAL
        row5.addView(smallButton("🕘 Riwayat") { showHistory() })
        row5.addView(smallButton("❓ Cara Pakai") { showHelp() })
        root.addView(row5)

        val scroll = ScrollView(this)
        scrollView = scroll
        scroll.addView(root)

        // Overlay status besar: jelas sedang MENGIRIM atau MENERIMA.
        overlay = LinearLayout(this)
        overlay.orientation = LinearLayout.VERTICAL
        overlay.gravity = Gravity.CENTER
        overlay.setPadding(dp(28), dp(28), dp(28), dp(28))
        overlay.visibility = View.GONE
        ovTitle = label("", 30f, true); ovTitle.gravity = Gravity.CENTER
        ovTitle.setTextColor(Color.WHITE)
        overlay.addView(ovTitle)
        ovAnim = label("📱  ➜  📄  ➜  📱", 34f, true); ovAnim.gravity = Gravity.CENTER
        overlay.addView(ovAnim)
        ovPercent = label("0%", 56f, true); ovPercent.gravity = Gravity.CENTER
        ovPercent.setTextColor(Color.WHITE)
        overlay.addView(ovPercent)
        ovBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        ovBar.max = 100
        overlay.addView(ovBar)
        ovDetail = label("", 17f); ovDetail.gravity = Gravity.CENTER
        ovDetail.setTextColor(Color.WHITE)
        overlay.addView(ovDetail)
        ovButtons = LinearLayout(this)
        ovButtons.orientation = LinearLayout.VERTICAL
        overlay.addView(ovButtons)

        val frame = FrameLayout(this)
        frame.addView(scroll)
        frame.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    private fun showOverlay(isSend: Boolean, otherName: String) {
        runOnUiThread {
            val bg = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                if (isSend) intArrayOf(Color.parseColor("#1A5276"), Color.parseColor("#2E86C1"))
                else intArrayOf(Color.parseColor("#145A32"), Color.parseColor("#27AE60")))
            overlay.background = bg
            ovTitle.text = if (isSend) "📤 MENGIRIM\nke $otherName" else "📥 MENERIMA\ndari $otherName"
            ovAnim.text = if (isSend) "📱  ➜  📄  ➜  📱" else "📱  ➜  📄  ➜  📱"
            ovPercent.text = "0%"
            ovBar.progress = 0
            ovDetail.text = "Menyiapkan…"
            ovButtons.removeAllViews()
            overlay.alpha = 0f
            overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1f).setDuration(250).start()
            ovAnimator?.cancel()
            ovAnimator = ObjectAnimator.ofFloat(ovAnim, "translationX", -dp(18).toFloat(), dp(18).toFloat()).apply {
                duration = 650
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
    }

    private fun hideOverlay() {
        runOnUiThread {
            ovAnimator?.cancel()
            overlay.animate().alpha(0f).setDuration(200)
                .withEndAction { overlay.visibility = View.GONE }.start()
        }
    }

    private fun overlayDone(isSend: Boolean, success: Boolean, message: String) {
        runOnUiThread {
            ovAnimator?.cancel()
            ovAnim.translationX = 0f
            ovAnim.text = if (success) "✅" else "❌"
            ovAnim.animate().scaleX(1.6f).scaleY(1.6f).setDuration(220)
                .withEndAction { ovAnim.animate().scaleX(1f).scaleY(1f).setDuration(220).start() }
                .start()
            ovTitle.text = when {
                success && isSend -> "✅ Terkirim!"
                success -> "✅ Diterima!"
                else -> "Gagal"
            }
            if (success) { ovPercent.text = "100%"; ovBar.progress = 100 }
            ovDetail.text = message
            ovButtons.removeAllViews()
            if (success && !isSend && lastFiles.isNotEmpty()) {
                ovButtons.addView(bigButton("📂 BUKA FILE", Color.parseColor("#F39C12")) { openReceivedFile() })
                ovButtons.addView(bigButton("🗂 LIHAT FOLDER", Color.parseColor("#8E44AD")) { openReceivedFolder() })
            }
            ovButtons.addView(bigButton("TUTUP", Color.parseColor("#5D6D7E")) { hideOverlay() })
        }
    }

    private fun receivedFolderRel(): String {
        val sender = lastSender.ifBlank { History.lastSender(this) }
        return "Download/KirimKilat/$sender"
    }

    private fun openReceivedFile() {
        val file = lastFiles.firstOrNull()
        val rel = file?.relativePath?.ifBlank { file.name } ?: History.lastFileRel(this)
        val name = file?.name ?: rel.substringAfterLast('/')
        if (rel.isBlank()) { toast("Belum ada file diterima"); return }
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"
        try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= 29) {
                val dir = receivedFolderRel() +
                    if (rel.contains('/')) "/" + rel.substringBeforeLast('/') else ""
                var found: Uri? = null
                contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?) AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(dir, "$dir/", name), null)?.use { c ->
                    if (c.moveToFirst()) found = ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
                }
                found ?: throw Exception("tidak ketemu")
            } else {
                @Suppress("DEPRECATION")
                val f = File(File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "KirimKilat/${lastSender.ifBlank { History.lastSender(this) }}"), rel)
                FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            }
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            toast("Tidak ada aplikasi untuk membuka $name. Coba Lihat Folder.")
        }
    }

    private fun openReceivedFolder() {
        val rel = receivedFolderRel()
        try {
            val docId = "primary:$rel"
            val uri = Uri.parse("content://com.android.externalstorage.documents/document/" +
                Uri.encode(docId))
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "vnd.android.document/directory")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            toast("Foldernya: $rel (buka lewat aplikasi File / Download)")
        }
    }

    private fun showHistory() {
        val b = AlertDialog.Builder(this).setTitle("Riwayat Kirim / Terima")
            .setMessage(History.all(this)).setPositiveButton("Tutup", null)
        if (History.lastFileRel(this).isNotBlank()) {
            b.setNeutralButton("📂 Buka File Terakhir") { _, _ -> openReceivedFile() }
            b.setNegativeButton("🗂 Lihat Folder") { _, _ -> openReceivedFolder() }
        }
        b.show()
    }

    private fun showHelp() {
        AlertDialog.Builder(this)
            .setTitle("Cara Pakai KirimKilat")
            .setMessage(
                "KIRIM: pilih file, lalu tap nama HP tujuan yang muncul.\n\n" +
                "TERIMA: tap TERIMA FILE, tunggu, setujui kiriman yang masuk.\n\n" +
                "Paling gampang: dua HP di WiFi rumah yang sama.\n" +
                "Tanpa WiFi rumah: penerima tap TERIMA, pengirim tap Cari HP Lagi (WiFi Direct), " +
                "atau penerima tap Hotspot + QR lalu pengirim gabung ke hotspot itu dan masukkan kode IP-nya.\n\n" +
                "LAPTOP: tap KE LAPTOP, buka alamat yang muncul di browser laptop (satu WiFi), " +
                "unduh file dari HP atau unggah file ke HP.\n\n" +
                "File diterima masuk ke folder Download/KirimKilat/nama pengirim.\n\n" +
                "Izin lokasi diminta Android untuk menemukan HP terdekat (WiFi Direct). " +
                "KirimKilat tidak melacak lokasimu."
            )
            .setPositiveButton("Mengerti", null).show()
    }

    // ---------- util ----------
    private fun deviceName(): String {
        val n = nameEdit.text.toString().trim().ifBlank { History.deviceName(this) }
        History.setDeviceName(this, n)
        return n
    }

    private fun log(msg: String) {
        runOnUiThread { status.text = msg }
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> String.format("%.0f KB", bytes / 1e3)
        else -> "$bytes B"
    }

    private fun refreshFileBox() {
        runOnUiThread {
            if (selected.isEmpty()) {
                fileBox.text = "Belum ada file dipilih."
            } else {
                val total = selected.sumOf { it.size }
                val names = selected.take(6).joinToString("\n") { "• ${it.relativePath} (${fmtSize(it.size)})" }
                val more = if (selected.size > 6) "\n… dan ${selected.size - 6} file lain" else ""
                fileBox.text = "${selected.size} file dipilih, total ${fmtSize(total)}\n$names$more"
            }
        }
    }

    private fun requestNeededPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            want.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            want.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            want.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT <= 28) want.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERM)
    }

    // ---------- pilih file ----------
    private fun pickFiles(mimes: Array<String>) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimes.size == 1) mimes[0] else "*/*"
            if (mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, REQ_FILES)
    }

    private fun pickFolder() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        Thread {
            when (requestCode) {
                REQ_FILES -> {
                    val uris = mutableListOf<Uri>()
                    data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
                    data.data?.let { if (uris.isEmpty()) uris.add(it) }
                    for (uri in uris) {
                        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
                        queryItem(uri)?.let { selected.add(it) }
                    }
                }
                REQ_FOLDER -> {
                    val treeUri = data.data ?: return@Thread
                    try {
                        contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (e: Exception) { }
                    val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
                    if (rootDoc != null) walkFolder(rootDoc, rootDoc.name ?: "Folder")
                }
            }
            refreshFileBox()
            log("${selected.size} file siap dikirim. Sekarang tap KIRIM FILE atau nama HP tujuan.")
        }.start()
    }

    private fun queryItem(uri: Uri): SendItem? {
        var name = "file"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        if (size <= 0) {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
            } catch (e: Exception) { }
        }
        return SendItem(uri, name, size.coerceAtLeast(0), name)
    }

    private fun walkFolder(doc: DocumentFile, prefix: String) {
        for (child in doc.listFiles()) {
            val childName = child.name ?: continue
            if (child.isDirectory) {
                walkFolder(child, "$prefix/$childName")
            } else if (child.isFile) {
                selected.add(SendItem(child.uri, childName, child.length(), "$prefix/$childName"))
            }
        }
    }

    // ---------- kirim ----------
    private fun startSendFlow() {
        if (selected.isEmpty()) {
            toast("Pilih file dulu ya bro")
            searchBanner.text = "⚠️ Belum ada file dipilih. Pilih file pakai tombol kategori di bawah, baru tap KIRIM FILE."
            log("Pilih file dulu, pakai tombol kategori di bawah, baru tap KIRIM.")
            return
        }
        // Reaksi jelas seketika: banner, toast, pencarian agresif ulang,
        // gulir ke daftar HP, dan panduan bila belum ada HP tujuan.
        requestNeededPermissions()
        toast("Mencari HP tujuan…")
        startDiscovery(restart = true)
        scrollView.post { scrollView.smoothScrollTo(0, peerBox.top) }
        if (peerCount == 0) showNoPeerGuide()
        else log("$peerCount HP tujuan ditemukan. Tap nama HP-nya di daftar untuk mengirim ${selected.size} file.")
    }

    private fun showNoPeerGuide() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = wifi?.isWifiEnabled == true
        val loc = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locOn = try {
            loc?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
                loc?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        } catch (e: Exception) { true }
        val permOk = if (Build.VERSION.SDK_INT >= 33)
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val checks = StringBuilder()
        checks.append(if (wifiOn) "✅ WiFi menyala\n" else "❌ WiFi MATI — nyalakan WiFi di kedua HP\n")
        checks.append(if (locOn) "✅ Lokasi menyala\n" else "❌ Lokasi mati — Android butuh lokasi menyala untuk WiFi Direct\n")
        checks.append(if (permOk) "✅ Izin menemukan HP terdekat diizinkan\n" else "❌ Izin belum diizinkan — izinkan saat diminta\n")
        AlertDialog.Builder(this)
            .setTitle("Belum Ada HP Tujuan")
            .setMessage(
                "Pencarian sedang jalan terus di latar. Langkahnya:\n\n" +
                "1. Di HP penerima, buka KirimKilat lalu tap TERIMA FILE.\n" +
                "2. Paling gampang: dua HP di WiFi rumah yang sama.\n" +
                "3. Tanpa WiFi rumah: penerima tap Hotspot + QR, pengirim gabung WiFi itu lalu tap Masukkan Kode.\n\n" +
                checks.toString() +
                "\nTutup panduan ini, daftar HP akan muncul sendiri begitu ketemu."
            )
            .setPositiveButton("Cari Terus") { _, _ -> startDiscovery(restart = true) }
            .setNeutralButton("Masukkan Kode") { _, _ -> manualConnect() }
            .setNegativeButton("Pengaturan WiFi") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (e: Exception) { }
            }
            .show()
    }

    private fun ensureDiscovery(): Discovery {
        if (discovery == null) {
            discovery = Discovery(this).apply {
                onLog = { msg -> log(msg) }
                onPeers = { peers -> runOnUiThread { showPeers(peers) } }
            }
        }
        return discovery!!
    }

    private fun startDiscovery(restart: Boolean = false) {
        val d = ensureDiscovery()
        if (restart) d.restartUdp(deviceName()) else d.startUdp(deviceName())
        d.startWifiDirect(deviceName())
        searching = true
        searchStartMs = System.currentTimeMillis()
        uiHandler.removeCallbacks(searchTicker)
        uiHandler.post(searchTicker)
    }

    private fun showPeers(peers: List<Peer>) {
        peerCount = peers.size
        peerBox.removeAllViews()
        if (peers.isEmpty()) {
            peerBox.addView(label("🔎 Sedang mencari… Belum ada HP ditemukan. Penerima sudah tap TERIMA FILE? Banner kuning di atas menunjukkan lama pencarian.", 14f))
            return
        }
        for (peer in peers) {
            val b = bigButton("📱 ${peer.name}  (${peer.via})", Color.parseColor("#7D6608")) {
                onPeerTapped(peer)
            }
            peerBox.addView(b)
        }
    }

    private fun onPeerTapped(peer: Peer) {
        if (selected.isEmpty()) {
            toast("Pilih file dulu ya")
            log("Pilih file dulu, baru tap HP tujuan.")
            return
        }
        if (peer.host.isNotBlank()) {
            sendTo(peer.host, peer.port, peer.name)
        } else {
            log("Menyambungkan WiFi Direct ke ${peer.name}… Setujui di HP penerima bila diminta.")
            ensureDiscovery().connectWifiDirect(peer.name) { host ->
                if (host.isNotBlank()) {
                    sendTo(host, Protocol.TCP_PORT, peer.name)
                } else {
                    log("WiFi Direct tersambung, HP ini jadi pusatnya. Di HP penerima tap TERIMA, " +
                        "lalu kirim dari sana, atau pakai jalur Hotspot + QR.")
                }
            }
        }
    }

    private fun manualConnect() {
        val input = EditText(this)
        input.hint = "Contoh: 192.168.1.5"
        AlertDialog.Builder(this)
            .setTitle("Masukkan Kode IP Penerima")
            .setMessage("Lihat kode IP di layar HP penerima (mode TERIMA / Hotspot + QR).")
            .setView(input)
            .setPositiveButton("Kirim") { _, _ ->
                val host = input.text.toString().trim()
                if (host.isNotBlank()) sendTo(host, Protocol.TCP_PORT, host)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun transferListener(direction: String, otherName: String, isSend: Boolean = true): TransferListener =
        object : TransferListener {
            override fun onProgress(fileIndex: Int, totalFiles: Int, fileName: String,
                                    bytesDone: Long, bytesTotal: Long, speedBps: Long, etaSec: Long) {
                runOnUiThread {
                    val pct = if (bytesTotal > 0) (bytesDone * 100 / bytesTotal).toInt() else 0
                    progress.progress = pct
                    val detail = "File ${fileIndex + 1} dari $totalFiles: $fileName\n" +
                        "${fmtSize(bytesDone)} / ${fmtSize(bytesTotal)}  •  ${fmtSize(speedBps)}/detik  •  " +
                        "sisa ±${etaSec} detik"
                    status.text = "$direction $detail"
                    if (overlay.visibility != View.VISIBLE) showOverlay(isSend, otherName)
                    ovPercent.text = "$pct%"
                    ovBar.progress = pct
                    ovDetail.text = detail
                }
            }
            override fun onDone(success: Boolean, message: String) {
                TransferService.stop(this@MainActivity)
                runOnUiThread { progress.progress = if (success) 100 else 0 }
                log(message)
                overlayDone(isSend, success, message)
                History.add(this@MainActivity,
                    (if (success) "✅ " else "❌ ") + "$direction $otherName — $message")
                toast(message)
            }
            override fun onLog(msg: String) { log(msg) }
        }

    private fun sendTo(host: String, port: Int, peerName: String) {
        val items = selected.toList()
        try { ensureDiscovery().rememberPeer(peerName, host) } catch (e: Exception) { }
        log("Menghubungi $peerName ($host)… Menunggu persetujuan penerima.")
        TransferService.start(this)
        Thread {
            showOverlay(true, peerName)
            Sender(this).send(host, port, deviceName(), items, transferListener("Mengirim ke", peerName, true))
        }.start()
    }

    // ---------- terima ----------
    private fun startReceive() {
        if (receiving) {
            log("Mode terima sudah jalan. Menunggu kiriman masuk…")
            return
        }
        receiving = true
        val ip = ensureDiscovery().localIp() ?: "?"
        log("SIAP TERIMA ✅\nNama HP: ${deviceName()}\nKode IP: $ip\n" +
            "Pengirim: pilih file lalu tap nama HP ini, atau Masukkan Kode $ip.\nMenunggu kiriman…")
        startDiscovery()
        TransferService.start(this)
        Thread {
            val r = Receiver(this)
            receiver = r
            val ok = r.serveOnce(deviceName(), { senderName, files ->
                askAccept(senderName, files)
            }, transferListener("Menerima dari", "pengirim", false))
            receiving = false
            if (!ok) TransferService.stop(this)
        }.start()
    }

    private fun askAccept(senderName: String, files: List<IncomingFile>): Boolean {
        lastSender = senderName
        lastFiles = files
        files.firstOrNull()?.let {
            History.setLastReceived(this, senderName,
                it.relativePath.ifBlank { it.name })
        }
        showOverlay(false, senderName)
        val latch = CountDownLatch(1)
        var answer = false
        val total = files.sumOf { it.size }
        val list = files.take(8).joinToString("\n") { "• ${it.relativePath} (${fmtSize(it.size)})" }
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("Kiriman dari $senderName")
                .setMessage("${files.size} file, total ${fmtSize(total)}\n$list\n\nTerima file ini?")
                .setPositiveButton("TERIMA") { _, _ -> answer = true; latch.countDown() }
                .setNegativeButton("TOLAK") { _, _ -> answer = false; latch.countDown() }
                .setCancelable(false)
                .show()
        }
        latch.await(120, TimeUnit.SECONDS)
        return answer
    }

    // ---------- hotspot + QR ----------
    private fun startHotspotQr() {
        log("Menyalakan hotspot lokal…")
        ensureDiscovery().startHotspot { ssid, password, ip ->
            runOnUiThread {
                val payload = "KIRIMKILAT|ssid=$ssid|pass=$password|ip=$ip|port=${Protocol.TCP_PORT}"
                val img = ImageView(this)
                try { img.setImageBitmap(QrUtil.bitmap(payload)) } catch (e: Exception) { }
                val box = LinearLayout(this)
                box.orientation = LinearLayout.VERTICAL
                box.addView(img)
                val t = label("Di HP pengirim: gabung WiFi \"$ssid\" kata sandi \"$password\", " +
                    "lalu di KirimKilat tap Masukkan Kode dan isi: $ip", 16f)
                box.addView(t)
                AlertDialog.Builder(this)
                    .setTitle("Hotspot Siap")
                    .setView(box)
                    .setPositiveButton("Siap Terima") { _, _ -> startReceive() }
                    .setNegativeButton("Tutup", null)
                    .show()
            }
        }
    }

    // ---------- laptop / browser ----------
    private fun startLaptop() {
        if (httpShare != null) {
            httpShare?.stop(); httpShare = null
            log("Mode laptop dimatikan.")
            return
        }
        val hs = HttpShare(this)
        hs.onLog = { msg -> log(msg) }
        hs.onReceived = { name ->
            log("File diterima dari browser: $name\nMasuk ke Download/KirimKilat/Dari Browser/")
            History.add(this, "✅ Menerima dari browser — $name")
            toast("Diterima: $name")
        }
        httpShare = hs
        val url = hs.start(shareItems = selected.toList())
        if (url == null) {
            httpShare = null
            log("Gagal menyalakan mode laptop. Pastikan WiFi menyala dan HP terhubung ke WiFi yang sama dengan laptop.")
            return
        }
        TransferService.start(this)
        val img = ImageView(this)
        try { img.setImageBitmap(QrUtil.bitmap(url)) } catch (e: Exception) { }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.addView(img)
        box.addView(label("Di laptop/HP lain (satu WiFi), buka browser ke:\n$url\n\n" +
            "Di sana bisa unduh file yang kamu pilih di sini, dan unggah file ke HP ini.\n" +
            "Tap KE LAPTOP lagi untuk mematikan.", 16f))
        AlertDialog.Builder(this)
            .setTitle("Mode Laptop Siap")
            .setView(box)
            .setPositiveButton("Oke", null)
            .show()
        log("Mode laptop jalan di $url")
    }

    override fun onDestroy() {
        super.onDestroy()
        searching = false
        uiHandler.removeCallbacks(searchTicker)
        discovery?.stopUdp()
        discovery?.stopWifiDirect()
        discovery?.stopHotspot()
        receiver?.stop()
        httpShare?.stop()
    }
}
