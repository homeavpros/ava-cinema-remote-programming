package com.homeavpros.avacompanion

import android.content.Context
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Builds a vCard for the dealer and renders it as a QR code the customer can scan to save a contact. */
object DealerQr {
    private fun esc(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
        .replace("\n", "\\n").trim()

    /** A vCard string, or "" when there's nothing to share. Phone cameras offer to add it as a contact. */
    fun vcard(ctx: Context): String {
        if (!AppState.hasDealer(ctx)) return ""
        val name = AppState.dealerName(ctx)
        val phone = AppState.dealerPhone(ctx)
        val email = AppState.dealerEmail(ctx)
        var web = AppState.dealerWebsite(ctx)
        if (web.isNotEmpty() && !web.startsWith("http://", true) && !web.startsWith("https://", true)) web = "https://$web"
        val displayName = if (name.isNotEmpty()) name else "Your Installer"
        val sb = StringBuilder("BEGIN:VCARD\r\nVERSION:3.0\r\n")
        sb.append("N:").append(esc(displayName)).append(";;;;\r\n")
        sb.append("FN:").append(esc(displayName)).append("\r\n")
        if (name.isNotEmpty()) sb.append("ORG:").append(esc(name)).append("\r\n")
        if (phone.isNotEmpty()) sb.append("TEL;TYPE=WORK,VOICE:").append(esc(phone)).append("\r\n")
        if (email.isNotEmpty()) sb.append("EMAIL;TYPE=WORK:").append(esc(email)).append("\r\n")
        if (web.isNotEmpty()) sb.append("URL:").append(esc(web)).append("\r\n")
        sb.append("END:VCARD")
        return sb.toString()
    }

    /** Renders [text] as a black-on-white QR bitmap of [size] px, or null on failure. */
    fun bitmap(text: String, size: Int): Bitmap? {
        if (text.isEmpty()) return null
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val w = matrix.width; val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) pixels[row + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(pixels, 0, w, 0, 0, w, h) }
        } catch (_: Exception) { null }
    }
}
