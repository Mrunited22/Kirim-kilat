# KirimKilat

Aplikasi kirim file antar HP tanpa internet, mirip SHAREit tapi bersih:
tanpa iklan, simple, powerful, untuk sendiri dan keluarga.
Android 7 (API 24) ke atas, satu APK untuk semua HP.

## Keunggulan vs SHAREit (target desain)

- **Sambungan maksimal berlapis, otomatis fallback:**
  1. Satu WiFi/LAN yang sama — discovery UDP broadcast agresif (broadcast umum +
     broadcast subnet tiap interface, interval awal cepat) + transfer TCP.
  2. WiFi Direct — discovery berulang otomatis bila gagal.
  3. Hotspot lokal + QR (SSID/password/IP/port) + input kode IP manual.
  Ketiga jalur pencarian jalan bersamaan.
- **Perangkat keluarga diingat** — HP yang pernah tersambung muncul duluan,
  reconnect sekali tap.
- **Kecepatan:** TCP_NODELAY, buffer socket besar, chunk streaming besar,
  transfer paralel multi-stream untuk banyak file, kompresi GZIP hanya untuk
  file yang bisa dikompres (teks/dokumen; video/foto/zip tidak dikompres),
  auto-reconnect + resume bila putus, kecepatan real MB/detik ditampilkan.
- **Lanjut kiriman putus** (resume offset per file), verifikasi SHA-256.
- Folder utuh, banyak file antre, kategori Foto/Video/Musik/Dokumen/Aplikasi.
- Kirim ke laptop / terima dari browser lewat server HTTP lokal + QR URL.
- File masuk rapi ke `Download/KirimKilat/<nama pengirim>/`, riwayat tersimpan.
- Penerima menyetujui dulu sebelum file masuk. Tanpa iklan.

> Jujur: angka kecepatan belum teruji di HP asli. Target desainnya memaksimalkan
> WiFi yang ada (5GHz jauh lebih cepat dari 2.4GHz; HP lama mentok di hardware-nya).
> Sambungan antar HP wajib dites user dengan 2 HP, lalu diperbaiki dari hasil tes.

## Cara pakai keluarga (v2.0 — sesimple SHAREit)

Layar utama cuma dua tombol besar: **KIRIM** dan **TERIMA**.

1. **Kirim:** tap KIRIM → centang file/folder (tekan lama folder untuk
   centang, tap folder untuk masuk) → Kirim Sekarang → tap avatar HP
   penerima yang muncul di radar. Selesai.
2. **Terima:** tap TERIMA → tunggu dengan avatar sendiri besar di tengah →
   kiriman masuk, tap TERIMA besar → Buka File / Lihat Folder.
3. Sambungan (satu WiFi, WiFi Direct, hotspot) jalan otomatis di belakang.
   IP/QR/kode hanya ada di menu kecil "Tidak ketemu? Cara lain".
4. **Laptop:** menu "Cara lain" → lewat laptop (browser).

Izin lokasi diminta Android untuk menemukan HP terdekat (WiFi Direct).
KirimKilat tidak melacak lokasi. Di Android 13+ izinnya "perangkat WiFi terdekat".

## Protokol TCP (port 47821, discovery UDP 47822, HTTP 47823)

Handshake `DataInput/OutputStream.writeUTF`:

1. Pengirim → penerima: `KIRIMKILAT1`, nama perangkat, jumlah file,
   per file: nama, ukuran, relativePath, SHA-256 hex, tanda kompresi.
2. Penerima → pengirim: `ACCEPT` + offset resume per file, atau `REJECT`
   (setelah persetujuan pengguna di layar penerima).
3. Pengirim streaming isi file dari offset (chunk besar, paralel antar-file
   lewat koneksi terpisah bila banyak file; GZIP hanya file yang bisa dikompres).
4. Penerima menulis ke file `.part`, verifikasi SHA-256 file asli,
   lalu rename jadi nama asli. Balasan `DONE` / `BADCHECKSUM`.
5. Putus di tengah: pengirim auto-reconnect (maks 3x) dan lanjut dari offset
   `.part` penerima, tidak ulang dari nol.

Resume `.part` paling andal di path file langsung (Android <10 atau folder
aplikasi); di MediaStore (Android 10+) entri `.part` dicari kembali bila bisa.

## Build APK (GitHub Actions)

APK tidak di-build lokal. Langkah user:

1. Buat repo kosong di GitHub, misalnya `kirimkilat`.
2. Beri akses repo itu ke aplikasi Muse:
   https://github.com/apps/meta-muse-ai/installations/new
3. Asisten push kode (file workflow tidak bisa di-push aplikasi terhubung,
   sama seperti Musepisu/Permata Zamrud).
4. User paste `.github/workflows/build.yml` sendiri lewat
   Actions → "set up a workflow yourself" → Commit.
5. Actions build APK debug, artifact `KirimKilat-apk`, unduh dan instal
   di dua HP untuk tes sambungan.

## Keterbatasan jujur

- Sambungan antar HP belum teruji; tiap merek HP perilaku WiFi Direct-nya beda.
  Jalur hotspot + kode IP adalah cadangan paling bandel.
- iPhone tidak bisa pakai aplikasi ini (hanya terima/unggah lewat browser).
- Mode laptop HTTP tanpa kata sandi: siapa pun di WiFi yang sama bisa
  unduh/unggah selama mode itu menyala. Matikan setelah selesai.
- LocalOnlyHotspot butuh Android 8+; di Android 7 nyalakan hotspot manual
  lalu pakai kode IP.
- Kecepatan tergantung WiFi kedua HP; HP lama tanpa 5GHz akan lebih lambat.

