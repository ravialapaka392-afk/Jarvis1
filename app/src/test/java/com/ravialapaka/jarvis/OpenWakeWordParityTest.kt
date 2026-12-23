package com.ravialapaka.jarvis

import java.io.File
import javax.sound.sampled.AudioSystem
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

        val audio = AudioSystem.getAudioInputStream(wavFile)
        val format = audio.format
        assertEquals(16000f, format.sampleRate)
        assertEquals(1, format.channels)
        assertEquals(16, format.sampleSizeInBits)
        val pcmBytes = audio.use { it.readBytes() }
        val pcmSamples = ShortArray(pcmBytes.size / Short.SIZE_BYTES) { index ->
            val low = pcmBytes[index * 2].toInt() and 0xff
            val high = pcmBytes[index * 2 + 1].toInt()
            ((high shl 8) or low).toShort()
        }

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
}
