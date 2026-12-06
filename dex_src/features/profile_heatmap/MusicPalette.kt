package non.feature.heatmap.profile

import android.graphics.Bitmap
import android.graphics.Color
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Builds a stable accent palette from the pixels that are actually shown in the cover. */
object MusicPalette {
    private const val MAX_PALETTE_PIXELS = 12_544
    private const val RGB_BUCKETS = 32_768
    private const val MAX_SWATCHES = 16

    private data class Swatch(val color: Int, val population: Int)

    private class ColorBox(
        val buckets: MutableList<Int>,
        val population: Int,
    ) {
        fun channelRange(channel: Int): Int {
            if (buckets.isEmpty()) return 0
            var low = 31
            var high = 0
            for (bucket in buckets) {
                val value = channelValue(bucket, channel)
                if (value < low) low = value
                if (value > high) high = value
            }
            return high - low
        }

        fun volume(): Int {
            if (buckets.isEmpty()) return 0
            val red = channelRange(0)
            val green = channelRange(1)
            val blue = channelRange(2)
            return (red + 1) * (green + 1) * (blue + 1)
        }
    }

    private data class Target(
        val saturationMin: Float,
        val saturationTarget: Float,
        val saturationMax: Float,
        val lightnessMin: Float,
        val lightnessTarget: Float,
        val lightnessMax: Float,
    )

    private val cache = WeakHashMap<Bitmap, IntArray>()

    fun fromBitmap(bitmap: Bitmap?): IntArray? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        synchronized(cache) {
            cache[bitmap]?.let { return it.copyOf() }
        }

        val pixelsArea = bitmap.width.toLong() * bitmap.height.toLong()
        val scaled: Bitmap
        val ownsScaled: Boolean
        if (pixelsArea > MAX_PALETTE_PIXELS) {
            val scale = sqrt(MAX_PALETTE_PIXELS.toDouble() / pixelsArea)
            val width = ceil(bitmap.width * scale).toInt().coerceAtLeast(1)
            val height = ceil(bitmap.height * scale).toInt().coerceAtLeast(1)
            scaled = Bitmap.createScaledBitmap(bitmap, width, height, false)
            ownsScaled = scaled !== bitmap
        } else {
            scaled = bitmap
            ownsScaled = false
        }

        val result = try {
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            val histogram = IntArray(RGB_BUCKETS)
            var totalPopulation = 0
            for (pixel in pixels) {
                if (Color.alpha(pixel) < 128) continue
                val bucket = rgbBucket(pixel)
                val color = bucketColor(bucket)
                if (!pixelAllowed(color)) continue
                histogram[bucket]++
                totalPopulation++
            }
            if (totalPopulation == 0) null else selectTargets(medianCut(histogram, totalPopulation))
        } catch (_: Throwable) {
            null
        } finally {
            if (ownsScaled && !scaled.isRecycled) scaled.recycle()
        }

