package com.geostamp.camera.extras.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/** An ARGB_8888 image held as packed ints, row by row. Plain JVM so it can be tested off-device. */
class Rgb(val width: Int, val height: Int, val pixels: IntArray = IntArray(width * height)) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height)
    }

    operator fun get(x: Int, y: Int): Int = pixels[y * width + x]
}

/** A single-channel float image. */
class Gray(val width: Int, val height: Int, val data: FloatArray = FloatArray(width * height)) {
    operator fun get(x: Int, y: Int): Float = data[y * width + x]
}

/** Integer pixel shift that moves image B onto image A: B's pixel (x, y) lies at A's (x + dx, y + dy). */
data class Shift(val dx: Int, val dy: Int, val score: Float)

internal fun luma(argb: Int): Float {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
}

internal fun argb(r: Int, g: Int, b: Int): Int =
    (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

/** Luma image scaled (area-averaged) so its longer side is at most [maxSide]. */
fun Rgb.toGray(maxSide: Int = Int.MAX_VALUE): Gray {
    val scale = max(1, ((max(width, height) + maxSide - 1) / maxSide))
    val w = max(1, width / scale)
    val h = max(1, height / scale)
    val out = Gray(w, h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            var sum = 0f
            for (yy in 0 until scale) {
                val row = (y * scale + yy) * width
                for (xx in 0 until scale) sum += luma(pixels[row + x * scale + xx])
            }
            out.data[y * w + x] = sum / (scale * scale)
        }
    }
    return out
}

/** Box blur with radius [r] (separable, edge-clamped). */
fun Gray.boxBlur(r: Int): Gray {
    if (r <= 0) return Gray(width, height, data.copyOf())
    val tmp = FloatArray(data.size)
    val out = FloatArray(data.size)
    val win = 2 * r + 1
    for (y in 0 until height) {
        val row = y * width
        var sum = 0f
        for (i in -r..r) sum += data[row + i.coerceIn(0, width - 1)]
        for (x in 0 until width) {
            tmp[row + x] = sum / win
            sum += data[row + (x + r + 1).coerceAtMost(width - 1)] - data[row + (x - r).coerceAtLeast(0)]
        }
    }
    for (x in 0 until width) {
        var sum = 0f
        for (i in -r..r) sum += tmp[i.coerceIn(0, height - 1) * width + x]
        for (y in 0 until height) {
            out[y * width + x] = sum / win
            sum += tmp[(y + r + 1).coerceAtMost(height - 1) * width + x] - tmp[(y - r).coerceAtLeast(0) * width + x]
        }
    }
    return Gray(width, height, out)
}

// ---------------------------------------------------------------------------------------------
// Alignment: phase correlation, then the candidate shifts are checked by normalised correlation.
// ---------------------------------------------------------------------------------------------

private fun fft1d(re: FloatArray, im: FloatArray, inverse: Boolean) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j xor bit
        if (i < j) {
            var t = re[i]; re[i] = re[j]; re[j] = t
            t = im[i]; im[i] = im[j]; im[j] = t
        }
    }
    var len = 2
    while (len <= n) {
        val ang = 2 * PI / len * (if (inverse) 1 else -1)
        val wr = cos(ang).toFloat()
        val wi = kotlin.math.sin(ang).toFloat()
        var i = 0
        while (i < n) {
            var cr = 1f
            var ci = 0f
            for (k in 0 until len / 2) {
                val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                re[i + k + len / 2] = re[i + k] - ar
                im[i + k + len / 2] = im[i + k] - ai
                re[i + k] += ar
                im[i + k] += ai
                val ncr = cr * wr - ci * wi
                ci = cr * wi + ci * wr
                cr = ncr
            }
            i += len
        }
        len = len shl 1
    }
    if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
}

private fun fft2d(re: Array<FloatArray>, im: Array<FloatArray>, inverse: Boolean) {
    val n = re.size
    for (y in 0 until n) fft1d(re[y], im[y], inverse)
    val cr = FloatArray(n)
    val ci = FloatArray(n)
    for (x in 0 until n) {
        for (y in 0 until n) { cr[y] = re[y][x]; ci[y] = im[y][x] }
        fft1d(cr, ci, inverse)
        for (y in 0 until n) { re[y][x] = cr[y]; im[y][x] = ci[y] }
    }
}

