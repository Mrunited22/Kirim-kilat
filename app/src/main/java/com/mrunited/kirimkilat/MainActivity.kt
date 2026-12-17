package com.mrunited.kirimkilat

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.webkit.MimeTypeMap
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * KirimKilat — sesimple SHAREit.
 * Layar utama cuma KIRIM / TERIMA. Semua keribetan (IP, hotspot, QR)
 * disembunyikan di menu kecil "Tidak ketemu? Cara lain".
 */
class MainActivity : Activity() {

    private lateinit var frame: FrameLayout
    private lateinit var screenBox: FrameLayout
    private lateinit var overlay: LinearLayout
    private lateinit var ovTitle: TextView
    private lateinit var ovAnim: TextView
    private lateinit var ovPercent: TextView
    private lateinit var ovDetail: TextView
    private lateinit var ovBar: ProgressBar
    private lateinit var ovButtons: LinearLayout
    private var ovAnimator: ObjectAnimator? = null
    // Satu animator per cincin radar (scale+alpha sekaligus), bukan tiga.
    private val pulseAnimators = mutableListOf<ValueAnimator>()
    private val pulseRings = mutableListOf<View>()
    @Volatile private var uiActive = true

    private enum class Screen { HOME, PICK, RADAR, RECEIVE }
    private var screen = Screen.HOME

