package com.jarvis.assistant

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * On-device LLM (LiteRT-LM) that turns an utterance into a one-line tool call.
 * The long router prompt is processed once; every request runs on a cheap clone of that primed conversation.
 */
class LocalBrain(private val ctx: Context) {
    private val lock = Mutex()
    private var engine: Engine? = null
    private var base: Conversation? = null
    private var loaded: ModelSpec? = null
    @Volatile
    private var lastUsed = System.currentTimeMillis()

    private val prompt by lazy { ctx.assets.open("jarvis_router.txt").bufferedReader().use { it.readText() } }

    fun available(): Boolean = Models.usable(ctx) != null

    /** Loads the model in the background so it is ready by the time the user finishes speaking. */
    suspend fun warmUp() {
        val spec = Models.usable(ctx) ?: return
        withContext(Dispatchers.Default) {
            lock.withLock {
                runCatching { ensureLoaded(spec) }.onFailure { Log.e(TAG, "warm-up failed", it) }
            }
        }
    }

    suspend fun interpret(utterance: String): String? {
        val spec = Models.usable(ctx) ?: return null
        return withContext(Dispatchers.Default) {
            lock.withLock {
                ensureLoaded(spec)
                lastUsed = System.currentTimeMillis()
                val started = System.currentTimeMillis()
                val out = base!!.clone().use { it.sendMessage(utterance + spec.promptSuffix).toString() }
                Log.d(TAG, "[$utterance] -> [$out] in ${System.currentTimeMillis() - started} ms")
                out
            }
        }
    }

    private fun ensureLoaded(spec: ModelSpec) {
        if (loaded?.id == spec.id && base?.isAlive == true) return
        closeLoaded()
        val started = System.currentTimeMillis()
        val e = Engine(
            EngineConfig(
                modelPath = Models.file(ctx, spec).path,
                backend = Backend.CPU(),
                cacheDir = ctx.cacheDir.path
            )
        )
        e.initialize()
        val c = e.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(prompt),
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0)
            )
        )
        c.sendMessage("hello" + spec.promptSuffix) // forces the router prompt to be processed once
        engine = e
        base = c
        loaded = spec
        Log.d(TAG, "model ${spec.id} ready in ${System.currentTimeMillis() - started} ms")
    }

    /** Frees ~2 GB of RAM when Jarvis has not been used for a while. */
    suspend fun unloadIfIdle(idleMs: Long) {
        if (base == null || System.currentTimeMillis() - lastUsed < idleMs) return
        if (lock.tryLock()) {
            try {
                closeLoaded()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun closeLoaded() {
        runCatching { base?.close() }
        runCatching { engine?.close() }
        base = null
        engine = null
        loaded = null
    }

    fun shutdown() = closeLoaded()

    companion object {
        private const val TAG = "JarvisLocalBrain"
    }
}