private fun windowed(g: Gray, n: Int): Array<FloatArray> {
    val out = Array(n) { FloatArray(n) }
    var mean = 0f
    for (v in g.data) mean += v
    mean /= g.data.size
    for (y in 0 until min(n, g.height)) {
        val wy = 0.5f - 0.5f * cos(2 * PI * y / (g.height - 1).coerceAtLeast(1)).toFloat()
        for (x in 0 until min(n, g.width)) {
            val wx = 0.5f - 0.5f * cos(2 * PI * x / (g.width - 1).coerceAtLeast(1)).toFloat()
            out[y][x] = (g[x, y] - mean) * wx * wy
        }
    }
    return out
}

/** Normalised cross-correlation of [a] and [b] where B is placed at ([dx], [dy]); overlap fraction too. */
internal fun ncc(a: Gray, b: Gray, dx: Int, dy: Int, minSide: Int = 8): Pair<Float, Float> {
    val x0 = max(0, dx)
    val y0 = max(0, dy)
    val x1 = min(a.width, b.width + dx)
    val y1 = min(a.height, b.height + dy)
    if (x1 - x0 < minSide || y1 - y0 < minSide) return -1f to 0f
    var sa = 0.0; var sb = 0.0; var saa = 0.0; var sbb = 0.0; var sab = 0.0
    var n = 0
    val step = max(1, ((x1 - x0) * (y1 - y0) / 40_000))
    var i = 0
    for (y in y0 until y1) for (x in x0 until x1) {
        if (i++ % step != 0) continue
        val va = a[x, y].toDouble()
        val vb = b[x - dx, y - dy].toDouble()
        sa += va; sb += vb; saa += va * va; sbb += vb * vb; sab += va * vb; n++
    }
    val cov = sab / n - (sa / n) * (sb / n)
    val va = saa / n - (sa / n) * (sa / n)
    val vb = sbb / n - (sb / n) * (sb / n)
    val overlap = ((x1 - x0).toFloat() * (y1 - y0)) / (min(a.width, b.width).toFloat() * min(a.height, b.height))
    if (va <= 1e-9 || vb <= 1e-9) return -1f to overlap
    return (cov / sqrt(va * vb)).toFloat() to overlap
}

/**
 * Finds the translation that best lays [b] on [a] (both small luma images, sides <= [n], n a
 * power of two). Phase correlation gives candidate peaks; each peak's wrapped variants are
 * scored by normalised correlation over at least [minOverlap] of the frame.
 */
