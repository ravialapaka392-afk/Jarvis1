package com.ravialapaka.jarvis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenWakeWordParityTest {
    @Test
    fun heyJarvisWaveMatchesOfficialPythonScoresAfterWarmup() {
        val projectDir = File(System.getProperty("user.dir"))
        val wavFile = File(projectDir, "src/test/resources/audio/hey_jarvis.wav")
        val modelsDirectory = File(projectDir, "src/main/assets/models")
        val python = System.getenv("PYTHON") ?: "python3"
        val process = ProcessBuilder(
            python,
            "src/test/python/openwakeword_reference.py",
            "--audio",
            wavFile.absolutePath,
            "--models-dir",
            modelsDirectory.absolutePath
        ).directory(projectDir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("Python openWakeWord reference failed:\n$output", 0, process.waitFor())
        val pythonScores = output.lineSequence()
            .first { it.startsWith("scores=") }
            .removePrefix("scores=")
            .split(',')
            .map(String::toFloat)

        val pcmSamples = readPcmWave(wavFile)

        val kotlinScores = mutableListOf<Float>()
        OpenWakeWordDetector(modelsDirectory).use { detector ->
            for (offset in 0..pcmSamples.size - 1280 step 1280) {
                kotlinScores += detector.score(pcmSamples.copyOfRange(offset, offset + 1280))
            }
        }

        assertEquals(pythonScores.size, kotlinScores.size)
        assertTrue("WAV must include enough audio to compare warmed-up scores", pythonScores.size > 45)
        for (index in 45 until pythonScores.size) {
            assertEquals("Score mismatch at chunk $index", pythonScores[index], kotlinScores[index], 0.02f)
        }
    }

    private fun readPcmWave(file: File): ShortArray {
        val bytes = file.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        var sampleRate = 0
        var channels = 0
        var sampleBits = 0
        var dataOffset = -1
        var dataSize = 0
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val chunkName = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(bytes, offset + 4, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
            val contentOffset = offset + 8
            if (chunkSize < 0 || contentOffset + chunkSize > bytes.size) {
                throw IllegalArgumentException("Invalid WAV chunk size")
            }
            if (chunkName == "fmt ") {
                val format = ByteBuffer.wrap(bytes, contentOffset, chunkSize)
                    .slice()
                    .order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(1, format.short.toInt())
                channels = format.short.toInt()
                sampleRate = format.int
                format.position(14)
                sampleBits = format.short.toInt()
            } else if (chunkName == "data") {
                dataOffset = contentOffset
                dataSize = chunkSize
            }
            offset = contentOffset + chunkSize + (chunkSize and 1)
        }
        assertEquals(16000, sampleRate)
        assertEquals(1, channels)
        assertEquals(16, sampleBits)
        assertTrue("WAV data chunk is missing", dataOffset >= 0)
        assertEquals(0, dataSize % Short.SIZE_BYTES)
        val pcm = ByteBuffer.wrap(bytes, dataOffset, dataSize)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(dataSize / Short.SIZE_BYTES) { pcm.short }
    }
}
