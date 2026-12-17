package com.mrunited.kirimkilat

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Pembuat gambar QR code sederhana memakai ZXing core.
 *
 * Contoh: val bmp = QrUtil.bitmap("http://192.168.1.5:47823/")
 * lalu pasang ke ImageView dengan setImageBitmap(bmp).
 */
object QrUtil {

    /**
     * Buat Bitmap QR berisi [text] dengan ukuran [sizePx] x [sizePx] piksel.
     *
     * Jika teks kosong atau gagal di-encode (mis. terlalu panjang untuk QR),
     * dikembalikan bitmap putih kosong seukuran yang diminta, supaya pemanggil
     * tidak crash. Periksa isi teks sendiri bila ingin menampilkan pesan error.
     */
    fun bitmap(text: String, sizePx: Int = 640): Bitmap {
        val size = if (sizePx < 64) 64 else sizePx
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        if (text.isEmpty()) return bmp

        return try {
            val hints = HashMap<EncodeHintType, Any>()
            hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
            hints[EncodeHintType.MARGIN] = 1
            hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.M

            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val rowOffset = y * width
                for (x in 0 until width) {
                    pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            // ZXing mengembalikan matriks tepat seukuran yang diminta.
            if (width == size && height == size) {
                bmp.setPixels(pixels, 0, width, 0, 0, width, height)
                bmp
            } else {
                val scaled = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                scaled.setPixels(pixels, 0, width, 0, 0, width, height)
                Bitmap.createScaledBitmap(scaled, size, size, false)
            }
        } catch (e: Exception) {
            // Teks terlalu panjang / error encode lain: kembalikan putih kosong.
            bmp
        }
    }
}
