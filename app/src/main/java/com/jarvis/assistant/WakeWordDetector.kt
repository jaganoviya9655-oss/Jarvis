package com.jarvis.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer

/**
 * Streaming openWakeWord pipeline: raw audio -> mel spectrogram -> speech embedding -> "hey jarvis" classifier.
 * Feed it exactly [CHUNK] 16 kHz mono PCM16 samples at a time.
 */
class WakeWordDetector(context: Context) : AutoCloseable {
    companion object {
        const val CHUNK = 1280
        private const val MEL_CONTEXT = 480
        private const val MEL_BINS = 32
        private const val EMBED_WINDOW = 76
        private const val EMBED_DIM = 96
        private const val FEATURE_FRAMES = 16
        private const val WARMUP_CHUNKS = 25
    }

    private val env = OrtEnvironment.getEnvironment()
    private val mel: OrtSession
    private val embed: OrtSession
    private val wake: OrtSession

    private val raw = FloatArray(CHUNK + MEL_CONTEXT)
    private val melFrames = ArrayDeque<FloatArray>()
    private val features = ArrayDeque<FloatArray>()
    private var chunks = 0

    init {
        val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        fun load(name: String) = env.createSession(context.assets.open(name).readBytes(), opts)
        mel = load("melspectrogram.onnx")
        embed = load("embedding_model.onnx")
        wake = load("hey_jarvis_v0.1.onnx")
        reset()
    }

    fun reset() {
        raw.fill(0f)
        melFrames.clear()
        repeat(EMBED_WINDOW) { melFrames.addLast(FloatArray(MEL_BINS) { 1f }) }
        features.clear()
        repeat(FEATURE_FRAMES) { features.addLast(FloatArray(EMBED_DIM)) }
        chunks = 0
    }

    /** Returns the wake-word probability (0..1) after consuming one chunk. */
    fun process(pcm: ShortArray): Float {
        System.arraycopy(raw, CHUNK, raw, 0, MEL_CONTEXT)
        for (i in 0 until CHUNK) raw[MEL_CONTEXT + i] = pcm[i].toFloat()

        val melOut = run(mel, raw, longArrayOf(1, raw.size.toLong()))
        var i = 0
        while (i + MEL_BINS <= melOut.size) {
            melFrames.addLast(FloatArray(MEL_BINS) { melOut[i + it] / 10f + 2f })
            melFrames.removeFirst()
            i += MEL_BINS
        }

        val embedIn = FloatArray(EMBED_WINDOW * MEL_BINS)
        melFrames.forEachIndexed { row, frame -> frame.copyInto(embedIn, row * MEL_BINS) }
        val emb = run(embed, embedIn, longArrayOf(1, EMBED_WINDOW.toLong(), MEL_BINS.toLong(), 1))
        features.addLast(emb.copyOf(EMBED_DIM))
        features.removeFirst()

        val wakeIn = FloatArray(FEATURE_FRAMES * EMBED_DIM)
        features.forEachIndexed { row, f -> f.copyInto(wakeIn, row * EMBED_DIM) }
        val score = run(wake, wakeIn, longArrayOf(1, FEATURE_FRAMES.toLong(), EMBED_DIM.toLong()))[0]

        return if (++chunks < WARMUP_CHUNKS) 0f else score
    }

    private fun run(session: OrtSession, data: FloatArray, shape: LongArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { input ->
            session.run(mapOf(session.inputNames.first() to input)).use { result ->
                val buf = (result[0] as OnnxTensor).floatBuffer
                return FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
    }

    override fun close() {
        mel.close(); embed.close(); wake.close()
    }
}