        if (result == null || result.isEmpty()) return null
        synchronized(cache) { cache[bitmap] = result.copyOf() }
        return result
    }

    private fun rgbBucket(color: Int): Int {
        return (((Color.red(color) shr 3) shl 10) or
            ((Color.green(color) shr 3) shl 5) or
            (Color.blue(color) shr 3))
    }

    private fun bucketColor(bucket: Int): Int {
        return Color.rgb(
            expand5((bucket shr 10) and 31),
            expand5((bucket shr 5) and 31),
            expand5(bucket and 31),
        )
    }

    private fun expand5(value: Int): Int = value shl 3

    private fun pixelAllowed(color: Int): Boolean {
        val hsl = rgbToHsl(color)
        if (hsl[2] <= 0.05f || hsl[2] >= 0.95f) return false
        return hsl[0] < 10f || hsl[0] > 37f || hsl[1] > 0.82f
    }

    private fun medianCut(histogram: IntArray, totalPopulation: Int): List<Swatch> {
        val buckets = ArrayList<Int>()
        for (bucket in histogram.indices) {
            if (histogram[bucket] > 0) buckets.add(bucket)
        }
        if (buckets.isEmpty()) return emptyList()
        if (buckets.size <= MAX_SWATCHES) {
            return buckets.map { bucket -> Swatch(bucketColor(bucket), histogram[bucket]) }
        }

        val boxes = ArrayList<ColorBox>()
        boxes.add(ColorBox(buckets, totalPopulation))
        while (boxes.size < MAX_SWATCHES) {
            var splitIndex = -1
            var bestScore = Long.MIN_VALUE
            for (index in boxes.indices) {
                val box = boxes[index]
                if (box.buckets.size <= 1) continue
                val score = box.volume().toLong()
                if (score > bestScore) {
                    bestScore = score
                    splitIndex = index
                }
            }
            if (splitIndex < 0) break

            val box = boxes.removeAt(splitIndex)
            val channel = when {
                box.channelRange(0) >= box.channelRange(1) && box.channelRange(0) >= box.channelRange(2) -> 0
                box.channelRange(1) >= box.channelRange(2) -> 1
                else -> 2
            }
            val sorted = box.buckets.sortedBy { sortKey(it, channel) }
            val halfPopulation = box.population / 2
            var cumulative = 0
            var cut = sorted.lastIndex - 1
            for (position in sorted.indices) {
                cumulative += histogram[sorted[position]]
                if (cumulative >= halfPopulation) {
                    cut = position.coerceAtMost(sorted.lastIndex - 1)
                    break
                }
            }
            cut = cut.coerceIn(0, sorted.lastIndex - 1)
            val left = sorted.subList(0, cut + 1).toMutableList()
            val right = sorted.subList(cut + 1, sorted.size).toMutableList()
            if (left.isEmpty() || right.isEmpty()) {
                boxes.add(box)
                break
            }
            boxes.add(ColorBox(left, left.sumOf { histogram[it] }))
            boxes.add(ColorBox(right, right.sumOf { histogram[it] }))
        }

        return boxes.mapNotNull { box ->
            var red = 0L
            var green = 0L
            var blue = 0L
            var population = 0
            for (bucket in box.buckets) {
                val count = histogram[bucket]
                red += ((bucket shr 10) and 31) * count.toLong()
                green += ((bucket shr 5) and 31) * count.toLong()
                blue += (bucket and 31) * count.toLong()
                population += count
            }
            val red5 = (red.toFloat() / population).roundToInt().coerceIn(0, 31)
            val green5 = (green.toFloat() / population).roundToInt().coerceIn(0, 31)
            val blue5 = (blue.toFloat() / population).roundToInt().coerceIn(0, 31)
            val color = Color.rgb(expand5(red5), expand5(green5), expand5(blue5))
            color.takeIf { pixelAllowed(it) }?.let { Swatch(it, population) }
        }
    }

    private fun selectTargets(swatches: List<Swatch>): IntArray? {
        if (swatches.isEmpty()) return null
        val targets = arrayOf(
            Target(0.35f, 1.0f, 1.0f, 0.55f, 0.74f, 1.0f),
            Target(0.35f, 1.0f, 1.0f, 0.30f, 0.50f, 0.70f),
            Target(0.35f, 1.0f, 1.0f, 0.00f, 0.26f, 0.45f),
            Target(0.00f, 0.30f, 0.40f, 0.55f, 0.74f, 1.0f),
            Target(0.00f, 0.30f, 0.40f, 0.30f, 0.50f, 0.70f),
            Target(0.00f, 0.30f, 0.40f, 0.00f, 0.26f, 0.45f),
        )
        val hsl = swatches.map { rgbToHsl(it.color) }
        val dominantPopulation = swatches.maxOf { it.population }.coerceAtLeast(1)
        val used = HashSet<Int>()
        val selectedByTarget = arrayOfNulls<Swatch>(targets.size)

        for ((targetIndex, target) in targets.withIndex()) {
            var bestIndex = -1
            var bestScore = Float.NEGATIVE_INFINITY
            for (index in swatches.indices) {
                if (swatches[index].color in used) continue
                val saturation = hsl[index][1]
                val lightness = hsl[index][2]
                if (saturation !in target.saturationMin..target.saturationMax) continue
                if (lightness !in target.lightnessMin..target.lightnessMax) continue
                val score = scoreSwatch(
                    saturation,
                    lightness,
                    target,
                    swatches[index].population,
                    dominantPopulation,
                )
                if (score > bestScore) {
                    bestScore = score
                    bestIndex = index
                }
            }
            if (bestIndex >= 0) {
                used.add(swatches[bestIndex].color)
                selectedByTarget[targetIndex] = swatches[bestIndex]
            }
        }

        val selected = selectedByTarget.filterNotNull()
        if (selected.isEmpty()) return intArrayOf(liftIfDark(Color.BLACK))

        val accentOrder = intArrayOf(1, 0, 2, 4, 3, 5)
        val accentCandidates = ArrayList<Swatch>(selected.size)
        for (targetIndex in accentOrder) {
            val swatch = selectedByTarget.getOrNull(targetIndex)
            if (swatch != null) {
                accentCandidates.add(swatch)
            }
        }
        val accent = chooseAccent(accentCandidates)
        val output = ArrayList<Int>(selected.size)
        if (accent == null) {
            output.add(liftIfDark(Color.BLACK))
        } else {
            output.add(liftIfDark(accent.color))
        }
        for (swatch in selected) {
            if (swatch != accent) output.add(liftIfDark(swatch.color))
        }
        return output.toIntArray()
    }

    private fun scoreSwatch(
        saturation: Float,
        lightness: Float,
        target: Target,
        population: Int,
        dominantPopulation: Int,
    ): Float {
        return (1f - abs(saturation - target.saturationTarget)) * 0.24f +
            (1f - abs(lightness - target.lightnessTarget)) * 0.52f +
            (population.toFloat() / dominantPopulation) * 0.24f
    }

    private fun chooseAccent(swatches: List<Swatch>): Swatch? {
        if (swatches.isEmpty()) return null
        val totalPopulation = swatches.sumOf { it.population }.coerceAtLeast(1)
        var best: Swatch? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (swatch in swatches) {
            val hsv = FloatArray(3)
            Color.colorToHSV(swatch.color, hsv)
            val saturation = hsv[1]
            val value = hsv[2]
            if (saturation < 0.1f || value < 0.2f) continue
            val share = swatch.population.toFloat() / totalPopulation
            val huePenalty = if (hsv[0] in 30f..80f) 1f else 0f
            val score = saturation * value + share - huePenalty
            if (score > bestScore) {
                bestScore = score
                best = swatch
            }
        }
        return best
    }

    private fun liftIfDark(color: Int): Int {
        fun linear(channel: Int): Float {
            val value = channel / 255f
            return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
        }

        val luminance = 0.2126f * linear(Color.red(color)) +
            0.7152f * linear(Color.green(color)) +
            0.0722f * linear(Color.blue(color))
        if (luminance >= 0.12f) return color
        return Color.rgb(
            (Color.red(color) + (255 - Color.red(color)) * 0.20f).toInt(),
            (Color.green(color) + (255 - Color.green(color)) * 0.20f).toInt(),
            (Color.blue(color) + (255 - Color.blue(color)) * 0.20f).toInt(),
        )
    }

    private fun rgbToHsl(color: Int): FloatArray {
        val red = Color.red(color) / 255f
        val green = Color.green(color) / 255f
        val blue = Color.blue(color) / 255f
        val max = maxOf(red, green, blue)
        val min = minOf(red, green, blue)
        val lightness = (max + min) / 2f
        val delta = max - min
        if (delta == 0f) return floatArrayOf(0f, 0f, lightness)
        val saturation = delta / (1f - abs(2f * lightness - 1f))
        val hue = when (max) {
            red -> ((green - blue) / delta + if (green < blue) 6f else 0f) * 60f
            green -> ((blue - red) / delta + 2f) * 60f
            else -> ((red - green) / delta + 4f) * 60f
        }
        return floatArrayOf(hue, saturation, lightness)
    }

    private fun channelValue(bucket: Int, channel: Int): Int {
        return when (channel) {
            0 -> (bucket shr 10) and 31
            1 -> (bucket shr 5) and 31
            else -> bucket and 31
        }
    }

    private fun sortKey(bucket: Int, channel: Int): Int {
        val red = (bucket shr 10) and 31
        val green = (bucket shr 5) and 31
        val blue = bucket and 31
        return when (channel) {
            0 -> bucket
            1 -> (green shl 10) or (red shl 5) or blue
            else -> (blue shl 10) or (green shl 5) or red
        }
    }
}
