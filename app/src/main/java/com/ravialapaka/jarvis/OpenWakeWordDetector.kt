package com.ravialapaka.jarvis

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.util.ArrayDeque

internal class OpenWakeWordDetector private constructor(
    private val resolveModelFile: (String) -> File
) : AutoCloseable {
    internal constructor(modelsDirectory: File) : this({ name -> File(modelsDirectory, name) })

    constructor(service: JarvisService) : this({ name ->
        val destination = File(service.filesDir, name)
        if (!destination.exists() || destination.length() == 0L) {
            service.assets.open("models/$name").use { input ->
                FileOutputStream(destination).use(input::copyTo)
            }
        }
        destination
    })

    private val environment = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embeddingSession: OrtSession
    private val wakeSession: OrtSession
    private val melRows = ArrayDeque<FloatArray>()
    private val embeddingRows = ArrayDeque<FloatArray>()
    private val pcmWindow = ArrayDeque<Short>()

    init {
        melSession = environment.createSession(resolveModelFile("melspectrogram.onnx").absolutePath)
        embeddingSession =
            environment.createSession(resolveModelFile("embedding_model.onnx").absolutePath)
        wakeSession = environment.createSession(resolveModelFile("hey_jarvis_v0.1.onnx").absolutePath)
        repeat(76) { melRows.addLast(FloatArray(32) { 1f }) }
        repeat(16) { embeddingRows.addLast(FloatArray(96)) }
    }

    fun score(samples: ShortArray): Float {
        require(samples.size == AUDIO_CHUNK_SIZE) {
            "openWakeWord requires $AUDIO_CHUNK_SIZE samples per audio chunk"
        }
        samples.forEach { sample ->
            if (pcmWindow.size == PCM_WINDOW_SIZE) pcmWindow.removeFirst()
            pcmWindow.addLast(sample)
        }
        val pcm = FloatArray(PCM_WINDOW_SIZE)
        val missing = PCM_WINDOW_SIZE - pcmWindow.size
        val iterator = pcmWindow.iterator()
        var index = missing
        while (iterator.hasNext()) pcm[index++] = iterator.next().toFloat()

        val melInput = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(pcm),
            longArrayOf(1, PCM_WINDOW_SIZE.toLong())
        )
        val melResult = melSession.run(mapOf(melSession.inputNames.first() to melInput))
        melInput.close()
        val melTensor = melResult[0] as OnnxTensor
        val melValues = melTensor.floatBuffer
        val frameCount = melValues.remaining() / MEL_BINS
        repeat(frameCount) {
            val row = FloatArray(MEL_BINS)
            repeat(MEL_BINS) { bin -> row[bin] = melValues.get() / 10f + 2f }
            if (melRows.size == MEL_WINDOW) melRows.removeFirst()
            melRows.addLast(row)
        }
        melResult.close()

        val melInputValues = FloatArray(MEL_WINDOW * MEL_BINS)
        var offset = 0
        melRows.forEach { row ->
            row.copyInto(melInputValues, offset)
            offset += MEL_BINS
        }
        val embeddingInput = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(melInputValues),
            longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1)
        )
        val embeddingResult = embeddingSession.run(
            mapOf(embeddingSession.inputNames.first() to embeddingInput)
        )
        embeddingInput.close()
        val embeddingTensor = embeddingResult[0] as OnnxTensor
        val embeddingBuffer = embeddingTensor.floatBuffer
        val embedding = FloatArray(EMBEDDING_SIZE)
        repeat(EMBEDDING_SIZE) { embedding[it] = embeddingBuffer.get() }
        embeddingResult.close()

        if (embeddingRows.size == EMBEDDING_WINDOW) embeddingRows.removeFirst()
        embeddingRows.addLast(embedding)
        val wakeInputValues = FloatArray(EMBEDDING_WINDOW * EMBEDDING_SIZE)
        offset = 0
        embeddingRows.forEach { row ->
            row.copyInto(wakeInputValues, offset)
            offset += EMBEDDING_SIZE
        }
        val wakeInput = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(wakeInputValues),
            longArrayOf(1, EMBEDDING_WINDOW.toLong(), EMBEDDING_SIZE.toLong())
        )
        val wakeResult = wakeSession.run(mapOf(wakeSession.inputNames.first() to wakeInput))
        wakeInput.close()
        val score = (wakeResult[0] as OnnxTensor).floatBuffer.get()
        wakeResult.close()
        return score
    }

    override fun close() {
        wakeSession.close()
        embeddingSession.close()
        melSession.close()
    }

    companion object {
        private const val AUDIO_CHUNK_SIZE = 1280
        private const val MEL_CONTEXT_SIZE = 480
        private const val PCM_WINDOW_SIZE = AUDIO_CHUNK_SIZE + MEL_CONTEXT_SIZE
        private const val MEL_BINS = 32
        private const val MEL_WINDOW = 76
        private const val EMBEDDING_SIZE = 96
        private const val EMBEDDING_WINDOW = 16
    }
}
