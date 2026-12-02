package com.freedm.app

import android.net.Uri

fun fmtBytes(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = -1
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return String.format("%.1f %s", v, units[i])
}

fun fmtSpeed(bps: Long) = fmtBytes(bps) + "/s"

fun sanitize(name: String) = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()

fun guessName(url: String): String {
    val seg = Uri.decode(Uri.parse(url).lastPathSegment ?: "").substringAfterLast('/')
    val clean = sanitize(seg)
    return if (clean.isBlank()) "download_${System.currentTimeMillis()}" else clean
}

fun nameFromDisposition(header: String?): String? {
    if (header == null) return null
    val m = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(header)
    return m?.groupValues?.get(1)?.let { sanitize(Uri.decode(it)) }?.takeIf { it.isNotBlank() }
}
