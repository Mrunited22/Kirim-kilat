package com.mrunited.kirimkilat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Peer yang ditemukan.
 *
 * [via] bernilai "WiFi sama" (hasil broadcast UDP, [host] = IP peer) atau
 * "WiFi Direct" (hasil discoverPeers, [host] masih kosong karena IP baru
 * diketahui setelah [Discovery.connectWifiDirect] berhasil).
 * [port] adalah port server transfer peer (47821).
 */
data class Peer(val name: String, val host: String, val port: Int, val via: String)

/**
 * Penemuan peer KirimKilat lewat tiga jalur:
 *  1. UDP broadcast di WiFi yang sama ([startUdp]/[stopUdp]).
 *  2. WiFi Direct / WifiP2p ([startWifiDirect]/[connectWifiDirect]/[stopWifiDirect]).
 *  3. Hotspot lokal tanpa internet ([startHotspot]/[stopHotspot], API 26+).
 *
 * Izin yang harus dinyatakan di AndroidManifest (dan diminta runtime oleh UI
 * sebelum memanggil fungsi terkait):
 *  - INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE
 *  - CHANGE_WIFI_MULTICAST_STATE (untuk MulticastLock penerima broadcast)
 *  - NEARBY_WIFI_DEVICES (API 33+, boleh android:usesPermissionFlags="neverForLocation")
 *  - ACCESS_FINE_LOCATION (API <= 32, untuk WiFi Direct & LocalOnlyHotspot)
 *
 * Semua callback ([onPeers], [onLog], dan callback parameter) dipanggil di
 * main thread, jadi aman langsung memperbarui UI.
 */
class Discovery(private val context: android.content.Context) {