fun findShift(a: Gray, b: Gray, n: Int = 256, minOverlap: Float = 0.1f): Shift {
    require(n and (n - 1) == 0)
    val ar = windowed(a, n); val ai = Array(n) { FloatArray(n) }
    val br = windowed(b, n); val bi = Array(n) { FloatArray(n) }
    fft2d(ar, ai, false)
    fft2d(br, bi, false)
    // Cross-power spectrum A * conj(B), normalised.
    for (y in 0 until n) for (x in 0 until n) {
        val re = ar[y][x] * br[y][x] + ai[y][x] * bi[y][x]
        val im = ai[y][x] * br[y][x] - ar[y][x] * bi[y][x]
        val mag = sqrt(re * re + im * im) + 1e-9f
        ar[y][x] = re / mag
        ai[y][x] = im / mag
    }
    fft2d(ar, ai, true)
    // Top peaks.
    val peaks = ArrayList<Triple<Int, Int, Float>>()
    for (y in 0 until n) for (x in 0 until n) {
        val v = ar[y][x]
        if (peaks.size < 6 || v > peaks.last().third) {
            peaks.add(Triple(x, y, v))
            peaks.sortByDescending { it.third }
            if (peaks.size > 6) peaks.removeAt(peaks.lastIndex)
        }
    }
    var best = Shift(0, 0, -1f)
    fun consider(dx: Int, dy: Int) {
        if (abs(dx) >= a.width || abs(dy) >= a.height) return
        val (score, overlap) = ncc(a, b, dx, dy)
        if (overlap < minOverlap) return
        if (score > best.score) best = Shift(dx, dy, score)
    }
    for ((px, py, _) in peaks) {
        for (dx in intArrayOf(px, px - n)) for (dy in intArrayOf(py, py - n)) consider(dx, dy)
    }
    // The window used for phase correlation fades out frame edges, where a small overlap
    // lies, so also search every shift on a coarse copy and refine around the best one.
    val coarse = coarseShift(a, b, minOverlap)
    if (coarse != null) {
        val (cx, cy, f) = coarse
        for (ry in -f..f) for (rx in -f..f) consider(cx * f + rx, cy * f + ry)
    }
    // Refine by a small local search.
    var improved = true
    while (improved && best.score > -1f) {
        improved = false
        for ((sx, sy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
            val (s, o) = ncc(a, b, best.dx + sx, best.dy + sy)
            if (o >= minOverlap && s > best.score + 1e-4f) {
                best = Shift(best.dx + sx, best.dy + sy, s)
                improved = true
            }
        }
    }
    return best
}

/** Exhaustive normalised-correlation search on copies at most 64 px across; returns (dx, dy, factor). */
private fun coarseShift(a: Gray, b: Gray, minOverlap: Float): Triple<Int, Int, Int>? {
    val f = max(1, (max(a.width, a.height) + 63) / 64)
    if (f == 1) return null
    val sa = a.shrink(f)
    val sb = b.shrink(f)
    var bx = 0; var by = 0; var bs = -2f
    for (dy in -(sa.height - 4) until sa.height - 3) for (dx in -(sa.width - 4) until sa.width - 3) {
        val (s, o) = ncc(sa, sb, dx, dy, minSide = 4)
        if (o >= minOverlap && s > bs) { bs = s; bx = dx; by = dy }
    }
    return if (bs > -2f) Triple(bx, by, f) else null
}

private fun Gray.shrink(f: Int): Gray {
    val w = max(1, width / f)
    val h = max(1, height / f)
    val out = Gray(w, h)
    for (y in 0 until h) for (x in 0 until w) {
        var sum = 0f
        for (yy in 0 until f) for (xx in 0 until f) sum += this[x * f + xx, y * f + yy]
        out.data[y * w + x] = sum / (f * f)
    }
    return out
}

// ---------------------------------------------------------------------------------------------
// Sampling helpers
// ---------------------------------------------------------------------------------------------

/** Bilinear sample of [img] at (x, y); returns 0 (transparent) outside. */
internal fun sampleBilinear(img: Rgb, x: Float, y: Float): Int {
    if (x < 0f || y < 0f || x > img.width - 1 || y > img.height - 1) return 0
    val x0 = x.toInt()
    val y0 = y.toInt()
    val x1 = min(x0 + 1, img.width - 1)
    val y1 = min(y0 + 1, img.height - 1)
    val fx = x - x0
    val fy = y - y0
    val p00 = img[x0, y0]; val p10 = img[x1, y0]; val p01 = img[x0, y1]; val p11 = img[x1, y1]
    fun ch(shift: Int): Int {
        val c00 = (p00 shr shift) and 0xFF; val c10 = (p10 shr shift) and 0xFF
        val c01 = (p01 shr shift) and 0xFF; val c11 = (p11 shr shift) and 0xFF
        val top = c00 + (c10 - c00) * fx
        val bottom = c01 + (c11 - c01) * fx
        return (top + (bottom - top) * fy).roundToInt()
    }
    return argb(ch(16), ch(8), ch(0))
}

/** Area-average downscale so the longer side is at most [maxSide]; returns this when smaller. */
fun Rgb.downscaled(maxSide: Int): Rgb {
    if (max(width, height) <= maxSide) return this
    val s = maxSide.toFloat() / max(width, height)
    val w = max(1, (width * s).roundToInt())
    val h = max(1, (height * s).roundToInt())
    val out = Rgb(w, h)
    for (y in 0 until h) {
        val sy0 = (y / s).toInt(); val sy1 = min(height, max(sy0 + 1, ((y + 1) / s).toInt()))
        for (x in 0 until w) {
            val sx0 = (x / s).toInt(); val sx1 = min(width, max(sx0 + 1, ((x + 1) / s).toInt()))
            var r = 0; var g = 0; var b = 0; var n = 0
            for (yy in sy0 until sy1) for (xx in sx0 until sx1) {
                val p = pixels[yy * width + xx]
                r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
            }
            out.pixels[y * w + x] = argb(r / n, g / n, b / n)
        }
    }
    return out
}

// ---------------------------------------------------------------------------------------------
// Focus stacking
// ---------------------------------------------------------------------------------------------

/**
 * Merges photos of one scene focused at different distances: every pixel comes from the photo
 * that is sharpest there. Photos are aligned to the first by translation (hand-held drift).
 * Sharpness is the local average of the Laplacian's magnitude, so the choice changes smoothly.
 * Photos are loaded one at a time by [load] (index 0 until [count]) so only one is held besides
 * the result; all must be the same size. [progress] gets 0..1.
 */
fun focusStack(count: Int, load: (Int) -> Rgb, progress: (Float) -> Unit = {}): Rgb {
    require(count > 0)
    val first = load(0)
    val w = first.width
    val h = first.height
    val result = first.pixels.copyOf()
    val bestSharpness = FloatArray(w * h) { -1f }
    val refSmall = first.toGray(256)
    val scale = w.toFloat() / refSmall.width
    val radius = max(2, max(w, h) / 300)

    for (index in 0 until count) {
        val frame = if (index == 0) first else load(index)
        if (frame.width != w || frame.height != h) throw SizeMismatchException(index)
        val shift = if (index == 0) Shift(0, 0, 1f) else findShift(refSmall, frame.toGray(256), minOverlap = 0.5f)
        val dx = (shift.dx * scale).roundToInt()
        val dy = (shift.dy * scale).roundToInt()
        val sharp = laplacianMagnitude(frame).boxBlur(radius)
        for (y in 0 until h) {
            val sy = y - dy
            if (sy !in 0 until h) continue
            for (x in 0 until w) {
                val sx = x - dx
                if (sx !in 0 until w) continue
                val s = sharp.data[sy * w + sx]
                val i = y * w + x
                if (s > bestSharpness[i]) {
                    bestSharpness[i] = s
                    result[i] = frame.pixels[sy * w + sx]
                }
            }
        }
        progress((index + 1f) / count)
    }
    return Rgb(w, h, result)
}

/** Convenience overload for photos already in memory. */
fun focusStack(frames: List<Rgb>, progress: (Float) -> Unit = {}): Rgb =
    focusStack(frames.size, { frames[it] }, progress)

/** Thrown when photo [photoIndex] isn't the same size as the first. */
class SizeMismatchException(val photoIndex: Int) : Exception("size mismatch at $photoIndex")

private fun laplacianMagnitude(img: Rgb): Gray {
    val w = img.width
    val h = img.height
    val l = FloatArray(w * h)
    for (i in l.indices) l[i] = luma(img.pixels[i])
    val out = Gray(w, h)
    for (y in 1 until h - 1) {
        val row = y * w
        for (x in 1 until w - 1) {
            val c = l[row + x]
            out.data[row + x] = abs(4 * c - l[row + x - 1] - l[row + x + 1] - l[row - w + x] - l[row + w + x])
        }
    }
    return out
}

// ---------------------------------------------------------------------------------------------
// Panorama
// ---------------------------------------------------------------------------------------------

/**
 * Projects [img] onto a cylinder of radius [focalPx] (pixels), so a pan by rotation becomes a
 * plain sideways shift. Pixels outside the source are transparent (0).
 */
fun cylindrical(img: Rgb, focalPx: Float): Rgb {
    val w = img.width
    val h = img.height
    val cx = (w - 1) / 2f
    val cy = (h - 1) / 2f
    val out = Rgb(w, h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            val theta = (x - cx) / focalPx
            if (abs(theta) >= PI / 2 - 0.01) continue
            val hh = (y - cy) / focalPx
            val sx = focalPx * tan(theta) + cx
            val sy = hh * focalPx / cos(theta) + cy
            out.pixels[y * w + x] = sampleBilinear(img, sx.toFloat(), sy.toFloat())
        }
    }
    return out
}

