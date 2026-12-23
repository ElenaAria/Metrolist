/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The first stage of the whole-song analysis: decoded PCM goes in, and per-hop band energies, onset
 * strength, chroma and a fine envelope come out. Everything the beat grid and the sections need is
 * measured here in one pass, so the PCM itself is never kept.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** In-place radix-2 complex FFT; [size] is a power of two. */
internal class SmartDjFft(
    val size: Int,
) {
    private val cosTable = FloatArray(size / 2) { cos(2.0 * PI * it / size).toFloat() }
    private val sinTable = FloatArray(size / 2) { -sin(2.0 * PI * it / size).toFloat() }
    private val reversed =
        IntArray(size).also { table ->
            val bits = size.countTrailingZeroBits()
            for (i in table.indices) {
                var value = i
                var result = 0
                repeat(bits) {
                    result = (result shl 1) or (value and 1)
                    value = value shr 1
                }
                table[i] = result
            }
        }

    fun transform(
        re: FloatArray,
        im: FloatArray,
    ) {
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                val r = re[i]
                re[i] = re[j]
                re[j] = r
                val m = im[i]
                im[i] = im[j]
                im[j] = m
            }
        }
        var half = 1
        while (half < size) {
            val stride = size / (half * 2)
            var start = 0
            while (start < size) {
                var table = 0
                for (a in start until start + half) {
                    val b = a + half
                    val wr = cosTable[table]
                    val wi = sinTable[table]
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                    table += stride
                }
                start += half * 2
            }
            half *= 2
        }
    }
}

/** A float list without boxing, for features that grow with the song. */
internal class SmartDjFloats(
    capacity: Int,
) {
    var values = FloatArray(capacity)
        private set
    var size = 0
        private set

    fun add(value: Float) {
        if (size == values.size) values = values.copyOf(values.size * 2)
        values[size++] = value
    }

    fun toArray(): FloatArray = values.copyOf(size)
}

/** Everything measured from the PCM of one song, in hops of [SmartDjSpectrum.HOP_MS]. */
internal class SmartDjFeatures(
    /** Mean power of the full band per hop. */
    val power: FloatArray,
    /** Mean power of [SmartDjSpectrum.GROUPS] band groups per hop, group by group. */
    val groups: Array<FloatArray>,
    /** Onset strength over all bands, below 160 Hz, and above 2.5 kHz. */
    val flux: FloatArray,
    val lowFlux: FloatArray,
    val highFlux: FloatArray,
    /** Energy of the differentiated signal per millisecond, which marks attacks sharply. */
    val attack: FloatArray,
    /** Twelve pitch classes per chroma frame, each frame normalized to 1. */
    val chroma: FloatArray,
    val chromaFrameMs: Double,
) {
    val hops: Int get() = power.size
    val chromaFrames: Int get() = chroma.size / 12
}

