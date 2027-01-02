package com.thedrack.jarvismobile

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * Motor de wake word local (openWakeWord "hey Jarvis"), 100% no aparelho.
 *
 * Pipeline por chunk de 80 ms (1280 amostras @16 kHz, PCM16 mono):
 *  1. melspectrogram.onnx sobre as últimas 1760 amostras (480 de contexto
 *     + 1280 novas), em escala int16 (NÃO normalizar para ±1) → 8 frames
 *     mel de 32 bins; transformada `x/10 + 2` aplicada uma vez.
 *  2. Últimos 76 frames mel → embedding_model.onnx → embedding de 96 dims.
 *  3. Últimos 16 embeddings → hey_jarvis_v0.1.onnx → score em [0,1].
 *
 * Nenhum áudio sai do celular: os frames vivem só em RAM, em anéis que são
 * sobrescritos continuamente. Nada é gravado em disco pelo motor.
 *
 * Licença: frontend (mel/embedding) Apache-2.0; classificador hey_jarvis
 * CC-BY-NC-SA-4.0 (não comercial) — ver THIRD_PARTY_LICENSES. Uso pessoal
 * do Comandante; vender exige modelo próprio ou licença comercial.
 */

/** Grafo de inferência injetável: núcleo testável sem Android/ONNX. */
fun interface WakeGraph {
    /** Roda o grafo com [input] achatado e devolve a saída achatada. */
    fun run(input: FloatArray): FloatArray
}

/**
 * Núcleo puro do pipeline openWakeWord. Sem tipos Android.
 *
 * Warm-up: anel mel inicializado com 1.0 (referência Python), anel de
 * embeddings pré-preenchido com o embedding do silêncio inicial e
 * detecções suprimidas nos primeiros [WARMUP_CHUNKS] chunks — janela
 * zerada não é neutra e pode disparar falso positivo.
 */
class WakePipeline(
    private val melGraph: WakeGraph,
    private val embeddingGraph: WakeGraph,
    private val classifierGraph: WakeGraph,
    private val threshold: Float = THRESHOLD,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    // Últimas 1760 amostras (480 contexto + 1280 chunk), escala int16.
    private val audioWindow = FloatArray(AUDIO_WINDOW)
    // Anel mel: 76 frames x 32 bins, inicializado com 1.0.
    private val melRing = FloatArray(MEL_FRAMES * MEL_BINS) { 1f }
    // Anel de embeddings: 16 x 96.
    private val embeddingRing = FloatArray(EMBEDDINGS * EMBEDDING_DIM)
    private var chunksSeen = 0
    private var lastWakeMs = Long.MIN_VALUE / 2

    init {
        // Pré-preenche embeddings com o embedding do estado inicial para a
        // janela do classificador nunca ser zeros.
        val seed = embeddingGraph.run(melRing.copyOf())
        require(seed.size >= EMBEDDING_DIM) { "embedding menor que $EMBEDDING_DIM" }
        for (i in 0 until EMBEDDINGS) {
            seed.copyInto(embeddingRing, i * EMBEDDING_DIM, 0, EMBEDDING_DIM)
        }
    }

    /**
     * Alimenta um chunk de exatamente [CHUNK] amostras PCM16.
     * Retorna o score se a wake word disparou neste chunk, senão null.
     */
    fun feed(chunk: ShortArray): Float? {
        require(chunk.size == CHUNK) { "chunk deve ter $CHUNK amostras" }
        // Desloca a janela: contexto = últimas 480 do chunk anterior.
        System.arraycopy(audioWindow, CHUNK, audioWindow, 0, CONTEXT)
        for (i in chunk.indices) audioWindow[CONTEXT + i] = chunk[i].toFloat()

        val melOut = melGraph.run(audioWindow.copyOf())
        require(melOut.size >= NEW_MEL_FRAMES * MEL_BINS) { "saída mel curta" }
        // Desloca o anel mel 8 frames e acrescenta os novos (x/10 + 2).
        System.arraycopy(
            melRing, NEW_MEL_FRAMES * MEL_BINS, melRing, 0,
            (MEL_FRAMES - NEW_MEL_FRAMES) * MEL_BINS
        )
        val tail = (MEL_FRAMES - NEW_MEL_FRAMES) * MEL_BINS
        for (i in 0 until NEW_MEL_FRAMES * MEL_BINS) {
            melRing[tail + i] = melOut[i] / 10f + 2f
        }

        val embedding = embeddingGraph.run(melRing.copyOf())
        require(embedding.size >= EMBEDDING_DIM) { "embedding curto" }
        System.arraycopy(
            embeddingRing, EMBEDDING_DIM, embeddingRing, 0,
            (EMBEDDINGS - 1) * EMBEDDING_DIM
        )
        embedding.copyInto(
            embeddingRing, (EMBEDDINGS - 1) * EMBEDDING_DIM, 0, EMBEDDING_DIM
        )

        chunksSeen++
        if (chunksSeen <= WARMUP_CHUNKS) return null
        val score = classifierGraph.run(embeddingRing.copyOf()).firstOrNull() ?: return null
        val now = nowMs()
        if (score >= threshold && now - lastWakeMs >= cooldownMs) {
            lastWakeMs = now
            return score
        }
        return null
    }

    /** Zera o estado acústico após um disparo (evita retrigger da cauda). */
    fun reset() {
        audioWindow.fill(0f)
        melRing.fill(1f)
        val seed = embeddingGraph.run(melRing.copyOf())
        for (i in 0 until EMBEDDINGS) {
            seed.copyInto(embeddingRing, i * EMBEDDING_DIM, 0, EMBEDDING_DIM)
        }
        chunksSeen = 0
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK = 1_280          // 80 ms @16 kHz
        const val CONTEXT = 480
        const val AUDIO_WINDOW = CONTEXT + CHUNK // 1760
        const val MEL_BINS = 32
        const val NEW_MEL_FRAMES = 8
        const val MEL_FRAMES = 76
        const val EMBEDDING_DIM = 96
        const val EMBEDDINGS = 16
        const val WARMUP_CHUNKS = 16     // ~1,3 s sem disparar
        const val THRESHOLD = 0.5f
        const val COOLDOWN_MS = 2_000L
    }
}