/** Thrown when photos can't be joined. [photoIndex] is the second photo of a pair that didn't match. */
class StitchException(val reason: Reason, val photoIndex: Int = -1) : Exception(reason.name) {
    enum class Reason { NO_OVERLAP, TOO_LARGE }
}

/**
 * Stitches photos taken while turning on the spot, in order (left to right or right to left,
 * or top to bottom), into one panorama. Each photo is projected onto a cylinder of focal length
 * [focalPx] (pixels at the photos' size), neighbours are aligned by translation and blended
 * with a linear feather across their overlap. The result is cropped to the band every photo
 * covers. [maxPixels] caps the output size.
 */
fun stitchPanorama(
    frames: List<Rgb>,
    focalPx: Float,
    maxPixels: Int = 40_000_000,
    progress: (Float) -> Unit = {},
): Rgb {
    require(frames.size >= 2)
    val warped = frames.mapIndexed { i, f ->
        cylindrical(f, focalPx).also { progress(0.4f * (i + 1) / frames.size) }
    }
    val small = warped.map { it.toGray(256) }
    val scale = warped[0].width.toFloat() / small[0].width
    // Offsets of each frame's top-left corner in the panorama.
    val ox = IntArray(frames.size)
    val oy = IntArray(frames.size)
    for (i in 1 until frames.size) {
        val s = findShift(small[i - 1], small[i], minOverlap = 0.08f)
        if (s.score < 0.3f) {
            throw StitchException(StitchException.Reason.NO_OVERLAP, i)
        }
        ox[i] = ox[i - 1] + (s.dx * scale).roundToInt()
        oy[i] = oy[i - 1] + (s.dy * scale).roundToInt()
        progress(0.4f + 0.2f * i / (frames.size - 1))
    }
    val minX = ox.indices.minOf { ox[it] }
    val minY = oy.indices.minOf { oy[it] }
    val maxX = ox.indices.maxOf { ox[it] + warped[it].width }
    val maxY = oy.indices.maxOf { oy[it] + warped[it].height }
    val cw = maxX - minX
    val ch = maxY - minY
    if (cw.toLong() * ch > maxPixels) {
        throw StitchException(StitchException.Reason.TOO_LARGE)
    }
    val canvas = Rgb(cw, ch)
    val weight = FloatArray(cw * ch)
    warped.forEachIndexed { i, img ->
        val baseX = ox[i] - minX
        val baseY = oy[i] - minY
        for (y in 0 until img.height) {
            val cy = baseY + y
            for (x in 0 until img.width) {
                val p = img.pixels[y * img.width + x]
                if (p == 0) continue
                // Weight falls off toward the frame's edges, so seams fade across the overlap.
                val wx = min(x + 1, img.width - x).toFloat() / img.width
                val wy = min(y + 1, img.height - y).toFloat() / img.height
                val wNew = min(wx, wy)
                val ci = cy * cw + baseX + x
                val wOld = weight[ci]
                if (wOld <= 0f) {
                    canvas.pixels[ci] = p
                    weight[ci] = wNew
                } else {
                    val t = wNew / (wOld + wNew)
                    val q = canvas.pixels[ci]
                    canvas.pixels[ci] = argb(
                        (((q shr 16) and 0xFF) * (1 - t) + ((p shr 16) and 0xFF) * t).roundToInt(),
                        (((q shr 8) and 0xFF) * (1 - t) + ((p shr 8) and 0xFF) * t).roundToInt(),
                        ((q and 0xFF) * (1 - t) + (p and 0xFF) * t).roundToInt(),
                    )
                    weight[ci] = max(wOld, wNew)
                }
            }
        }
        progress(0.6f + 0.35f * (i + 1) / warped.size)
    }
    return cropToCovered(canvas)
}

