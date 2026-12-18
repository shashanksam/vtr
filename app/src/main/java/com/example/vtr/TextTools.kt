package com.example.vtr

import android.graphics.Bitmap

/** Lowercase letters/digits only, used for fuzzy comparison. */
fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var prev = IntArray(b.length + 1) { it }
    var cur = IntArray(b.length + 1)
    for (i in 1..a.length) {
        cur[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
        }
        val t = prev; prev = cur; cur = t
    }
    return prev[b.length]
}

/** True if two OCR'd lines are probably the same line (tolerates small OCR jitter). */
fun similar(a: String, b: String): Boolean {
    val x = norm(a)
    val y = norm(b)
    if (x == y) return true
    val maxLen = maxOf(x.length, y.length)
    if (maxLen == 0) return true
    if (minOf(x.length, y.length) < 0.6 * maxLen) return false
    return 1.0 - levenshtein(x, y).toDouble() / maxLen >= 0.8
}

/**
 * Finds which lines in [cur] are new compared to [prev] (both top-to-bottom).
 * Handles both "message appended" and "chat scrolled up": a suffix of prev must
 * match a prefix of cur. Matching is by ORDER, so a repeated message that really
 * appears again at the bottom is still treated as new.
 */
fun newLines(prev: List<String>, cur: List<String>): List<String> {
    val maxM = minOf(prev.size, cur.size)
    for (m in maxM downTo 1) {
        var misses = 0
        val allowed = m / 5 // tolerate 1 OCR miss per 5 lines
        for (k in 0 until m) {
            if (!similar(prev[prev.size - m + k], cur[k])) {
                misses++
                if (misses > allowed) break
            }
        }
        if (misses <= allowed) return cur.drop(m)
    }
    return cur
}

/** Crops away top/bottom fractions (status bar, input box, controls) and upscales small frames. */
fun cropAndScale(src: Bitmap, topFrac: Float, botFrac: Float): Bitmap {
    val y0 = (src.height * topFrac).toInt().coerceIn(0, src.height - 2)
    val y1 = (src.height * (1f - botFrac)).toInt().coerceIn(y0 + 1, src.height)
    val cropped = Bitmap.createBitmap(src, 0, y0, src.width, y1 - y0)
    val scale = if (cropped.width < 1000) minOf(1000f / cropped.width, 3.5f) else 1f
    if (scale <= 1f) return cropped
    return Bitmap.createScaledBitmap(
        cropped, (cropped.width * scale).toInt(), (cropped.height * scale).toInt(), true
    )
}

/** Tiny grayscale thumbnail used to skip OCR on frames that look unchanged. */
fun signature(bmp: Bitmap): IntArray {
    val w = 24
    val h = 48
    val small = Bitmap.createScaledBitmap(bmp, w, h, true)
    val px = IntArray(w * h)
    small.getPixels(px, 0, w, 0, 0, w, h)
    return IntArray(px.size) {
        val c = px[it]
        (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
    }
}

fun sigDiff(a: IntArray, b: IntArray): Double {
    var sum = 0L
    for (i in a.indices) sum += kotlin.math.abs(a[i] - b[i])
    return sum.toDouble() / a.size
}