    private val selectedPaths = linkedSetOf<String>()          // path file/folder tercentang
    private val selectedSaf = mutableListOf<SendItem>()        // dari file manager HP (cadangan)
    private var currentDir: File? = null                       // null = daftar folder utama
    private lateinit var pickList: ListView
    private lateinit var pickAdapter: PickAdapter
    private lateinit var pickEmpty: TextView
    private lateinit var pickTitle: TextView
    private lateinit var pickCount: Button
    @Volatile private var pickGen = 0
    @Volatile private var thumbScrolling = false
    // Baca folder: 1 thread agar urutan hasil tidak balapan.
    private val listingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kirimkilat-listing").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    // Thumbnail: 2 thread prioritas rendah, cukup untuk scroll mulus.
    private val thumbExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "kirimkilat-thumb").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 2 }
    }
    private val thumbInFlight: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val thumbFailed: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val thumbCache: LruCache<String, Bitmap> = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        val sizeKb = minOf(maxKb / 8, 16 * 1024).coerceAtLeast(2 * 1024)
        object : LruCache<String, Bitmap>(sizeKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }
    // Cache listing folder (path -> waktu + isi), maks 24 folder, TTL singkat.
    private val listingCache = LinkedHashMap<String, Pair<Long, List<FileEntry>>>()

    private var peers: List<Peer> = emptyList()
    private var peersSignature = ""
    private lateinit var radarPeers: LinearLayout
    private lateinit var radarStatus: TextView

    private var discovery: Discovery? = null
    private var receiver: Receiver? = null
    private var httpShare: HttpShare? = null
    @Volatile private var receiving = false
    private var lastSender = ""
    private var lastFiles: List<IncomingFile> = emptyList()

    private val REQ_SAF = 20
    private val REQ_PERM = 21

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        frame = FrameLayout(this)
        screenBox = FrameLayout(this)
        frame.addView(screenBox)
        buildOverlay()
        frame.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(frame)
        showHome()
    }

    override fun onBackPressed() {
        when {
            overlay.visibility == View.VISIBLE -> hideOverlay()
            screen == Screen.PICK && currentDir != null -> { currentDir = currentDir?.parentFile?.takeIf { isInsideStorage(it) }; renderPick() }
            screen != Screen.HOME -> showHome()
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        uiActive = false
        // Animasi berhenti saat layar tidak aktif: hemat CPU/baterai.
        stopPulses()
        ovAnimator?.cancel()
    }

    override fun onResume() {
        super.onResume()
        uiActive = true
        resumePulses()
    }

    override fun onDestroy() {
        super.onDestroy()
        pickGen++
        stopPulses()
        listingExecutor.shutdownNow()
        thumbExecutor.shutdownNow()
        thumbCache.evictAll()
        discovery?.stopUdp(); discovery?.stopWifiDirect(); discovery?.stopHotspot()
        receiver?.stop(); httpShare?.stop()
    }

    // ---------- gaya dasar ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun pastel(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor("#D6EAF8"), Color.parseColor("#FDEBD0")))

    private fun label(text: String, size: Float = 16f, bold: Boolean = false, color: String = "#263238"): TextView {
        val t = TextView(this); t.text = text; t.textSize = size
        t.setTextColor(Color.parseColor(color))
        if (bold) t.typeface = Typeface.DEFAULT_BOLD
        return t
    }

    private fun pressAnim(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.95f).scaleY(0.95f)
                    .setDuration(90).setInterpolator(DecelerateInterpolator()).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate()
                    .scaleX(1f).scaleY(1f).setDuration(170)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            false
        }
    }

    private fun bigButton(text: String, color: String, heightDp: Int = 84, onClick: () -> Unit): Button {
        val b = Button(this); b.text = text; b.textSize = 24f
        b.setTextColor(Color.WHITE); b.typeface = Typeface.DEFAULT_BOLD
        val bg = GradientDrawable(); bg.cornerRadius = dp(26).toFloat()
        bg.setColor(Color.parseColor(color))
        b.background = RippleDrawable(ColorStateList.valueOf(Color.argb(80, 255, 255, 255)), bg, null)
        pressAnim(b)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
        lp.setMargins(dp(6), dp(10), dp(6), dp(10)); b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun smallLink(text: String, onClick: () -> Unit): TextView {
        val t = label(text, 14f, false, "#5D6D7E")
        t.gravity = Gravity.CENTER; t.setPadding(dp(10), dp(14), dp(10), dp(14))
        t.setOnClickListener { onClick() }
        return t
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun deviceName(): String = History.deviceName(this)
    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> String.format("%.0f KB", bytes / 1e3)
        else -> "$bytes B"
    }

    private fun setScreen(s: Screen, view: View) {
        screen = s; stopPulses()
        screenBox.removeAllViews(); screenBox.addView(view)
        view.alpha = 0f; view.animate().alpha(1f).setDuration(150).start()
        // Avatar layar baru dibangun sebelum setScreen (animatornya ikut
        // ter-cancel di atas): nyalakan lagi setelah view terpasang.
        // Cincin layar lama sudah tidak terpasang dan dibuang resumePulses.
        view.post { resumePulses() }
    }

    private fun stopPulses() { pulseAnimators.forEach { it.cancel() }; pulseAnimators.clear() }

    private fun startPulse(ring: View) {
        if (!uiActive) return  // dinyalakan lagi oleh onResume
        // Satu ValueAnimator menggerakkan scaleX+scaleY+alpha bersamaan.
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                val scale = 1f + 0.45f * t
                ring.scaleX = scale; ring.scaleY = scale
                ring.alpha = 0.55f * (1f - t)
            }
            start()
        }
        pulseAnimators += anim
    }

    private fun resumePulses() {
        if (!uiActive || pulseAnimators.isNotEmpty()) return
        pulseRings.removeAll { !it.isAttachedToWindow }
        pulseRings.forEach { startPulse(it) }
    }

    /** Avatar lingkaran besar berdenyut (radar). */
    private fun avatarCircle(text: String, color: String, sizeDp: Int, pulse: Boolean = true): FrameLayout {
        val wrap = FrameLayout(this)
        val lp = LinearLayout.LayoutParams(dp(sizeDp + 44), dp(sizeDp + 44))
        lp.gravity = Gravity.CENTER_HORIZONTAL; wrap.layoutParams = lp
        if (pulse) {
            val ring = View(this)
            val rbg = GradientDrawable(); rbg.shape = GradientDrawable.OVAL
            rbg.setColor(Color.TRANSPARENT)
            rbg.setStroke(dp(3), Color.parseColor(color))
            ring.background = rbg; ring.alpha = 0.55f
            wrap.addView(ring, FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER))
            pulseRings += ring
            startPulse(ring)
        }
        val circle = TextView(this); circle.text = text; circle.gravity = Gravity.CENTER
        circle.textSize = (sizeDp / 3.2f); circle.setTextColor(Color.WHITE)
        circle.typeface = Typeface.DEFAULT_BOLD
        val cbg = GradientDrawable(); cbg.shape = GradientDrawable.OVAL
        cbg.setColor(Color.parseColor(color)); circle.background = cbg
        wrap.addView(circle, FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER))
        return wrap
    }

    private fun initialOf(name: String): String =
        name.trim().firstOrNull()?.uppercase() ?: "📱"

    // ---------- LAYAR UTAMA: cuma KIRIM / TERIMA ----------
    private fun showHome() {
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.background = pastel(); root.setPadding(dp(28), dp(36), dp(28), dp(24))
        root.gravity = Gravity.CENTER_HORIZONTAL

        val title = label("⚡ KirimKilat", 36f, true); title.gravity = Gravity.CENTER
        root.addView(title)
        val me = label("HP ini: ${deviceName()}  ✏️", 14f, false, "#5D6D7E")
        me.gravity = Gravity.CENTER; me.setPadding(0, dp(6), 0, dp(28))
        me.setOnClickListener { renameDevice() }
        root.addView(me)

        root.addView(bigButton("📤  KIRIM", "#2E86C1", 110) { openPicker() })
        root.addView(bigButton("📥  TERIMA", "#27AE60", 110) { openReceive() })

        val hint = label("Tanpa internet • tanpa iklan", 13f, false, "#808B96")
        hint.gravity = Gravity.CENTER; hint.setPadding(0, dp(18), 0, 0)
        root.addView(hint)
        setScreen(Screen.HOME, root)
    }

    private fun renameDevice() {
        val input = EditText(this); input.setText(deviceName()); input.setSelection(input.text.length)
        AlertDialog.Builder(this).setTitle("Nama HP ini")
            .setMessage("Nama ini yang terlihat di HP keluarga.")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotBlank()) { History.setDeviceName(this, n); showHome() }
            }
            .setNegativeButton("Batal", null).show()
    }

    // ---------- PILIH FILE: ListView recycling, baca folder di background ----------
    private fun storageRoot(): File = Environment.getExternalStorageDirectory()

    private fun isInsideStorage(f: File): Boolean =
        f.absolutePath.startsWith(storageRoot().absolutePath) && f.absolutePath != storageRoot().absolutePath

    /** Data baris yang sudah dihitung di background (UI tidak menyentuh disk). */
    private data class FileEntry(val file: File, val isDir: Boolean, val size: Long, val ext: String) {
        val path: String get() = file.absolutePath
        val isImage: Boolean get() = ext in IMAGE_EXTS
        val isVideo: Boolean get() = ext in VIDEO_EXTS
    }

    private class RowHolder(
        val row: LinearLayout, val thumb: ImageView, val thumbIcon: TextView,
        val name: TextView, val sub: TextView, val mark: TextView
    )

    private inner class PickAdapter : BaseAdapter() {
        var entries: List<FileEntry> = emptyList()
        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): FileEntry = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun hasStableIds(): Boolean = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: RowHolder
            if (convertView == null) {
                holder = buildRow()
                holder.row.tag = holder
            } else {
                holder = convertView.tag as RowHolder
            }
            bindRow(holder, entries[position])
            return holder.row
        }

        private fun buildRow(): RowHolder {
            val row = LinearLayout(this@MainActivity)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(10), dp(8), dp(12), dp(8))

            // Kotak thumbnail tetap 56dp: foto/video asli, atau ikon ringan.
            val thumbBox = FrameLayout(this@MainActivity)
            val thumbBg = GradientDrawable(); thumbBg.cornerRadius = dp(14).toFloat()
            thumbBg.setColor(Color.parseColor("#EBF5FB"))
            thumbBox.background = thumbBg
            thumbBox.clipToOutline = true
            thumbBox.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
            val thumb = ImageView(this@MainActivity)
            thumb.scaleType = ImageView.ScaleType.CENTER_CROP
            thumbBox.addView(thumb, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            val thumbIcon = label("", 26f); thumbIcon.gravity = Gravity.CENTER
            thumbBox.addView(thumbIcon, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            row.addView(thumbBox, LinearLayout.LayoutParams(dp(56), dp(56)))

            val texts = LinearLayout(this@MainActivity); texts.orientation = LinearLayout.VERTICAL
            texts.setPadding(dp(12), 0, dp(8), 0)
            val name = label("", 16f, true); name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            val sub = label("", 13f, false, "#808B96")
            texts.addView(name); texts.addView(sub)
            row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val mark = label("", 22f, true)
            row.addView(mark)
            return RowHolder(row, thumb, thumbIcon, name, sub, mark)
        }

        private fun bindRow(holder: RowHolder, e: FileEntry) {
            val checked = e.path in selectedPaths
            val bg = GradientDrawable(); bg.cornerRadius = dp(16).toFloat()
            bg.setColor(Color.parseColor(if (checked) "#D5F5E3" else "#FFFFFF"))
            if (checked) bg.setStroke(dp(2), Color.parseColor("#27AE60"))
            holder.row.background = bg
            holder.name.text = e.file.name
            holder.sub.text = if (e.isDir) "Folder" else fmtSize(e.size)
            holder.mark.text = if (checked) "✅" else if (e.isDir) "›" else "○"
            holder.mark.setTextColor(Color.parseColor(if (checked) "#27AE60" else "#B0BEC5"))
            holder.thumbIcon.text = when {
                e.isDir -> "📁"
                e.isImage -> "🖼"
                e.isVideo -> "🎬"
                e.ext in listOf("mp3", "wav", "ogg", "m4a") -> "🎵"
                e.ext == "apk" -> "📱"
                e.ext in listOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt") -> "📄"
                else -> "📦"
            }
            if (e.isImage || e.isVideo) loadThumbnail(holder, e) else {
                holder.thumb.tag = null
                holder.thumb.setImageBitmap(null)
                holder.thumbIcon.visibility = View.VISIBLE
            }
            holder.row.setOnClickListener {
                if (e.isDir && e.path !in selectedPaths) { currentDir = e.file; renderPick() }
                else toggleSelect(e.file)
            }
            holder.row.setOnLongClickListener { toggleSelect(e.file); true }
            // Tap thumbnail foto/video = pratinjau besar (tidak mengubah centang).
            val thumbBox = holder.thumb.parent as View
            if (e.isImage || e.isVideo) {
                thumbBox.setOnClickListener { showPreview(e) }
            } else {
                thumbBox.setOnClickListener(null)
                thumbBox.isClickable = false
            }
        }
    }

    private fun openPicker() {
        requestPermissions()
        currentDir = null
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.background = pastel(); root.setPadding(dp(16), dp(18), dp(16), dp(12))

        val head = LinearLayout(this); head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val back = label("‹", 34f, true, "#2E86C1"); back.setPadding(dp(8), 0, dp(14), 0)
        back.setOnClickListener { onBackPressed() }
        head.addView(back)
        pickTitle = label("Pilih yang mau dikirim", 21f, true)
        head.addView(pickTitle)
        root.addView(head)
        val tip = label("Tap folder untuk masuk • tekan lama untuk centang • tap foto untuk lihat", 13f, false, "#5D6D7E")
        tip.setPadding(dp(4), dp(2), 0, dp(8)); root.addView(tip)

        pickEmpty = label("", 15f, false, "#5D6D7E")
        pickEmpty.gravity = Gravity.CENTER
        pickEmpty.setPadding(dp(16), dp(28), dp(16), dp(28))
        pickEmpty.visibility = View.GONE
        root.addView(pickEmpty)

        pickAdapter = PickAdapter()
        pickList = ListView(this)
        pickList.adapter = pickAdapter
        pickList.divider = null
        pickList.dividerHeight = dp(8)
        pickList.setPadding(0, dp(4), 0, dp(4))
        pickList.clipToPadding = false
        // Scroll cepat: jangan decode thumbnail untuk baris yang cuma lewat.
        pickList.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, state: Int) {
                thumbScrolling = state == AbsListView.OnScrollListener.SCROLL_STATE_FLING
            }
            override fun onScroll(view: AbsListView?, first: Int, count: Int, total: Int) { }
        })
        root.addView(pickList, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        pickCount = bigButton("Kirim Sekarang", "#2E86C1", 68) { goRadar() }
        root.addView(pickCount)
        root.addView(smallLink("Tidak ketemu filenya? Buka file manager HP") { pickViaSaf() })
        setScreen(Screen.PICK, root)
        renderPick()
    }

    /** Dipanggil HANYA dari background thread. */
    private fun listEntries(dir: File?): List<FileEntry> {
        val files: List<File> = if (dir == null) {
            val names = listOf("Download", "DCIM", "Pictures", "Movies", "Music", "Documents",
                "WhatsApp/Media", "Android/media/com.whatsapp/WhatsApp/Media")
            val out = mutableListOf<File>()
            for (n in names) { val f = File(storageRoot(), n); if (f.isDirectory) out.add(f) }
            if (out.isEmpty()) storageRoot().listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }?.let { out.addAll(it) }
            out
        } else {
            dir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
        }
        // isDirectory/length di sini (background), bukan saat bind baris.
        val entries = files.map { f ->
            val isDir = f.isDirectory
            FileEntry(f, isDir, if (isDir) 0L else f.length(), f.extension.lowercase())
        }
        return if (dir == null) entries
        else entries.sortedWith(compareBy({ !it.isDir }, { it.file.name.lowercase() }))
    }

    private fun renderPick() {
        if (!::pickAdapter.isInitialized) return
        pickTitle.text = currentDir?.name ?: "Pilih yang mau dikirim"
        refreshPickCount()
        val dir = currentDir
        val cacheKey = dir?.absolutePath ?: "<root>"
        val cached = synchronized(listingCache) { listingCache[cacheKey] }
        if (cached != null && System.currentTimeMillis() - cached.first < LISTING_TTL_MS) {
            pickGen++
            showEntries(cached.second)
            return
        }
        // Tampilkan status memuat tanpa membekukan UI; hasil lama dibersihkan
        // supaya tidak salah tap folder sebelumnya.
        val gen = ++pickGen
        pickAdapter.entries = emptyList(); pickAdapter.notifyDataSetChanged()
        pickEmpty.text = "Membuka folder…"
        pickEmpty.visibility = View.VISIBLE
        try { listingExecutor.execute {
            val entries = try { listEntries(dir) } catch (e: Exception) { emptyList() }
            // Hasil kosong tidak di-cache: bisa jadi izin baru saja diberikan.
            if (entries.isNotEmpty()) synchronized(listingCache) {
                listingCache[cacheKey] = Pair(System.currentTimeMillis(), entries)
                while (listingCache.size > 24) {
                    val eldest = listingCache.keys.firstOrNull() ?: break
                    listingCache.remove(eldest)
                }
            }
            runOnUiThread {
                // Abaikan hasil basi (user sudah pindah folder / layar).
                if (gen != pickGen || screen != Screen.PICK) return@runOnUiThread
                showEntries(entries)
            }
        } } catch (e: Exception) { /* activity sudah ditutup */ }
    }

    private fun showEntries(entries: List<FileEntry>) {
        pickAdapter.entries = entries
        pickAdapter.notifyDataSetChanged()
        if (entries.isEmpty()) {
            pickEmpty.text = "Folder ini kosong / tidak bisa dibaca.\nPakai \"Buka file manager HP\" di bawah ya."
            pickEmpty.visibility = View.VISIBLE
        } else {
            pickEmpty.visibility = View.GONE
        }
        refreshPickCount()
    }

    private fun toggleSelect(f: File) {
        if (f.absolutePath in selectedPaths) selectedPaths.remove(f.absolutePath)
        else selectedPaths.add(f.absolutePath)
        // Cukup gambar ulang baris yang terlihat; tidak baca ulang folder.
        if (::pickAdapter.isInitialized) pickAdapter.notifyDataSetChanged()
        refreshPickCount()
    }

    // ---------- thumbnail foto/video asli (async + LruCache) ----------
    private fun loadThumbnail(holder: RowHolder, e: FileEntry) {
        holder.thumb.tag = e.path
        val cached = thumbCache.get(e.path)
        if (cached != null) {
            holder.thumb.setImageBitmap(cached)
            holder.thumbIcon.visibility = View.GONE
            return
        }
        holder.thumb.setImageBitmap(null)
        holder.thumbIcon.visibility = View.VISIBLE
        if (e.path in thumbFailed) return
        if (thumbScrolling) {
            // Sedang fling: tunda sebentar, coba lagi sampai scroll reda.
            holder.thumb.postDelayed({
                if (holder.thumb.tag == e.path) loadThumbnail(holder, e)
            }, 180)
            return
        }
        if (!thumbInFlight.add(e.path)) return
        try { thumbExecutor.execute {
            val bmp = try { decodeThumb(e, dp(112)) } catch (ex: Exception) { null }
            thumbInFlight.remove(e.path)
            if (bmp == null) {
                if (thumbFailed.size > 500) thumbFailed.clear()
                thumbFailed.add(e.path)
            }
            if (bmp != null) thumbCache.put(e.path, bmp)
            runOnUiThread {
                // View mungkin sudah di-recycle untuk file lain: cek tag.
                if (bmp != null && holder.thumb.tag == e.path) {
                    holder.thumb.setImageBitmap(bmp)
                    holder.thumbIcon.visibility = View.GONE
                }
            }
        } } catch (ex: Exception) { thumbInFlight.remove(e.path) }
    }

    /** Decode hemat memori: downsample mendekati ukuran target. Background only. */
    private fun decodeThumb(e: FileEntry, targetPx: Int): Bitmap? {
        if (e.isVideo) return videoThumb(e.path, targetPx)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(e.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx &&
            bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeFile(e.path, opts) ?: return null
        return applyExifRotation(e.path, bmp)
    }

    private fun applyExifRotation(path: String, bmp: Bitmap): Bitmap {
        return try {
            val orientation = ExifInterface(path)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val degrees = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) bmp else {
                val m = Matrix(); m.postRotate(degrees)
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (rotated !== bmp) bmp.recycle()
                rotated
            }
        } catch (e: Exception) { bmp }
    }

    private fun videoThumb(path: String, targetPx: Int): Bitmap? {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(path)
            if (Build.VERSION.SDK_INT >= 27) {
                // Jaga aspek rasio: kotak targetPx x targetPx, sisi panjang = targetPx.
                val vw = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: targetPx
                val vh = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: targetPx
                val scale = targetPx.toFloat() / maxOf(vw, vh).coerceAtLeast(1)
                val w = (vw * scale).toInt().coerceAtLeast(1)
                val h = (vh * scale).toInt().coerceAtLeast(1)
                retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
            } else {
                @Suppress("DEPRECATION")
                ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
            }
        } catch (e: Exception) {
            null
        } finally {
            try { retriever?.release() } catch (e: Exception) { }
        }
    }

    private fun showPreview(e: FileEntry) {
        val box = LinearLayout(this); box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER_HORIZONTAL; box.setPadding(dp(16), dp(12), dp(16), dp(8))
        val img = ImageView(this)
        img.adjustViewBounds = true
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        img.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(380))
        box.addView(img)
        val cap = label("${e.file.name}\n${fmtSize(e.size)}", 14f, false, "#5D6D7E")
        cap.gravity = Gravity.CENTER; cap.setPadding(0, dp(8), 0, 0)
        box.addView(cap)
        val dlg = AlertDialog.Builder(this).setView(box)
            .setPositiveButton("Tutup", null)
            .setNeutralButton(if (e.path in selectedPaths) "Batal centang" else "Centang file ini") { _, _ ->
                toggleSelect(e.file)
            }
            .create()
        dlg.show()
        // Pratinjau besar tetap downsample (maks ~1024px) di background.
        try { thumbExecutor.execute {
            val bmp = try { decodeThumb(e, 1024) } catch (ex: Exception) { null }
            runOnUiThread { if (dlg.isShowing && bmp != null) img.setImageBitmap(bmp) }
        } } catch (ex: Exception) { /* activity sudah ditutup */ }
    }

    private fun selectedCount(): Int = selectedPaths.size + selectedSaf.size

    private fun refreshPickCount() {
        if (!::pickCount.isInitialized) return
        val n = selectedCount()
        pickCount.text = if (n == 0) "Centang dulu yang mau dikirim" else "Kirim Sekarang  ($n dipilih)  ›"
        pickCount.alpha = if (n == 0) 0.55f else 1f
    }

    private fun pickViaSaf() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, REQ_SAF)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SAF || resultCode != RESULT_OK || data == null) return
        Thread {
            val uris = mutableListOf<Uri>()
            data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
            data.data?.let { if (uris.isEmpty()) uris.add(it) }
            for (uri in uris) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
                queryItem(uri)?.let { selectedSaf.add(it) }
            }
            runOnUiThread { refreshPickCount(); toast("${selectedSaf.size} file dari file manager siap dikirim") }
        }.start()
    }

    private fun queryItem(uri: Uri): SendItem? {
        var name = "file"; var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        if (size <= 0) try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
        } catch (e: Exception) { }
        return SendItem(uri, name, size.coerceAtLeast(0), name)
    }

    /** Semua yang tercentang -> daftar file siap kirim (folder diurai isinya). */
    private fun collectItems(): List<SendItem> {
        val out = mutableListOf<SendItem>()
        out.addAll(selectedSaf)
        for (path in selectedPaths) {
            val f = File(path)
            if (f.isFile) out.add(SendItem(Uri.fromFile(f), f.name, f.length(), f.name))
            else if (f.isDirectory) collectFolder(f, f.name, out)
        }
        return out
    }

    private fun collectFolder(dir: File, prefix: String, out: MutableList<SendItem>) {
        dir.listFiles()?.forEach { child ->
            if (child.name.startsWith(".")) return@forEach
            if (child.isDirectory) collectFolder(child, "$prefix/${child.name}", out)
            else if (child.isFile) out.add(SendItem(Uri.fromFile(child), child.name, child.length(), "$prefix/${child.name}"))
        }
    }

    // ---------- RADAR KIRIM ----------
    private fun goRadar() {
        if (selectedCount() == 0) { toast("Centang dulu file atau foldernya ya"); return }
        requestPermissions()
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.background = pastel(); root.setPadding(dp(24), dp(20), dp(24), dp(16))
        root.gravity = Gravity.CENTER_HORIZONTAL

        val head = LinearLayout(this); head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val back = label("‹", 34f, true, "#2E86C1"); back.setPadding(dp(8), 0, dp(14), 0)
        back.setOnClickListener { openPicker() }
        head.addView(back); head.addView(label("Kirim ke siapa?", 23f, true))
        root.addView(head)

        val meRow = LinearLayout(this); meRow.orientation = LinearLayout.HORIZONTAL
        meRow.gravity = Gravity.CENTER; meRow.setPadding(0, dp(14), 0, 0)
        meRow.addView(avatarCircle(initialOf(deviceName()), "#2E86C1", 64, pulse = false))
        val meText = label("Kamu\n${deviceName()}", 16f, true); meText.setPadding(dp(14), 0, 0, 0)
        meRow.addView(meText)
        root.addView(meRow)

        radarStatus = label("Mencari HP penerima…\nDi HP sana tap TERIMA ya", 16f, false, "#5D6D7E")
        radarStatus.gravity = Gravity.CENTER; radarStatus.setPadding(0, dp(16), 0, dp(6))
        root.addView(radarStatus)

        radarPeers = LinearLayout(this); radarPeers.orientation = LinearLayout.VERTICAL
        radarPeers.gravity = Gravity.CENTER_HORIZONTAL
        val scroll = ScrollView(this); scroll.addView(radarPeers)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(smallLink("Tidak ketemu? Cara lain") { showOtherWays(forReceive = false) })
        peersSignature = "\u0000"
        setScreen(Screen.RADAR, root)
        renderPeers()
        startDiscovery()
    }

    private fun renderPeers() {
        if (screen != Screen.RADAR || !::radarPeers.isInitialized) return
        // Daftar sama = jangan bangun ulang (animasi radar tidak restart).
        val signature = peers.joinToString("|") { it.name + "@" + it.host }
        if (signature == peersSignature && radarPeers.childCount > 0) return
        peersSignature = signature
        stopPulses(); pulseRings.clear()
        radarPeers.removeAllViews()
        if (peers.isEmpty()) {
            radarPeers.addView(avatarCircle("🔎", "#AED6F1", 92))
            radarStatus.text = "Mencari HP penerima…\nDi HP sana tap TERIMA ya"
            return
        }
        radarStatus.text = "Tap HP-nya, langsung terkirim 👇"
        for (peer in peers) {
            val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL; col.setPadding(0, dp(12), 0, dp(12))
            col.addView(avatarCircle(initialOf(peer.name), "#27AE60", 96))
            val n = label(peer.name, 20f, true); n.gravity = Gravity.CENTER
            col.addView(n)
            val tap = label("tap untuk kirim", 13f, false, "#808B96"); tap.gravity = Gravity.CENTER
            col.addView(tap)
            col.setOnClickListener { onPeerTapped(peer) }
            radarPeers.addView(col)
        }
    }

    private fun onPeerTapped(peer: Peer) {
        Thread {
            val items = collectItems()
            runOnUiThread {
                if (items.isEmpty()) { toast("File-nya tidak terbaca, coba pilih lagi"); return@runOnUiThread }
                if (peer.host.isNotBlank()) sendTo(peer.host, peer.port, peer.name, items)
                else {
                    toast("Menyambungkan ke ${peer.name}…")
                    ensureDiscovery().connectWifiDirect(peer.name) { host ->
                        if (host.isNotBlank()) sendTo(host, Protocol.TCP_PORT, peer.name, items)
                        else runOnUiThread {
                            AlertDialog.Builder(this).setTitle("Belum tersambung")
                                .setMessage("Coba lagi ya, atau di HP penerima buka \"Tidak ketemu? Cara lain\".")
                                .setPositiveButton("Oke", null).show()
                        }
                    }
                }
            }
        }.start()
    }

    private fun sendTo(host: String, port: Int, peerName: String, items: List<SendItem>) {
        try { ensureDiscovery().rememberPeer(peerName, host) } catch (e: Exception) { }
        discovery?.setQuiet(true)  // transfer jalan: discovery santai
        TransferService.start(this)
        Thread {
            showOverlay(true, peerName)
            Sender(this).send(host, port, deviceName(), items, transferListener("Mengirim ke", peerName, true))
        }.start()
    }

    // ---------- TERIMA: avatar sendiri besar, tunggu enak ----------
    private fun openReceive() {
        requestPermissions()
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.background = pastel(); root.setPadding(dp(24), dp(20), dp(24), dp(16))
        root.gravity = Gravity.CENTER_HORIZONTAL

        val head = LinearLayout(this); head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val back = label("‹", 34f, true, "#27AE60"); back.setPadding(dp(8), 0, dp(14), 0)
        back.setOnClickListener { showHome() }
        head.addView(back); head.addView(label("Terima File", 23f, true))
        root.addView(head)

        val spacer = View(this)
        root.addView(spacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(avatarCircle(initialOf(deviceName()), "#27AE60", 128))
        val name = label(deviceName(), 26f, true); name.gravity = Gravity.CENTER
        name.setPadding(0, dp(6), 0, dp(4)); root.addView(name)
        val wait = label("Menunggu kiriman…", 19f, false, "#1E8449"); wait.gravity = Gravity.CENTER
        root.addView(wait)
        val sub = label("Di HP pengirim, nama HP ini akan muncul.\nTinggal tap, lalu setujui di sini.", 14f, false, "#5D6D7E")
        sub.gravity = Gravity.CENTER; sub.setPadding(0, dp(8), 0, 0); root.addView(sub)
        val spacer2 = View(this)
        root.addView(spacer2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(smallLink("Tidak ketemu? Cara lain") { showOtherWays(forReceive = true) })
        setScreen(Screen.RECEIVE, root)
        startDiscovery()
        startReceiving()
    }

    private fun startReceiving() {
        if (receiving) return
        receiving = true
        TransferService.start(this)
        Thread {
            val r = Receiver(this); receiver = r
            r.serveOnce(deviceName(), { senderName, files -> askAccept(senderName, files) },
                transferListener("Menerima dari", "pengirim", false))
            receiving = false
        }.start()
    }

    private fun askAccept(senderName: String, files: List<IncomingFile>): Boolean {
        lastSender = senderName; lastFiles = files
        files.firstOrNull()?.let { History.setLastReceived(this, senderName, it.relativePath.ifBlank { it.name }) }
        val latch = CountDownLatch(1); var answer = false
        val total = files.sumOf { it.size }
        val list = files.take(6).joinToString("\n") { "• ${it.name} (${fmtSize(it.size)})" }
        runOnUiThread {
            val box = LinearLayout(this); box.orientation = LinearLayout.VERTICAL
            box.gravity = Gravity.CENTER_HORIZONTAL; box.setPadding(dp(24), dp(10), dp(24), dp(6))
            box.addView(avatarCircle(initialOf(senderName), "#2E86C1", 84, pulse = false))
            val t = label("$senderName mau kirim", 21f, true); t.gravity = Gravity.CENTER
            box.addView(t)
            val d = label("${files.size} file • ${fmtSize(total)}\n$list", 15f, false, "#5D6D7E")
            d.gravity = Gravity.CENTER; d.setPadding(0, dp(8), 0, dp(8)); box.addView(d)
            val dlg = AlertDialog.Builder(this).setView(box).setCancelable(false).create()
            box.addView(bigButton("✅  TERIMA", "#27AE60", 68) {
                answer = true; dlg.dismiss(); discovery?.setQuiet(true)
                showOverlay(false, senderName); latch.countDown() })
            box.addView(bigButton("Tolak", "#B03A2E", 56) {
                answer = false; dlg.dismiss(); latch.countDown() })
            dlg.show()
        }
        latch.await(120, TimeUnit.SECONDS)
        return answer
    }

    // ---------- menu kecil tersembunyi: Cara lain ----------
    private fun showOtherWays(forReceive: Boolean) {
        val items = arrayOf(
            "📶 Buat hotspot sendiri (tanpa WiFi rumah)",
            "⌨️ Sambung pakai kode angka",
            "💻 Kirim / terima lewat laptop (browser)",
            "🕘 Riwayat & file terakhir")
        AlertDialog.Builder(this).setTitle("Cara lain")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startHotspotQr()
                    1 -> manualConnect()
                    2 -> startLaptop()
                    3 -> showHistory()
                }
            }
            .setNegativeButton("Tutup", null).show()
    }

    private fun startHotspotQr() {
        toast("Menyalakan hotspot…")
        ensureDiscovery().startHotspot { ssid, password, ip ->
            runOnUiThread {
                val box = LinearLayout(this); box.orientation = LinearLayout.VERTICAL
                box.gravity = Gravity.CENTER_HORIZONTAL; box.setPadding(dp(20), dp(8), dp(20), dp(8))
                val img = ImageView(this)
                try { img.setImageBitmap(QrUtil.bitmap("KIRIMKILAT|ssid=$ssid|pass=$password|ip=$ip|port=${Protocol.TCP_PORT}")) } catch (e: Exception) { }
                box.addView(img)
                val t = label("Di HP satunya: gabung WiFi \"$ssid\"\nkata sandi \"$password\"\nlalu buka KirimKilat, tap KIRIM,\nnama HP ini akan muncul sendiri.", 16f)
                t.gravity = Gravity.CENTER; box.addView(t)
                AlertDialog.Builder(this).setTitle("Hotspot Siap").setView(box)
                    .setPositiveButton("Oke, Tunggu Kiriman") { _, _ -> openReceive() }
                    .setNegativeButton("Tutup", null).show()
            }
        }
    }

    private fun manualConnect() {
        val input = EditText(this); input.hint = "Kode angka dari HP penerima"
        AlertDialog.Builder(this).setTitle("Sambung Pakai Kode")
            .setMessage("Kode angkanya ada di HP penerima, menu \"Tidak ketemu? Cara lain\".")
            .setView(input)
            .setPositiveButton("Sambung") { _, _ ->
                val host = input.text.toString().trim()
                if (host.isBlank()) return@setPositiveButton
                Thread {
                    val items = collectItems()
                    runOnUiThread {
                        if (items.isEmpty()) toast("Pilih file dulu lewat tombol KIRIM ya")
                        else sendTo(host, Protocol.TCP_PORT, host, items)
                    }
                }.start()
            }
            .setNegativeButton("Batal", null).show()
    }

    private fun startLaptop() {
        if (httpShare != null) { httpShare?.stop(); httpShare = null; toast("Mode laptop dimatikan"); return }
        Thread {
            val items = collectItems()
            runOnUiThread {
                val hs = HttpShare(this)
                hs.onLog = { }
                hs.onReceived = { name ->
                    History.add(this, "✅ Menerima dari browser — $name"); toast("Diterima: $name") }
                httpShare = hs
                val url = hs.start(shareItems = items)
                if (url == null) {
                    httpShare = null
                    toast("Pastikan HP terhubung WiFi yang sama dengan laptop ya")
                    return@runOnUiThread
                }
                TransferService.start(this)
                val box = LinearLayout(this); box.orientation = LinearLayout.VERTICAL
                box.gravity = Gravity.CENTER_HORIZONTAL; box.setPadding(dp(20), dp(8), dp(20), dp(8))
                val img = ImageView(this)
                try { img.setImageBitmap(QrUtil.bitmap(url)) } catch (e: Exception) { }
                box.addView(img)
                val t = label("Di laptop (satu WiFi) buka browser ke:\n$url", 16f, true)
                t.gravity = Gravity.CENTER; box.addView(t)
                AlertDialog.Builder(this).setTitle("Lewat Laptop").setView(box)
                    .setPositiveButton("Oke", null).show()
            }
        }.start()
    }

    private fun showHistory() {
        val b = AlertDialog.Builder(this).setTitle("Riwayat")
            .setMessage(History.all(this)).setPositiveButton("Tutup", null)
        if (History.lastFileRel(this).isNotBlank()) {
            b.setNeutralButton("📂 Buka File Terakhir") { _, _ -> openReceivedFile() }
            b.setNegativeButton("🗂 Lihat Folder") { _, _ -> openReceivedFolder() }
        }
        b.show()
    }

    // ---------- sambungan di belakang layar ----------
    private fun ensureDiscovery(): Discovery {
        if (discovery == null) {
            discovery = Discovery(this).apply {
                onLog = { }
                onPeers = { list -> runOnUiThread { peers = list; renderPeers() } }
            }
        }
        return discovery!!
    }

    private fun startDiscovery() {
        val d = ensureDiscovery()
        d.startUdp(deviceName())
        d.startWifiDirect(deviceName())
    }

    private fun requestPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            want.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            want.add(Manifest.permission.POST_NOTIFICATIONS)
            want.add(Manifest.permission.READ_MEDIA_IMAGES)
            want.add(Manifest.permission.READ_MEDIA_VIDEO)
            want.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            want.add(Manifest.permission.ACCESS_FINE_LOCATION)
            want.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT <= 28) want.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        synchronized(listingCache) { listingCache.clear() }
        thumbFailed.clear()
        if (screen == Screen.PICK) renderPick()
        if (screen == Screen.RADAR || screen == Screen.RECEIVE) startDiscovery()
    }

    // ---------- overlay MENGIRIM / MENERIMA ----------
    private fun buildOverlay() {
        overlay = LinearLayout(this); overlay.orientation = LinearLayout.VERTICAL
        overlay.gravity = Gravity.CENTER; overlay.setPadding(dp(28), dp(28), dp(28), dp(28))
        overlay.visibility = View.GONE
        ovTitle = label("", 30f, true, "#FFFFFF"); ovTitle.gravity = Gravity.CENTER
        overlay.addView(ovTitle)
        ovAnim = label("📱  ➜  📄  ➜  📱", 34f, true, "#FFFFFF"); ovAnim.gravity = Gravity.CENTER
        overlay.addView(ovAnim)
        ovPercent = label("0%", 56f, true, "#FFFFFF"); ovPercent.gravity = Gravity.CENTER
        overlay.addView(ovPercent)
        ovBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); ovBar.max = 100
        overlay.addView(ovBar)
        ovDetail = label("", 17f, false, "#FFFFFF"); ovDetail.gravity = Gravity.CENTER
        overlay.addView(ovDetail)
        ovButtons = LinearLayout(this); ovButtons.orientation = LinearLayout.VERTICAL
        overlay.addView(ovButtons)
    }

    private fun showOverlay(isSend: Boolean, otherName: String) {
        runOnUiThread {
            overlay.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                if (isSend) intArrayOf(Color.parseColor("#1A5276"), Color.parseColor("#2E86C1"))
                else intArrayOf(Color.parseColor("#145A32"), Color.parseColor("#27AE60")))
            ovTitle.text = if (isSend) "📤 MENGIRIM\nke $otherName" else "📥 MENERIMA\ndari $otherName"
            ovAnim.text = "📱  ➜  📄  ➜  📱"
            ovPercent.text = "0%"; ovBar.progress = 0; ovDetail.text = "Menyiapkan…"
            ovButtons.removeAllViews()
            overlay.alpha = 0f; overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1f).setDuration(250).start()
            ovAnimator?.cancel()
            ovAnimator = ObjectAnimator.ofFloat(ovAnim, "translationX", -dp(18).toFloat(), dp(18).toFloat()).apply {
                duration = 900; repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE; start() }
        }
    }

    private fun hideOverlay() {
        discovery?.setQuiet(false)
        runOnUiThread {
            ovAnimator?.cancel()
            overlay.animate().alpha(0f).setDuration(200)
                .withEndAction { overlay.visibility = View.GONE }.start()
            if (screen == Screen.RECEIVE) startReceiving()
        }
    }

    private fun overlayDone(isSend: Boolean, success: Boolean, message: String) {
        discovery?.setQuiet(false)
        runOnUiThread {
            ovAnimator?.cancel(); ovAnim.translationX = 0f
            ovAnim.text = if (success) "✅" else "❌"
            ovAnim.animate().scaleX(1.6f).scaleY(1.6f).setDuration(220)
                .withEndAction { ovAnim.animate().scaleX(1f).scaleY(1f).setDuration(220).start() }.start()
            ovTitle.text = when { success && isSend -> "✅ Terkirim!"; success -> "✅ Diterima!"; else -> "Gagal" }
            if (success) { ovPercent.text = "100%"; ovBar.progress = 100 }
            ovDetail.text = message
            ovButtons.removeAllViews()
            if (success && !isSend && lastFiles.isNotEmpty()) {
                ovButtons.addView(bigButton("📂 BUKA FILE", "#F39C12", 68) { openReceivedFile() })
                ovButtons.addView(bigButton("🗂 LIHAT FOLDER", "#8E44AD", 68) { openReceivedFolder() })
            }
            ovButtons.addView(bigButton("SELESAI", "#5D6D7E", 64) {
                hideOverlay()
                if (isSend && success) { selectedPaths.clear(); selectedSaf.clear(); showHome() }
            })
        }
    }

    private fun transferListener(direction: String, otherName: String, isSend: Boolean): TransferListener =
        object : TransferListener {
            @Volatile private var lastUiMs = 0L
            override fun onProgress(fileIndex: Int, totalFiles: Int, fileName: String,
                                    bytesDone: Long, bytesTotal: Long, speedBps: Long, etaSec: Long) {
                // Throttle UI maks ~4x/detik (100% selalu lolos).
                val now = System.currentTimeMillis()
                if (bytesDone < bytesTotal && now - lastUiMs < 250) return
                lastUiMs = now
                runOnUiThread {
                    val pct = if (bytesTotal > 0) (bytesDone * 100 / bytesTotal).toInt() else 0
                    if (overlay.visibility != View.VISIBLE) showOverlay(isSend, otherName)
                    ovPercent.text = "$pct%"; ovBar.progress = pct
                    ovDetail.text = "File ${fileIndex + 1} dari $totalFiles: $fileName\n" +
                        "${fmtSize(bytesDone)} / ${fmtSize(bytesTotal)}  •  ${fmtSize(speedBps)}/detik  •  sisa ±${etaSec} detik"
                }
            }
            override fun onDone(success: Boolean, message: String) {
                TransferService.stop(this@MainActivity)
                overlayDone(isSend, success, message)
                History.add(this@MainActivity,
                    (if (success) "✅ " else "❌ ") + "$direction $otherName — $message")
            }
            override fun onLog(msg: String) { }
        }

    // ---------- buka file / folder diterima ----------
    private fun receivedFolderRel(): String =
        "Download/KirimKilat/${lastSender.ifBlank { History.lastSender(this) }}"

    private fun openReceivedFile() {
        val file = lastFiles.firstOrNull()
        val rel = file?.relativePath?.ifBlank { file.name } ?: History.lastFileRel(this)
        val name = file?.name ?: rel.substringAfterLast('/')
        if (rel.isBlank()) { toast("Belum ada file diterima"); return }
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"
        try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= 29) {
                val dir = receivedFolderRel() + if (rel.contains('/')) "/" + rel.substringBeforeLast('/') else ""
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
                    Environment.DIRECTORY_DOWNLOADS),
                    "KirimKilat/${lastSender.ifBlank { History.lastSender(this) }}"), rel)
                FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            }
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
        } catch (e: Exception) {
            toast("Tidak ada aplikasi untuk membuka $name. Coba Lihat Folder.")
        }
    }

    private fun openReceivedFolder() {
        val rel = receivedFolderRel()
        try {
            val uri = Uri.parse("content://com.android.externalstorage.documents/document/" +
                Uri.encode("primary:$rel"))
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "vnd.android.document/directory")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
        } catch (e: Exception) {
            toast("Foldernya: $rel (buka lewat aplikasi File / Download)")
        }
    }

    private companion object {
        val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
        val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "3gp", "webm", "avi")
        const val LISTING_TTL_MS = 30_000L
    }
}