/** Crops [img] to the largest band of rows and columns with no transparent pixels near edges. */
internal fun cropToCovered(img: Rgb): Rgb {
    val w = img.width
    val h = img.height
    fun rowFull(y: Int): Float { var n = 0; for (x in 0 until w) if (img.pixels[y * w + x] != 0) n++; return n.toFloat() / w }
    var top = 0
    var bottom = h - 1
    while (top < bottom && rowFull(top) < 0.995f) top++
    while (bottom > top && rowFull(bottom) < 0.995f) bottom--
    fun colFull(x: Int): Boolean { for (y in top..bottom) if (img.pixels[y * w + x] == 0) return false; return true }
    var left = 0
    var right = w - 1
    while (left < right && !colFull(left)) left++
    while (right > left && !colFull(right)) right--
    if (bottom - top < 8 || right - left < 8) return img
    val out = Rgb(right - left + 1, bottom - top + 1)
    for (y in top..bottom) {
        System.arraycopy(img.pixels, y * w + left, out.pixels, (y - top) * out.width, out.width)
    }
    // Any pixel still empty inside the crop becomes black rather than transparent.
    for (i in out.pixels.indices) if (out.pixels[i] == 0) out.pixels[i] = argb(0, 0, 0)
    return out
}

/** Focal length in pixels for a photo [width] x [height] from its 35 mm-equivalent focal length. */
fun focalPxFrom35mm(focal35mm: Float, width: Int, height: Int): Float {
    val diagonalPx = sqrt(width.toFloat() * width + height.toFloat() * height)
    return focal35mm * diagonalPx / 43.27f
}