    var onPeers: ((List<Peer>) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ UDP

    @Volatile
    private var udpRunning = false

    /** True saat tersambung/transfer: broadcast & discovery diperlambat. */
    @Volatile
    private var quiet = false

    fun setQuiet(value: Boolean) {
        if (quiet == value) return
        quiet = value
        if (value) {
            mainHandler.removeCallbacks(wifiDirectRediscover)
        } else if (wifiDirectRunning && pendingConnectCallback == null) {
            scheduleWifiDirectRediscover(REDISCOVER_DELAY_MS)
        }
    }
    private var udpListenSocket: DatagramSocket? = null
    private var udpSendSocket: DatagramSocket? = null
    private var udpListenThread: Thread? = null
    private var udpSendThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Peer UDP berdasarkan host/IP. */
    private val udpPeers = ConcurrentHashMap<String, Peer>()
    private val udpLastSeen = ConcurrentHashMap<String, Long>()

    /**
     * Mulai mengumumkan diri dan mendengarkan pengumuman peer lain.
     * Agresif multi-jalur: pesan "KIRIMKILAT1|<deviceName>|47821" dikirim
     * ke 255.255.255.255:47822 DAN broadcast subnet tiap interface,
     * interval awal 500 ms (10 putaran pertama) lalu melambat ke 1,5
     * detik; penerima mendengar terus. Peer ingatan ([rememberPeer])
     * langsung ditampilkan paling atas. Peer yang ditemukan dilaporkan
     * lewat [onPeers] dengan via "WiFi sama"; broadcast dari diri sendiri
     * (nama sama DAN IP pengirim adalah IP lokal kita) diabaikan.
     * Peer yang tidak terdengar > 6 detik dibuang dari daftar.
     */
    fun startUdp(deviceName: String) {
        if (udpRunning) return
        val safeName = deviceName.replace('|', ' ').replace('\n', ' ').trim()
            .ifEmpty { "KirimKilat" }
        udpRunning = true
        udpPeers.clear()
        udpLastSeen.clear()
        acquireMulticastLock()

        udpListenThread = Thread({ udpListenLoop(safeName) }, "kirimkilat-udp-listen")
            .apply { isDaemon = true; start() }
        udpSendThread = Thread({ udpSendLoop(safeName) }, "kirimkilat-udp-send")
            .apply { isDaemon = true; start() }
        log("Mencari peer di WiFi yang sama...")
        emitPeers()
    }

    /** Mulai ulang pencarian UDP agresif dari awal (tap KIRIM / Cari HP Lagi). */
    fun restartUdp(deviceName: String) {
        stopUdp()
        startUdp(deviceName)
    }

    fun stopUdp() {
        if (!udpRunning) return
        udpRunning = false
        try {
            udpListenSocket?.close()
        } catch (e: Exception) {
            // abaikan, socket memang sedang ditutup
        }
        try {
            udpSendSocket?.close()
        } catch (e: Exception) {
            // abaikan
        }
        udpListenSocket = null
        udpSendSocket = null
        udpListenThread?.interrupt()
        udpSendThread?.interrupt()
        udpListenThread = null
        udpSendThread = null
        releaseMulticastLock()
        udpPeers.clear()
        udpLastSeen.clear()
        emitPeers()
    }

    private fun udpListenLoop(myName: String) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(UDP_PORT))
            }
            udpListenSocket = socket
            val buffer = ByteArray(1024)
            while (udpRunning) {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                val parts = text.split('|')
                if (parts.size != 3 || parts[0] != PROTOCOL) continue
                val peerName = parts[1].trim()
                val peerPort = parts[2].trim().toIntOrNull() ?: continue
                if (peerName.isEmpty() || peerPort !in 1..65535) continue
                val host = packet.address?.hostAddress ?: continue

                // Abaikan broadcast diri sendiri: nama sama dan IP pengirim
                // adalah salah satu IP lokal kita.
                if (peerName == myName && host in localIpv4Addresses()) continue

                val peer = Peer(peerName, host, peerPort, VIA_WIFI)
                val previous = udpPeers.put(host, peer)
                udpLastSeen[host] = System.currentTimeMillis()
                if (previous != peer) emitPeers()
            }
        } catch (e: Exception) {
            // SocketException saat stopUdp() menutup socket adalah normal.
            if (udpRunning) {
                log("Pencarian WiFi gagal: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            try {
                socket?.close()
            } catch (e: Exception) {
                // abaikan
            }
        }
    }

    private fun udpSendLoop(myName: String) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true }
            udpSendSocket = socket
            val payload = "$PROTOCOL|$myName|$TRANSFER_PORT".toByteArray(Charsets.UTF_8)
            var round = 0
            var targets: Set<InetAddress> = emptySet()
            var targetsAtMs = 0L
            while (udpRunning) {
                // Target broadcast di-cache 30 detik: enumerasi interface
                // tiap putaran itu mahal di HP lemah.
                val nowMs = System.currentTimeMillis()
                if (targets.isEmpty() || nowMs - targetsAtMs > 30_000L) {
                    val fresh = mutableSetOf(InetAddress.getByName("255.255.255.255"))
                    try {
                        val ifaces = NetworkInterface.getNetworkInterfaces()
                        while (ifaces.hasMoreElements()) {
                            for (addr in ifaces.nextElement().interfaceAddresses) {
                                addr.broadcast?.let { fresh.add(it) }
                            }
                        }
                    } catch (e: Exception) { }
                    targets = fresh
                    targetsAtMs = nowMs
                }
                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, target, UDP_PORT))
                    } catch (e: Exception) {
                        if (udpRunning && round == 0) {
                            log("Gagal mengirim broadcast: ${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                }
                expireUdpPeers()
                // Backoff santai: cepat di awal (ketemu teman), lalu melambat.
                // Saat transfer (quiet) cukup 4 detik sekali.
                val delayMs = when {
                    quiet -> 4000L
                    round < 2 -> 500L
                    round < 4 -> 1000L
                    round < 6 -> 2000L
                    else -> BROADCAST_INTERVAL_MS
                }
                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    break
                }
                round++
            }
        } catch (e: Exception) {
            if (udpRunning) {
                log("Broadcast WiFi gagal: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            try {
                socket?.close()
            } catch (e: Exception) {
                // abaikan
            }
        }
    }

    private fun expireUdpPeers() {
        val cutoff = System.currentTimeMillis() - PEER_EXPIRY_MS
        var changed = false
        for ((host, seenAt) in udpLastSeen) {
            if (seenAt < cutoff) {
                udpLastSeen.remove(host)
                if (udpPeers.remove(host) != null) changed = true
            }
        }
        if (changed) emitPeers()
    }

    /**
     * Sebagian perangkat menyaring paket broadcast/multicast saat WiFi
     * hemat daya; MulticastLock membuat penerima UDP tetap menerima.
     */
    private fun acquireMulticastLock() {
        try {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock("kirimkilat-discovery")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            log("MulticastLock tidak bisa diambil: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            val lock = multicastLock
            if (lock != null && lock.isHeld) lock.release()
        } catch (e: Exception) {
            // abaikan
        }
        multicastLock = null
    }

    // ----------------------------------------------------------- WiFi Direct

    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var p2pReceiverRegistered = false

    @Volatile
    private var wifiDirectRunning = false

    /** Nama peer WiFi Direct -> deviceAddress (MAC P2P), untuk connect. */
    private val wifiDirectAddresses = ConcurrentHashMap<String, String>()

    /** Peer WiFi Direct berdasarkan nama; host masih kosong sebelum connect. */
    private val wifiDirectPeers = ConcurrentHashMap<String, Peer>()

    private var pendingConnectCallback: ((String) -> Unit)? = null

    private var wifiDirectRetryAttempts = 0
    private val wifiDirectRediscover = Runnable {
        if (wifiDirectRunning && !quiet && pendingConnectCallback == null) {
            discoverWifiDirectPeers()
        }
    }

    /**
     * Mulai mencari peer WiFi Direct. Peer yang ditemukan dilaporkan lewat
     * [onPeers] dengan host "" dan via "WiFi Direct" — TIDAK otomatis
     * connect; UI memilih peer lalu memanggil [connectWifiDirect].
     *
     * Catatan: nama yang tampil di perangkat lain adalah nama perangkat
     * sistem (pengaturan WiFi Direct Android), bukan [deviceName]; parameter
     * ini diterima agar API simetris dengan [startUdp].
     */
    @Suppress("UNUSED_PARAMETER")
    fun startWifiDirect(deviceName: String) {
        if (wifiDirectRunning && p2pChannel != null) return  // sudah jalan, jangan ulangi
        wifiDirectRunning = true
        if (!initWifiP2p()) return
        log("Mencari peer WiFi Direct (nama tampil mengikuti nama perangkat sistem)...")
        wifiDirectRetryAttempts = 0
        mainHandler.removeCallbacks(wifiDirectRediscover)
        discoverWifiDirectPeers()
    }

    /**
     * Connect ke peer WiFi Direct bernama [peerName] (harus pernah muncul
     * dari [startWifiDirect]).
     *
     * [onConnected] dipanggil sekali dengan:
     *  - IP group owner (mis. "192.168.49.1") bila peer yang menjadi group
     *    owner — UI bisa langsung connect sebagai pengirim ke IP itu; atau
     *  - "" (kosong) bila KITA yang menjadi group owner. Artinya peer yang
     *    akan connect ke kita, jadi UI sebaiknya masuk mode Terima dan
     *    menunggu koneksi masuk di port 47821.
     *
     * Bila peer tidak dikenal atau connect gagal, hanya [onLog] yang
     * dipanggil (callback tidak dipanggil) agar "" tidak disalahartikan
     * sebagai group owner.
     */
    fun connectWifiDirect(peerName: String, onConnected: (String) -> Unit) {
        val address = wifiDirectAddresses[peerName]
        if (address == null) {
            log("Peer WiFi Direct \"$peerName\" tidak dikenal, cari ulang dulu.")
            return
        }
        if (!initWifiP2p()) return
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return

        // Jangan ganggu proses connect dengan discovery ulang.
        mainHandler.removeCallbacks(wifiDirectRediscover)
        pendingConnectCallback = onConnected
        val config = WifiP2pConfig().apply {
            deviceAddress = address
            wps.setup = WpsInfo.PBC
            // Nilai rendah = kita lebih suka peer yang jadi group owner,
            // supaya kita dapat IP-nya dan bisa langsung mengirim.
            // Android tetap bisa memutuskan sebaliknya (lihat onConnected "").
            groupOwnerIntent = 0
        }
        try {
            manager.connect(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    log("Menghubungkan ke \"$peerName\" via WiFi Direct...")
                    // Bila sudah terhubung dari sebelumnya, broadcast
                    // CONNECTION_CHANGED mungkin tidak datang lagi.
                    mainHandler.postDelayed({ checkConnectionInfo() }, 1500)
                }

                override fun onFailure(reason: Int) {
                    pendingConnectCallback = null
                    log(
                        "Connect WiFi Direct gagal (kode $reason)." +
                            if (wifiDirectRunning) " Pencarian peer dilanjutkan otomatis." else ""
                    )
                    if (wifiDirectRunning) scheduleWifiDirectRediscover(3000)
                }
            })
        } catch (e: SecurityException) {
            pendingConnectCallback = null
            log(permissionHint())
        } catch (e: Exception) {
            pendingConnectCallback = null
            log("Connect WiFi Direct gagal: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Berhenti mencari peer WiFi Direct dan kosongkan daftar peer-nya.
     * Grup yang sudah terhubung TIDAK diputus, supaya transfer yang sedang
     * berjalan tidak terganggu. Peta nama -> alamat tetap disimpan agar
     * [connectWifiDirect] masih bisa dipanggil setelah stop.
     */
    fun stopWifiDirect() {
        wifiDirectRunning = false
        wifiDirectRetryAttempts = 0
        mainHandler.removeCallbacks(wifiDirectRediscover)
        val manager = p2pManager
        val channel = p2pChannel
        if (manager != null && channel != null) {
            try {
                manager.stopPeerDiscovery(channel, null)
            } catch (e: SecurityException) {
                log(permissionHint())
            } catch (e: Exception) {
                // abaikan, discovery mungkin memang tidak berjalan
            }
        }
        // Bila connect sedang menunggu info koneksi, receiver dipertahankan
        // sampai callback terkirim (lihat checkConnectionInfo).
        if (pendingConnectCallback == null) unregisterP2pReceiver()
        wifiDirectPeers.clear()
        emitPeers()
    }

    private fun initWifiP2p(): Boolean {
        val manager = p2pManager ?: run {
            val found = context.applicationContext
                .getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (found == null) {
                log("WiFi Direct tidak tersedia di perangkat ini.")
                return false
            }
            p2pManager = found
            found
        }
        if (p2pChannel == null) {
            p2pChannel = manager.initialize(context, Looper.getMainLooper(), null)
            if (p2pChannel == null) {
                log("WiFi Direct gagal diinisialisasi.")
                return false
            }
        }
        if (!p2pReceiverRegistered) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    when (intent.action) {
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION ->
                            requestWifiDirectPeers()
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION ->
                            checkConnectionInfo()
                        WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                            val state = intent.getIntExtra(
                                WifiP2pManager.EXTRA_WIFI_STATE,
                                WifiP2pManager.WIFI_P2P_STATE_DISABLED
                            )
                            if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                                log("WiFi Direct mati, nyalakan WiFi dulu.")
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // API 33+: receiver internal wajib menyatakan exported/tidak.
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
                p2pReceiver = receiver
                p2pReceiverRegistered = true
            } catch (e: SecurityException) {
                log(permissionHint())
                return false
            } catch (e: Exception) {
                log("WiFi Direct gagal mulai: ${e.message ?: e.javaClass.simpleName}")
                return false
            }
        }
        return true
    }

    private fun unregisterP2pReceiver() {
        val receiver = p2pReceiver ?: return
        try {
            context.unregisterReceiver(receiver)
        } catch (e: Exception) {
            // sudah tidak terdaftar, abaikan
        }
        p2pReceiver = null
        p2pReceiverRegistered = false
    }

    private fun discoverWifiDirectPeers() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        try {
            manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    wifiDirectRetryAttempts = 0
                    // Daftar peer datang lewat broadcast PEERS_CHANGED.
                    // Discovery Android bisa berhenti sendiri setelah
                    // beberapa saat, jadi jadwalkan pencarian ulang berkala
                    // selama startWifiDirect masih aktif.
                    scheduleWifiDirectRediscover(REDISCOVER_DELAY_MS)
                }

                override fun onFailure(reason: Int) {
                    if (!wifiDirectRunning) return
                    if (reason == WifiP2pManager.BUSY) {
                        // Discovery sebelumnya masih jalan, bukan kegagalan;
                        // cek lagi nanti tanpa mengotori log.
                        scheduleWifiDirectRediscover(REDISCOVER_DELAY_MS)
                        return
                    }
                    // Gagal: coba lagi otomatis dengan jeda membesar
                    // (2, 4, 8, lalu maks 16 detik) selama masih aktif.
                    wifiDirectRetryAttempts++
                    val delay = minOf(
                        4000L shl minOf(wifiDirectRetryAttempts - 1, 3),
                        30000L
                    )
                    log("Pencarian WiFi Direct gagal (kode $reason), coba lagi otomatis...")
                    scheduleWifiDirectRediscover(delay)
                }
            })
        } catch (e: SecurityException) {
            // Izin kurang: mengulang tidak akan membantu, cukup beri tahu.
            log(permissionHint())
        } catch (e: Exception) {
            log("Pencarian WiFi Direct gagal: ${e.message ?: e.javaClass.simpleName}")
            if (wifiDirectRunning) scheduleWifiDirectRediscover(REDISCOVER_DELAY_MS)
        }
    }

    private fun scheduleWifiDirectRediscover(delayMs: Long) {
        mainHandler.removeCallbacks(wifiDirectRediscover)
        mainHandler.postDelayed(wifiDirectRediscover, delayMs)
    }

    private fun requestWifiDirectPeers() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        try {
            manager.requestPeers(channel) { peerList ->
                val freshAddresses = HashMap<String, String>()
                val freshPeers = HashMap<String, Peer>()
                for (device in peerList.deviceList) {
                    val address = device.deviceAddress ?: continue
                    val name = device.deviceName?.takeIf { it.isNotBlank() } ?: address
                    freshAddresses[name] = address
                    freshPeers[name] = Peer(name, "", TRANSFER_PORT, VIA_WIFI_DIRECT)
                }
                // Ganti total agar alamat peer yang sudah hilang tidak basi.
                wifiDirectAddresses.clear()
                wifiDirectAddresses.putAll(freshAddresses)
                wifiDirectPeers.clear()
                wifiDirectPeers.putAll(freshPeers)
                emitPeers()
            }
        } catch (e: SecurityException) {
            log(permissionHint())
        } catch (e: Exception) {
            log("Gagal membaca peer WiFi Direct: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun checkConnectionInfo() {
        if (pendingConnectCallback == null) return
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        try {
            manager.requestConnectionInfo(channel) { info ->
                if (info == null || !info.groupFormed) return@requestConnectionInfo
                // Ambil callback sekali saja; panggilan berikutnya diabaikan.
                val cb = pendingConnectCallback ?: return@requestConnectionInfo
                pendingConnectCallback = null
                if (info.isGroupOwner) {
                    log("Kita group owner WiFi Direct, menunggu peer connect (mode Terima).")
                    mainHandler.post { cb("") }
                } else {
                    val host = info.groupOwnerAddress?.hostAddress ?: ""
                    if (host.isEmpty()) {
                        log("Terhubung WiFi Direct tapi IP group owner kosong.")
                    } else {
                        log("Terhubung WiFi Direct, IP peer $host.")
                    }
                    mainHandler.post { cb(host) }
                }
                if (!wifiDirectRunning) unregisterP2pReceiver()
            }
        } catch (e: SecurityException) {
            pendingConnectCallback = null
            log(permissionHint())
        } catch (e: Exception) {
            log("Gagal membaca info koneksi WiFi Direct: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun permissionHint(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            "Izin perangkat WiFi terdekat (NEARBY_WIFI_DEVICES) belum diberikan."
        } else {
            "Izin lokasi (ACCESS_FINE_LOCATION) belum diberikan, WiFi Direct butuh itu."
        }

    // ---------------------------------------------------------------- Hotspot

    /**
     * Reservation LocalOnlyHotspot (API 26+), disimpan sebagai Any agar kelas
     * ini tetap aman dimuat di API 24-25.
     */
    private var hotspotReservation: Any? = null
    private var hotspotInfo: Triple<String, String, String>? = null

    /**
     * Nyalakan hotspot lokal (tanpa internet) agar peer bisa bergabung lalu
     * ditemukan lewat broadcast UDP. [onReady] menerima SSID, password, dan
     * IP kita di jaringan hotspot ("" bila IP belum terbaca).
     *
     * Hanya API 26+ (Android 8.0). Di bawah itu, atau bila gagal, instruksi
     * menyalakan hotspot manual dikirim lewat [onLog].
     */
    fun startHotspot(onReady: (ssid: String, password: String, ip: String) -> Unit) {
        hotspotInfo?.let { (ssid, password, ip) ->
            mainHandler.post { onReady(ssid, password, ip) }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            log(
                "Hotspot otomatis butuh Android 8.0+. Nyalakan hotspot manual " +
                    "di Pengaturan, lalu minta teman bergabung ke hotspot itu."
            )
            return
        }
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            log("WiFi tidak tersedia di perangkat ini.")
            return
        }
        try {
            wifi.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(
                        reservation: WifiManager.LocalOnlyHotspotReservation
                    ) {
                        hotspotReservation = reservation
                        val ssid: String
                        val password: String
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val config = reservation.softApConfiguration
                            ssid = config?.ssid ?: ""
                            password = config?.passphrase ?: ""
                        } else {
                            @Suppress("DEPRECATION")
                            val config = reservation.wifiConfiguration
                            ssid = config?.SSID?.trim('"') ?: ""
                            password = config?.preSharedKey ?: ""
                        }
                        val ip = hotspotIp()
                        if (ip != null) {
                            deliverHotspot(onReady, ssid, password, ip)
                        } else {
                            // Interface hotspot kadang baru punya IP sesaat
                            // setelah onStarted; coba sekali lagi.
                            mainHandler.postDelayed({
                                deliverHotspot(onReady, ssid, password, hotspotIp() ?: "")
                            }, 700)
                        }
                    }

                    override fun onFailed(reason: Int) {
                        hotspotReservation = null
                        hotspotInfo = null
                        log(
                            "Hotspot gagal dinyalakan (kode $reason). " +
                                "Coba nyalakan hotspot manual di Pengaturan."
                        )
                    }

                    override fun onStopped() {
                        hotspotReservation = null
                        hotspotInfo = null
                        log("Hotspot mati.")
                    }
                },
                mainHandler
            )
        } catch (e: SecurityException) {
            log(permissionHint())
        } catch (e: IllegalStateException) {
            log(
                "Hotspot tidak bisa dinyalakan sekarang " +
                    "(${e.message ?: "sudah aktif/terbatas"}). " +
                    "Coba nyalakan hotspot manual di Pengaturan."
            )
        } catch (e: Exception) {
            log("Hotspot gagal: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun stopHotspot() {
        val reservation = hotspotReservation
        hotspotReservation = null
        hotspotInfo = null
        if (reservation != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                (reservation as? WifiManager.LocalOnlyHotspotReservation)?.close()
            } catch (e: Exception) {
                // abaikan, hotspot mungkin sudah mati
            }
        }
    }

    private fun deliverHotspot(
        onReady: (ssid: String, password: String, ip: String) -> Unit,
        ssid: String,
        password: String,
        ip: String
    ) {
        if (hotspotReservation == null) return // sudah di-stop sebelum IP terbaca
        hotspotInfo = Triple(ssid, password, ip)
        log("Hotspot siap: $ssid" + if (ip.isNotEmpty()) " (IP kita $ip)" else "")
        mainHandler.post { onReady(ssid, password, ip) }
    }

    // -------------------------------------------------------------------- IP

    /**
     * IP IPv4 kita di jaringan lokal: interface wlan0 lebih dulu, lalu ap0
     * (hotspot), lalu interface WiFi/hotspot lain. Null bila tidak ada
     * (WiFi & hotspot mati).
     */
    fun localIp(): String? =
        ipForInterfaces(listOf("wlan0", "ap0", "wlan1", "swlan0"))

    private fun hotspotIp(): String? =
        ipForInterfaces(listOf("ap0", "swlan0", "wlan1", "softap0", "wlan0"))

    private fun ipForInterfaces(preferred: List<String>): String? {
        val byInterface = ipv4ByInterface()
        for (name in preferred) {
            byInterface[name]?.let { return it }
        }
        // Cadangan: interface WiFi/hotspot dengan nama lain (beda merek beda nama).
        for ((name, ip) in byInterface) {
            if (name.startsWith("wlan") || name.startsWith("ap") ||
                name.startsWith("swlan") || name.startsWith("softap")
            ) {
                return ip
            }
        }
        return null
    }

    @Volatile private var cachedLocalIps: Set<String> = emptySet()
    @Volatile private var cachedLocalIpsAtMs = 0L

    private fun localIpv4Addresses(): Set<String> {
        val now = System.currentTimeMillis()
        if (cachedLocalIps.isEmpty() || now - cachedLocalIpsAtMs > 10_000L) {
            cachedLocalIps = ipv4ByInterface().values.toSet()
            cachedLocalIpsAtMs = now
        }
        return cachedLocalIps
    }

    /** Nama interface -> alamat IPv4 pertama yang bukan loopback/link-local. */
    private fun ipv4ByInterface(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                try {
                    if (!iface.isUp || iface.isLoopback) continue
                } catch (e: Exception) {
                    continue
                }
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address &&
                        !address.isLoopbackAddress &&
                        !address.isLinkLocalAddress
                    ) {
                        val host = address.hostAddress
                        if (!host.isNullOrEmpty() && !result.containsKey(iface.name)) {
                            result[iface.name] = host
                        }
                        break
                    }
                }
            }
        } catch (e: Exception) {
            // kembalikan yang sudah terkumpul
        }
        return result
    }

    // ----------------------------------------------------------------- Umum

    /**
     * Ingat perangkat keluarga agar reconnect sekali tap. Disimpan di
     * SharedPreferences (nama + host, terbaru paling atas, maks 10) dan
     * ditampilkan paling atas lewat [onPeers] dengan via
     * "Keluarga (diingat)" — termasuk langsung saat [startUdp], sebelum
     * broadcast pertama terjawab. Bila peer yang sama terdengar lagi lewat
     * UDP, entri live-nya yang dipakai (tanpa duplikat).
     */
    fun rememberPeer(name: String, host: String) {
        val cleanName = name.replace('|', ' ').replace('\n', ' ').trim()
        val cleanHost = host.trim()
        if (cleanName.isEmpty() || cleanHost.isEmpty()) return
        val prefs = context.getSharedPreferences("kirimkilat", Context.MODE_PRIVATE)
        val old = prefs.getString("remembered_peers", "") ?: ""
        val lines = (listOf("$cleanName|$cleanHost") + old.lines().filter {
            it.isNotBlank() && !it.startsWith("$cleanName|") && !it.endsWith("|$cleanHost")
        }).take(10)
        prefs.edit().putString("remembered_peers", lines.joinToString("\n")).apply()
        emitPeers()
    }

    private fun rememberedPeers(): List<Peer> {
        val s = context.getSharedPreferences("kirimkilat", Context.MODE_PRIVATE)
            .getString("remembered_peers", "") ?: ""
        return s.lines().mapNotNull { line ->
            val p = line.split("|")
            if (p.size == 2 && p[0].isNotBlank() && p[1].isNotBlank())
                Peer(p[0], p[1], TRANSFER_PORT, "Keluarga (diingat)") else null
        }
    }

    /** Gabungkan peer ingatan + UDP + WiFi Direct, kirim ke [onPeers]. */
    private fun emitPeers() {
        val liveHosts = udpPeers.values.map { it.host }.toSet()
        // Peer ingatan paling atas, urutan terbaru dulu (sesuai simpanan).
        val remembered = rememberedPeers().filter { it.host !in liveHosts }
        val live = (udpPeers.values + wifiDirectPeers.values)
            .distinctBy { Triple(it.name, it.host, it.via) }
            .sortedWith(compareBy({ it.via }, { it.name.lowercase() }))
        val peers = remembered + live
        mainHandler.post {
            try {
                onPeers?.invoke(peers)
            } catch (e: Exception) {
                // callback UI melempar exception, jangan jatuhkan Discovery
            }
        }
    }

    private fun log(message: String) {
        mainHandler.post {
            try {
                onLog?.invoke(message)
            } catch (e: Exception) {
                // abaikan
            }
        }
    }

    private companion object {
        const val PROTOCOL = "KIRIMKILAT1"
        const val TRANSFER_PORT = 47821
        const val UDP_PORT = 47822
        const val BROADCAST_INTERVAL_MS = 4000L
        const val PEER_EXPIRY_MS = 12000L  // > interval broadcast maks
        const val REDISCOVER_DELAY_MS = 30000L
        const val VIA_WIFI = "WiFi sama"
        const val VIA_WIFI_DIRECT = "WiFi Direct"
    }
}
