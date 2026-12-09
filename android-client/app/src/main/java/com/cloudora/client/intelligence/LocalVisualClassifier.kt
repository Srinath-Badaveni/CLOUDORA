package com.cloudora.client.intelligence

import android.graphics.Bitmap
import android.graphics.Color
import com.cloudora.client.RemoteEntryDto
import java.util.Locale
import kotlin.math.abs

/**
 * Lightweight on-device visual category heuristic classifier.
 * Zero cloud AI uploads; zero face recognition.
 */
object LocalVisualClassifier {
    fun classifyEntry(entry: RemoteEntryDto, bitmap: Bitmap? = null): List<String> {
        val tags = linkedSetOf<String>()
        val lower = "${entry.name} ${entry.relativePath}".lowercase(Locale.US)

        if (entry.isScreenshot || lower.contains("screenshot") || lower.contains("scr_")) {
            tags.add("screenshots")
        }
        if (entry.mediaKind == "document" || Regex("\\.(pdf|docx?|txt|csv|xlsx?|pptx?)$").containsMatchIn(lower)) {
            tags.add("documents")
        }
        if (entry.width > 0 && entry.height > 0 && entry.width <= 1600) {
            val ratio = entry.height.toDouble() / entry.width.toDouble()
            if (ratio >= 1.95) tags.add("screenshots")
        }

        if (bitmap == null) return tags.toList()

        val scaled = Bitmap.createScaledBitmap(bitmap, 48, 48, true)
        var blueSkyTop = 0
        var warmSunBand = 0
        var greenRatio = 0
        var sandTone = 0
        var brightDoc = 0
        val total = 48 * 48

        for (y in 0 until 48) {
            for (x in 0 until 48) {
                val px = scaled.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val sat = if (maxC == 0) 0.0 else (maxC - minC).toDouble() / maxC.toDouble()

                if (y < 22 && b > r + 25 && b > g + 10) blueSkyTop++
                if (y < 31 && r > 180 && g in 86..184 && b < 130) warmSunBand++
                if (g > r + 15 && g > b + 15 && sat > 0.2) greenRatio++
                if (y > 22 && r > 170 && g > 145 && b < 140 && abs(r - g) < 40) sandTone++
                if (r > 220 && g > 220 && b > 220 && sat < 0.1) brightDoc++
            }
        }
        if (scaled != bitmap) scaled.recycle()

        if (brightDoc > total * 0.55) tags.add("documents")
        if (warmSunBand > total * 0.22) tags.add("sunsets")
        if (blueSkyTop > total * 0.14 && sandTone > total * 0.12) tags.add("beaches")
        if (greenRatio > total * 0.22) tags.add("nature")
        if (blueSkyTop > total * 0.15 && sandTone < total * 0.06 && brightDoc < total * 0.2) tags.add("mountains")
        return tags.toList()
    }
}