/** Streams mono audio into [SmartDjFeatures]. */
internal class SmartDjSpectrum(
    private val sampleRate: Int,
) {
    // Half the usual rates: 22.05 kHz still holds every band that marks a beat.
    private val decimation = max(1, sampleRate / 22_050)
    private val rate = sampleRate.toDouble() / decimation
    private val hop = rate * HOP_MS / 1000.0
    private val ring = FloatArray(FRAME)
    private var ringWrite = 0
    private var decimated = 0L
    private var nextFrameAt = FRAME / 2.0
    private var decimationSum = 0f
    private var decimationCount = 0

    private val fft = SmartDjFft(FRAME)
    private val window = FloatArray(FRAME) { (0.5 - 0.5 * cos(2.0 * PI * it / FRAME)).toFloat() }
    private val re = FloatArray(FRAME)
    private val im = FloatArray(FRAME)

    // Two real frames share one complex transform.
    private var pending = false
    private val bandStart = bandEdges()
    private val bandGroup = IntArray(BANDS) { band -> groupOf(bandCentre(band)) }
    private val bandPower = FloatArray(BANDS)
    private val history = Array(FLUX_LAG + 1) { FloatArray(BANDS) }
    private var historyWrite = 0

    private val power = SmartDjFloats(INITIAL_HOPS)
    private val groups = Array(GROUPS) { SmartDjFloats(INITIAL_HOPS) }
    private val flux = SmartDjFloats(INITIAL_HOPS)
    private val lowFlux = SmartDjFloats(INITIAL_HOPS)
    private val highFlux = SmartDjFloats(INITIAL_HOPS)

    // Attack envelope at 1 ms.
    private val attack = SmartDjFloats(INITIAL_HOPS * HOP_MS)
    private val framesPerMs = sampleRate / 1000.0
    private var attackSum = 0.0
    private var attackFrames = 0L
    private var attackNext = framesPerMs
    private var previousSample = 0f

    // Chroma from a quarter-rate signal, on half-overlapping frames.
    private val chromaRing = FloatArray(CHROMA_FRAME)
    private var chromaWrite = 0
    private var chromaSamples = 0L
    private var chromaSum = 0f
    private var chromaCount = 0
    private val chromaRate = rate / 2
    private val chromaFft = SmartDjFft(CHROMA_FRAME)
    private val chromaWindow = FloatArray(CHROMA_FRAME) { (0.5 - 0.5 * cos(2.0 * PI * it / CHROMA_FRAME)).toFloat() }
    private val chromaRe = FloatArray(CHROMA_FRAME)
    private val chromaIm = FloatArray(CHROMA_FRAME)
    private val chroma = SmartDjFloats(12 * 2_048)
    private val pitchFrom = IntArray(PITCHES)
    private val pitchTo = IntArray(PITCHES)

    init {
        for (pitch in 0 until PITCHES) {
            val hz = 440.0 * 2.0.pow((FIRST_PITCH + pitch - 69) / 12.0)
            val centre = hz * CHROMA_FRAME / chromaRate
            // A third of a semitone to each side, at least the nearest bin.
            pitchFrom[pitch] = (centre * 2.0.pow(-1.0 / 36)).let { if (centre - it < 0.5) (centre + 0.5).toInt() else it.toInt() + 1 }
            pitchTo[pitch] = max(pitchFrom[pitch], (centre * 2.0.pow(1.0 / 36)).toInt())
        }
    }

    private fun bandHz(band: Double): Double = LOW_HZ * (HIGH_HZ / LOW_HZ).pow(band / BANDS)

    private fun bandCentre(band: Int): Double = bandHz(band + 0.5)

    private fun bandEdges(): IntArray {
        val edges = IntArray(BANDS + 1)
        var previous = 0
        for (band in 0..BANDS) {
            // Narrow low bands still get a bin of their own.
            edges[band] = max(previous + 1, (bandHz(band.toDouble()) * FRAME / rate + 0.5).toInt()).coerceAtMost(FRAME / 2)
            previous = edges[band]
        }
        return edges
    }

    private fun groupOf(hz: Double): Int =
        when {
            hz < 160 -> 0
            hz < 500 -> 1
            hz < 2_000 -> 2
            hz < 5_000 -> 3
            else -> 4
        }

    fun accept(mono: Float) {
        val difference = mono - previousSample
        previousSample = mono
        attackSum += difference * difference
        attackFrames++
        if (attackFrames >= attackNext) {
            attack.add((attackSum / framesPerMs).toFloat())
            attackSum = 0.0
            attackNext += framesPerMs
        }
        decimationSum += mono
        decimationCount++
        if (decimationCount < decimation) return
        val sample = decimationSum / decimation
        decimationSum = 0f
        decimationCount = 0
        ring[ringWrite] = sample
        ringWrite = (ringWrite + 1) and (FRAME - 1)
        decimated++
        if (decimated >= nextFrameAt) {
            nextFrameAt += hop
            takeFrame()
        }
        chromaSum += sample
        chromaCount++
        if (chromaCount == 2) {
            chromaRing[chromaWrite] = chromaSum / 2
            chromaWrite = (chromaWrite + 1) and (CHROMA_FRAME - 1)
            chromaSum = 0f
            chromaCount = 0
            chromaSamples++
            if (chromaSamples >= CHROMA_FRAME / 2 && chromaSamples % (CHROMA_FRAME / 2) == 0L) takeChroma()
        }
    }

    private fun takeFrame() {
        val target = if (pending) im else re
        for (i in 0 until FRAME) target[i] = ring[(ringWrite + i) and (FRAME - 1)] * window[i]
        if (!pending) {
            pending = true
            return
        }
        pending = false
        fft.transform(re, im)
        finishFrame(first = true)
        finishFrame(first = false)
    }

    /** Separates one of the two real spectra and turns it into band powers and onset strength. */
    private fun finishFrame(first: Boolean) {
        var full = 0.0
        for (band in 0 until BANDS) {
            var sum = 0f
            for (bin in bandStart[band] until bandStart[band + 1]) {
                val mirror = FRAME - bin
                val a: Float
                val b: Float
                if (first) {
                    a = re[bin] + re[mirror]
                    b = im[bin] - im[mirror]
                } else {
                    a = im[bin] + im[mirror]
                    b = re[mirror] - re[bin]
                }
                sum += a * a + b * b
            }
            bandPower[band] = sum * POWER_SCALE
            full += bandPower[band]
        }
        power.add(full.toFloat())
        val groupSum = FloatArray(GROUPS)
        for (band in 0 until BANDS) groupSum[bandGroup[band]] += bandPower[band]
        for (group in 0 until GROUPS) groups[group].add(groupSum[group])

        val now = history[historyWrite]
        for (band in 0 until BANDS) now[band] = ln(1f + bandPower[band] * COMPRESSION)
        historyWrite = (historyWrite + 1) % history.size
        // The oldest slot is the one to overwrite next: two hops back.
        val before = history[historyWrite]
        var all = 0f
        var low = 0f
        var high = 0f
        for (band in 0 until BANDS) {
            // Comparing with the loudest neighbour keeps vibrato and slides from looking like onsets.
            var reference = before[band]
            if (band > 0) reference = max(reference, before[band - 1])
            if (band < BANDS - 1) reference = max(reference, before[band + 1])
            val rise = now[band] - reference
            if (rise <= 0f) continue
            all += rise
            if (bandGroup[band] == 0) low += rise
            if (bandGroup[band] >= 3) high += rise
        }
        flux.add(all)
        lowFlux.add(low)
        highFlux.add(high)
    }

    private fun takeChroma() {
        for (i in 0 until CHROMA_FRAME) {
            chromaRe[i] = chromaRing[(chromaWrite + i) and (CHROMA_FRAME - 1)] * chromaWindow[i]
            chromaIm[i] = 0f
        }
        chromaFft.transform(chromaRe, chromaIm)
        val classes = FloatArray(12)
        var total = 0f
        for (pitch in 0 until PITCHES) {
            var best = 0f
            for (bin in pitchFrom[pitch]..pitchTo[pitch]) {
                best = max(best, chromaRe[bin] * chromaRe[bin] + chromaIm[bin] * chromaIm[bin])
            }
            val magnitude = sqrt(best)
            classes[(FIRST_PITCH + pitch) % 12] += magnitude
            total += magnitude
        }
        for (pitchClass in classes) chroma.add(if (total > 1e-4f) pitchClass / total else 0f)
    }

    fun finish(): SmartDjFeatures {
        // A half-filled pair and the last half window still hold the end of the song.
        repeat(FRAME / 2) {
            ring[ringWrite] = 0f
            ringWrite = (ringWrite + 1) and (FRAME - 1)
            decimated++
            if (decimated >= nextFrameAt) {
                nextFrameAt += hop
                takeFrame()
            }
        }
        if (pending) {
            im.fill(0f)
            pending = false
            fft.transform(re, im)
            finishFrame(first = true)
        }
        return SmartDjFeatures(
            power = power.toArray(),
            groups = Array(GROUPS) { groups[it].toArray() },
            flux = flux.toArray(),
            lowFlux = lowFlux.toArray(),
            highFlux = highFlux.toArray(),
            attack = attack.toArray(),
            chroma = chroma.toArray(),
            chromaFrameMs = CHROMA_FRAME / 2 * 1000.0 / chromaRate,
        )
    }

    companion object {
        const val HOP_MS = 10
        const val GROUPS = 5
        private const val FRAME = 1_024
        private const val BANDS = 30
        private const val FLUX_LAG = 2
        private const val LOW_HZ = 30.0
        private const val HIGH_HZ = 10_000.0
        private const val INITIAL_HOPS = 24_000
        private const val CHROMA_FRAME = 4_096
        private const val FIRST_PITCH = 48
        private const val PITCHES = 48

        // The separation above doubles both spectra; with the Hann window's mean square this scales bins to signal power.
        private val POWER_SCALE = (1.0 / 4.0 * 2.0 / (FRAME.toDouble() * FRAME) / 0.375).toFloat()

        // Music sits around -20 dB; this puts the knee of the logarithm near -60 dB, below which nothing counts as an onset.
        private const val COMPRESSION = 1e5f
    }
}

/** Centred moving average with a half width of [half] samples, by prefix sums. */
internal fun smartDjMovingAverage(
    values: FloatArray,
    half: Int,
): FloatArray {
    val sums = DoubleArray(values.size + 1)
    for (i in values.indices) sums[i + 1] = sums[i] + values[i]
    return FloatArray(values.size) { i ->
        val from = max(0, i - half)
        val to = min(values.size, i + half + 1)
        ((sums[to] - sums[from]) / (to - from)).toFloat()
    }
}

/** Gaussian smoothing with a standard deviation of [sigma] samples. */
internal fun smartDjSmooth(
    values: FloatArray,
    sigma: Double,
): FloatArray {
    if (sigma <= 0.0 || values.isEmpty()) return values
    val half = (sigma * 3).toInt().coerceAtLeast(1)
    val kernel = FloatArray(half * 2 + 1) { exp(-0.5 * ((it - half) / sigma).pow(2)).toFloat() }
    val total = kernel.sum()
    return FloatArray(values.size) { i ->
        var sum = 0f
        for (k in kernel.indices) sum += values[(i + k - half).coerceIn(0, values.lastIndex)] * kernel[k]
        sum / total
    }
}
