package com.mrunited.kirimkilat

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Riwayat kirim/terima sederhana, disimpan lokal. */
object History {
    private const val PREF = "kirimkilat"
    private const val KEY = "history"
    private const val MAX = 100

    fun add(context: Context, text: String) {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale("id", "ID")).format(Date())
        val old = prefs.getString(KEY, "") ?: ""
        val lines = (listOf("$stamp  $text") + old.lines().filter { it.isNotBlank() }).take(MAX)
        prefs.edit().putString(KEY, lines.joinToString("\n")).apply()
    }

    fun all(context: Context): String {
        val s = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        return if (s.isBlank()) "Belum ada riwayat." else s
    }

    fun deviceName(context: Context): String {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return prefs.getString("device_name", null) ?: android.os.Build.MODEL ?: "HP Saya"
    }

    fun setLastReceived(context: Context, sender: String, fileRel: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("last_sender", sender).putString("last_file_rel", fileRel).apply()
    }
    fun lastSender(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("last_sender", "") ?: ""
    fun lastFileRel(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("last_file_rel", "") ?: ""

    fun setDeviceName(context: Context, name: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString("device_name", name).apply()
    }
}
