package non.feature.ghheatmap.heatmap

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
    private const val MIN_POPULATION_SHARE = 0.0016f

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
            if (totalPopulation == 0) null else selectTargets(medianCut(histogram, totalPopulation), totalPopulation)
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

    private fun expand5(value: Int): Int = (value shl 3) or (value shr 2)

    private fun pixelAllowed(color: Int): Boolean {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        if (hsv[2] <= 0.05f || hsv[2] >= 0.95f) return false
        return hsv[0] < 10f || hsv[0] > 37f || hsv[1] > 0.82f
    }

    private fun medianCut(histogram: IntArray, totalPopulation: Int): List<Swatch> {
        val buckets = ArrayList<Int>()
        for (bucket in histogram.indices) {
            if (histogram[bucket] > 0) buckets.add(bucket)
        }
        if (buckets.isEmpty()) return emptyList()

        val boxes = ArrayList<ColorBox>()
        boxes.add(ColorBox(buckets, totalPopulation))
        while (boxes.size < MAX_SWATCHES) {
            var splitIndex = -1
            var bestScore = Long.MIN_VALUE
            for (index in boxes.indices) {
                val box = boxes[index]
                if (box.buckets.size <= 1) continue
                val score = box.volume().toLong() * box.population.toLong()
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
            val sorted = box.buckets.sortedWith(compareBy<Int> { channelValue(it, channel) }.thenBy { it })
            val halfPopulation = (box.population + 1) / 2
            var cumulative = 0
            var cut = 0
            while (cut < sorted.lastIndex && cumulative < halfPopulation) {
                cumulative += histogram[sorted[cut]]
                cut++
            }
            cut = cut.coerceIn(1, sorted.lastIndex)
            val left = sorted.subList(0, cut).toMutableList()
            val right = sorted.subList(cut, sorted.size).toMutableList()
            if (left.isEmpty() || right.isEmpty()) {
                boxes.add(box)
                break
            }
            boxes.add(ColorBox(left, left.sumOf { histogram[it] }))
            boxes.add(ColorBox(right, right.sumOf { histogram[it] }))
        }

        return boxes.map { box ->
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
            Swatch(
                Color.rgb(expand5(red5), expand5(green5), expand5(blue5)),
                population,
            )
        }
    }

    private fun selectTargets(swatches: List<Swatch>, totalPopulation: Int): IntArray? {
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
        val selected = ArrayList<Int>(targets.size)

        for (target in targets) {
            var bestIndex = -1
            var bestScore = Float.NEGATIVE_INFINITY
            for (index in swatches.indices) {
                if (index in used) continue
                val saturation = hsl[index][1]
                val lightness = hsl[index][2]
                val populationShare = swatches[index].population.toFloat() / totalPopulation
                if (populationShare < MIN_POPULATION_SHARE) continue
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
                used.add(bestIndex)
                selected.add(liftIfDark(swatches[bestIndex].color))
            }
        }

        if (selected.isEmpty()) {
            val fallback = chooseMain(swatches, totalPopulation) ?: return null
            selected.add(liftIfDark(fallback))
        }
        return selected.toIntArray()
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

    private fun chooseMain(swatches: List<Swatch>, totalPopulation: Int): Int? {
        val hsv = Array(swatches.size) { FloatArray(3) }
        var hasOutsideYellowGreen = false
        for (index in swatches.indices) {
            Color.colorToHSV(swatches[index].color, hsv[index])
            if (hsv[index][1] >= 0.1f && hsv[index][2] >= 0.2f &&
                hsv[index][0] !in 30f..80f) {
                hasOutsideYellowGreen = true
            }
        }
        var best: Swatch? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (index in swatches.indices) {
            val value = hsv[index][2]
            val saturation = hsv[index][1]
            val share = swatches[index].population.toFloat() / totalPopulation
            if (value < 0.2f || saturation < 0.1f || share < MIN_POPULATION_SHARE) continue
            val hue = hsv[index][0]
            val huePenalty = if (hasOutsideYellowGreen && hue in 30f..80f) {
                (1f - abs(55f - hue) / 25f).coerceIn(0f, 1f) * 2f
            } else {
                0f
            }
            val score = saturation * value + share - huePenalty
            if (score > bestScore) {
                bestScore = score
                best = swatches[index]
            }
        }
        return best?.color ?: swatches.maxByOrNull { it.population }?.color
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
            (Color.red(color) + (255 - Color.red(color)) * 0.20f).roundToInt(),
            (Color.green(color) + (255 - Color.green(color)) * 0.20f).roundToInt(),
            (Color.blue(color) + (255 - Color.blue(color)) * 0.20f).roundToInt(),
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
}
