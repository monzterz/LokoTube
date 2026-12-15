package com.lokotube.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Normalisasi volume antar lagu (0.2.2): decode singkat 20 detik pertama audio
 * yang sedang diputar, ukur loudness rata-rata (RMS -> LUFS), lalu terapkan gain
 * lewat [androidx.media3.common.Player.setVolume] supaya semua lagu terdengar
 * sama kerasnya di target -14 LUFS.
 *
 * Kenapa bukan LoudnessEnhancer: itu hanya bisa mengeraskan (0..+60 dB); lagu
 * yang sudah keras tidak bisa diturunkan dengannya. setVolume (<= 1.0) adalah
 * jalur penurunan, dan jalur itu cukup untuk normalisasi (yang keras
 * diturunkan; yang pelan dibiarkan). Boost manual (AudioEffects) tetap jalan
 * di atasnya, dengan ceiling yang diturunkan saat normalisasi aktif agar
 * tidak clipping.
 *
 * Loudness diukur dari 20 detik PERTAMA lagu (bukan seluruh lagu): cukup
 * akurat untuk memisahkan master keras vs pelan, dan tidak perlu menunggu.
 * Hasilnya di-cache permanen per videoId (pengukuran tidak berubah untuk
 * stream yang sama).
 */
object VolumeNormalize {

    private const val TAG = "VolNorm"
    private const val PREFS = "volume_normalize"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CACHE = "loudness_cache"
    private const val KEY_CACHE_ORDER = "loudness_cache_order"

    /** Target loudness industri streaming (Spotify/YouTube): -14 LUFS. */
    const val TARGET_LUFS = -14.0

    /** Detik audio yang dianalisis per lagu. */
    private const val SAMPLE_SECONDS = 20

    /** Jumlah maksimal entri cache (videoId -> lufs). */
    private const val MAX_CACHE = 2000

    private val prefs by lazy {
        LokoTubeApplication.appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    var enabled by mutableStateOf(false)
        private set

    /**
     * Koreksi (gain linear 0..1) yang sedang diterapkan ke lagu [currentId],
     * atau null kalau tidak dinormalisasi. Dibaca UI untuk chip indikator.
     */
    var currentGain by mutableStateOf<Gain?>(null)
        private set

    data class Gain(val lufs: Double, val dbAdjust: Double) {
        /** Linear factor untuk Player.setVolume (<= 1.0). */
        val factor: Float = 10.0.pow(dbAdjust / 20.0).toFloat().coerceIn(0.05f, 1.0f)
    }

    private val cache = ConcurrentHashMap<String, Double>()
    private var cacheOrder: MutableList<String> = mutableListOf()
    private var analyzing = mutableSetOf<String>()

    fun init() {
        enabled = prefs.getBoolean(KEY_ENABLED, false)
        runCatching { loadCache() }
    }

    fun setNormalizationEnabled(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) currentGain = null
    }

    private fun loadCache() {
        val raw = prefs.getString(KEY_CACHE, null) ?: return
        val obj = JSONObject(raw)
        val order = prefs.getString(KEY_CACHE_ORDER, null)?.split(",")?.toMutableList() ?: mutableListOf()
        for (key in obj.keys()) cache[key] = obj.getDouble(key)
        cacheOrder = order.filter { cache.containsKey(it) }.toMutableList()
        // fallback urutan dari objek kalau order file hilang
        if (cacheOrder.isEmpty()) cacheOrder = cache.keys().asSequence().toList().toMutableList()
    }

    private fun persistCache() {
        runCatching {
            // trim ke MAX_CACHE terbaru
            while (cacheOrder.size > MAX_CACHE) {
                val old = cacheOrder.removeAt(0)
                cache.remove(old)
            }
            val obj = JSONObject()
            cache.forEach { (k, v) -> obj.put(k, v) }
            prefs.edit()
                .putString(KEY_CACHE, obj.toString())
                .putString(KEY_CACHE_ORDER, cacheOrder.joinToString(","))
                .apply()
        }.onFailure { Log.w(TAG, "persistCache gagal", it) }
    }

    fun cachedLufs(id: String): Double? = cache[id]