/** Angle of view across the width for a given focal length in pixels, in degrees. */
fun horizontalFovDegrees(focalPx: Float, width: Int): Float =
    (2 * atan(width / (2.0 * focalPx)) * 180 / PI).toFloat()

// ---------------------------------------------------------------------------------------------
// DRO (dynamic range optimisation) for finished photos
// ---------------------------------------------------------------------------------------------

/**
 * Lifts shadows and holds back highlights by local tone mapping: each pixel's brightness is
 * pulled toward mid-grey relative to a heavily blurred copy of the image (the local "base"
 * level), keeping local contrast and colour. [strength] 0..1.
 */
fun dynamicRangeOptimise(img: Rgb, strength: Float, progress: (Float) -> Unit = {}): Rgb {
    val k = strength.coerceIn(0f, 1f) * 0.6f
    if (k <= 0f) return img
    val w = img.width
    val h = img.height
    // Log luminance of a small copy, blurred to get the local base level.
    val small = img.toGray(256)
    val logSmall = Gray(small.width, small.height, FloatArray(small.data.size) { ln(srgbToLinear(small.data[it]) + 1e-4f) })
    val base = logSmall.boxBlur(max(2, small.width / 16)).boxBlur(max(2, small.width / 16))
    progress(0.2f)
    val target = ln(0.18f)
    val out = Rgb(w, h)
    val sx = (small.width - 1).toFloat() / max(1, w - 1)
    val sy = (small.height - 1).toFloat() / max(1, h - 1)
    for (y in 0 until h) {
        val fy = y * sy
        val y0 = fy.toInt(); val y1 = min(y0 + 1, small.height - 1); val ty = fy - y0
        for (x in 0 until w) {
            val fx = x * sx
            val x0 = fx.toInt(); val x1 = min(x0 + 1, small.width - 1); val tx = fx - x0
            val b = (base[x0, y0] * (1 - tx) + base[x1, y0] * tx) * (1 - ty) +
                (base[x0, y1] * (1 - tx) + base[x1, y1] * tx) * ty
            // Gain in linear light: move the local base toward mid-grey.
            val gain = exp(k * (target - b)).coerceIn(0.5f, 4f)
            val p = img.pixels[y * w + x]
            val r = linearToSrgb(srgbToLinear(((p shr 16) and 0xFF) / 255f) * gain)
            val g = linearToSrgb(srgbToLinear(((p shr 8) and 0xFF) / 255f) * gain)
            val bl = linearToSrgb(srgbToLinear((p and 0xFF) / 255f) * gain)
            out.pixels[y * w + x] = argb((r * 255).roundToInt(), (g * 255).roundToInt(), (bl * 255).roundToInt())
        }
        if (y % 256 == 0) progress(0.2f + 0.8f * y / h)
    }
    return out
}

internal fun srgbToLinear(v: Float): Float =
    if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()

/** sRGB encode with a soft shoulder so gained highlights roll off instead of clipping hard. */
internal fun linearToSrgb(v: Float): Float {
    val x = v.coerceIn(0f, 1f)
    return if (x <= 0.0031308f) x * 12.92f else (1.055f * Math.pow(x.toDouble(), 1 / 2.4).toFloat() - 0.055f)
}