/** Grafo ONNX Runtime sobre um modelo dos assets, forma de entrada fixa. */
class OnnxWakeGraph(
    env: OrtEnvironment,
    modelBytes: ByteArray,
    private val inputShape: LongArray
) : WakeGraph, AutoCloseable {
    private val session: OrtSession = env.createSession(modelBytes)
    private val inputName: String = session.inputNames.first()

    override fun run(input: FloatArray): FloatArray {
        OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(), FloatBuffer.wrap(input), inputShape
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val out = result[0] as OnnxTensor
                val buffer = out.floatBuffer
                val values = FloatArray(buffer.remaining())
                buffer.get(values)
                return values
            }
        }
    }

    override fun close() = session.close()
}

/**
 * Carrega os três modelos dos assets (baixados e verificados por SHA-256
 * no build, ver build.gradle.kts) e monta o pipeline. Falha fechada:
 * qualquer erro de modelo propaga e o serviço declara, sem fingir escuta.
 */
class OpenWakeWordEngine(context: Context) : AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val graphs = mutableListOf<OnnxWakeGraph>()
    val pipeline: WakePipeline

    init {
        fun load(asset: String, shape: LongArray): OnnxWakeGraph {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            return OnnxWakeGraph(env, bytes, shape).also { graphs += it }
        }
        val mel = load(
            "openwakeword/melspectrogram.onnx",
            longArrayOf(1, WakePipeline.AUDIO_WINDOW.toLong())
        )
        val embedding = load(
            "openwakeword/embedding_model.onnx",
            longArrayOf(1, WakePipeline.MEL_FRAMES.toLong(), WakePipeline.MEL_BINS.toLong(), 1)
        )
        val classifier = load(
            "openwakeword/hey_jarvis_v0.1.onnx",
            longArrayOf(1, WakePipeline.EMBEDDINGS.toLong(), WakePipeline.EMBEDDING_DIM.toLong())
        )
        pipeline = WakePipeline(mel, embedding, classifier)
    }

    override fun close() {
        graphs.forEach { runCatching { it.close() } }
        graphs.clear()
    }

    companion object {
        /** Modelos presentes nos assets do APK? */
        fun modelsPresent(context: Context): Boolean = runCatching {
            val names = context.assets.list("openwakeword")?.toSet().orEmpty()
            setOf("melspectrogram.onnx", "embedding_model.onnx", "hey_jarvis_v0.1.onnx")
                .all { it in names }
        }.getOrDefault(false)
    }
}