    /**
     * Dipanggil saat lagu mulai diputar. Kalau cache ada dan fitur aktif,
     * gain langsung diterapkan; kalau belum, analisis dimulai di background
     * dan gain diterapkan begitu selesai.
     */
    fun onTrackStarted(id: String, audioUrlProvider: () -> String?) {
        if (!enabled || id.isBlank()) {
            currentGain = null
            return
        }
        val known = cache[id]
        if (known != null) {
            applyGain(id, known)
            return
        }
        if (!analyzing.add(id)) return
        Log.d(TAG, "analisis mulai $id")
        Thread({
            val audioUrl = runCatching { audioUrlProvider() }.getOrNull()
            if (audioUrl.isNullOrBlank()) {
                Log.d(TAG, "audioUrl null utk $id (skip)")
                analyzing.remove(id)
                return@Thread
            }
            val lufs = measureLufs(audioUrl)
            analyzing.remove(id)
            if (lufs == null) {
                Log.d(TAG, "analisis $id gagal (skip)")
                return@Thread
            }
            cache[id] = lufs
            cacheOrder.remove(id)
            cacheOrder.add(id)
            persistCache()
            if (enabled && PlayerVolumeHooks.currentVideoId?.invoke() == id) applyGain(id, lufs)
        }, "lokotube-volnorm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun applyGain(id: String, lufs: Double) {
        val adjust = TARGET_LUFS - lufs
        // Hanya menurunkan (adjust <= 0): LoudnessEnhancer tidak bisa mengecilkan,
        // dan menaikkan lewat setVolume > 1.0 tidak mungkin — lagu pelan dibiarkan.
        val gain = if (adjust < -0.3) Gain(lufs, adjust) else null
        currentGain = gain
        if (gain != null) {
            PlayerVolumeHooks.setVolume?.invoke(gain.factor)
            Log.d(TAG, "lagu $id lufs=%.1f adjust=%.1f dB factor=%.2f".format(lufs, adjust, gain.factor))
        } else {
            PlayerVolumeHooks.setVolume?.invoke(1.0f)
        }
    }

    /** Dipanggil saat lagu berhenti / berpindah supaya gain tidak nyangkut. */
    fun onTrackEnded() {
        currentGain = null
        PlayerVolumeHooks.setVolume?.invoke(1.0f)
    }

    /**
     * Decode [SAMPLE_SECONDS] pertama dari [audioUrl], hitung RMS dari PCM
     * dan konversi ke perkiraan LUFS. Mengembalikan null kalau gagal.
     */
    private fun measureLufs(audioUrl: String): Double? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(audioUrl, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return@runCatching null
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val targetUs = SAMPLE_SECONDS * 1_000_000L

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var totalSamples = 0L
            var sumSquares = 0.0

            val startWall = System.currentTimeMillis()
            while (!outputDone && System.currentTimeMillis() - startWall < 15_000) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val out = codec.getOutputBuffer(outIdx)!!
                    val shorts = out.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val frames = shorts.remaining() / channels
                    var s = 0
                    // Ambil channel 0 saja (cukup utk estimasi loudness)
                    for (f in 0 until frames) {
                        val v = shorts.get(s).toInt() / 32768.0
                        sumSquares += v * v
                        totalSamples++
                        s += channels
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.presentationTimeUs >= targetUs) outputDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    outputDone = true
                }
            }
            runCatching { codec.stop() }
            runCatching { codec.release() }

            if (totalSamples < sampleRate * 5L) return@runCatching null // < 5 detik = sampel terlalu kecil
            val rms = sqrt(sumSquares / totalSamples)
            if (rms <= 0.0) return@runCatching null
            // RMS FS -> dBFS -> perkiraan LUFS (K-weighted biasanya -1..-3 dB dari RMS dBFS
            // untuk musik; pakai offset -0.7 konservatif, cukup untuk perbandingan antar lagu).
            val dbfs = 20 * log10(rms)
            val lufs = dbfs - 0.7
            lufs.coerceIn(-40.0, 0.0)
        } finally {
            runCatching { extractor.release() }
        }
    }.getOrNull()

    /** Hapus cache (dipakai kalau user reset pengaturan). */
    fun clearCache() {
        cache.clear()
        cacheOrder.clear()
        prefs.edit().remove(KEY_CACHE).remove(KEY_CACHE_ORDER).apply()
    }

    fun cacheSize(): Int = cache.size
}
