package com.jarvis.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

object SpeakerVerifier {
    private const val ASR_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    private const val SPK_URL = "https://alphacephei.com/vosk/models/vosk-model-spk-0.4.zip"

    private val ENROLL_PROMPTS = listOf(
        "Hello Jarvis, activate my voice lock",
        "Hey Jarvis, recognize my voice now",
        "Hello Jarvis, systems online and ready"
    )

    fun ensureAsrModelReady(ctx: Context, onProgress: (String) -> Unit = {}): File {
        val root = File(ctx.filesDir, "vosk_en_in")
        val nested = File(root, "vosk-model-small-en-in-0.4")
        if (File(nested, "conf/mfcc.conf").exists()) return nested
        if (File(root, "conf/mfcc.conf").exists()) return root
        onProgress("Downloading offline wake model (36 MB)...")
        downloadAndUnzip(ctx, ASR_URL, root, "vosk_asr.zip")
        return if (File(nested, "conf/mfcc.conf").exists()) nested else root
    }

    fun ensureSpkModelReady(ctx: Context, onProgress: (String) -> Unit = {}): File {
        val root = File(ctx.filesDir, "vosk_spk")
        val nested = File(root, "vosk-model-spk-0.4")
        if (File(nested, "final.ext.raw").exists() || File(nested, "mfcc.conf").exists()) return nested
        if (File(root, "final.ext.raw").exists() || File(root, "mfcc.conf").exists()) return root
        onProgress("Downloading voice biometric model (13 MB)...")
        downloadAndUnzip(ctx, SPK_URL, root, "vosk_spk.zip")
        return if (File(nested, "final.ext.raw").exists() || File(nested, "mfcc.conf").exists()) nested else root
    }

    private fun downloadAndUnzip(ctx: Context, url: String, root: File, tmpName: String) {
        root.mkdirs()
        val zipFile = File(ctx.cacheDir, tmpName)
        val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body!!.byteStream().use { input ->
                FileOutputStream(zipFile).use { output -> input.copyTo(output) }
            }
        }
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(root, entry.name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        zipFile.delete()
    }

    fun extractSpkVector(voskJson: String): FloatArray? {
        return try {
            val obj = JSONObject(voskJson)
            if (!obj.has("spk")) return null
            val arr = obj.getJSONArray("spk")
            if (arr.length() < 32) return null
            FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
        } catch (_: Exception) {
            null
        }
    }

    fun parseSavedPrint(raw: String): FloatArray? {
        if (raw.isBlank()) return null
        return try {
            val parts = raw.split(",")
            if (parts.size < 32) return null
            FloatArray(parts.size) { i -> parts[i].toFloat() }
        } catch (_: Exception) {
            null
        }
    }

    fun serializePrint(vec: FloatArray): String = vec.joinToString(",")

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-8) (dot / denom).toFloat() else 0f
    }

    fun averageAndNormalize(samples: List<FloatArray>): FloatArray {
        val dim = samples.first().size
        val avg = FloatArray(dim)
        for (s in samples) {
            val norm = sqrt(s.fold(0.0) { acc, v -> acc + v * v }).toFloat().coerceAtLeast(1e-6f)
            for (i in 0 until dim) {
                avg[i] += s[i] / norm
            }
        }
        val finalNorm = sqrt(avg.fold(0.0) { acc, v -> acc + v * v }).toFloat().coerceAtLeast(1e-6f)
        for (i in 0 until dim) avg[i] /= finalNorm
        return avg
    }

    fun matchesSavedVoice(voskJson: String, savedPrint: FloatArray, threshold: Float): Boolean {
        val vec = extractSpkVector(voskJson) ?: return false
        return cosineSimilarity(vec, savedPrint) >= threshold
    }

    fun enrollThreeSamples(
        ctx: Context,
        cancelled: AtomicBoolean,
        onStatus: (String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        Thread {
            var asrModel: Model? = null
            var spkModel: SpeakerModel? = null
            try {
                val asrDir = ensureAsrModelReady(ctx, onStatus)
                if (cancelled.get()) { onComplete(false, "Enrollment cancelled."); return@Thread }
                val spkDir = ensureSpkModelReady(ctx, onStatus)
                if (cancelled.get()) { onComplete(false, "Enrollment cancelled."); return@Thread }

                onStatus("Loading offline voice engine...")
                asrModel = Model(asrDir.absolutePath)
                spkModel = SpeakerModel(spkDir.absolutePath)
                // Let Android release previous SpeechRecognizer mic handle cleanly
                Thread.sleep(450)

                val vectors = mutableListOf<FloatArray>()
                var attempts = 0

                while (vectors.size < 3 && attempts < 7 && !cancelled.get()) {
                    attempts++
                    val idx = vectors.size
                    val phrase = ENROLL_PROMPTS[idx]
                    onStatus("Sample ${idx + 1} of 3 (Listening...)\n\nSpeak clearly:\n\"$phrase\"")
                    val (vec, reason) = recordSingleSample(asrModel, spkModel, cancelled)
                    if (cancelled.get()) {
                        onComplete(false, "Enrollment cancelled.")
                        return@Thread
                    }
                    if (vec != null) {
                        vectors.add(vec)
                        if (vectors.size < 3) {
                            onStatus("Sample ${idx + 1} captured! Get ready for Sample ${idx + 2}...")
                            Thread.sleep(800)
                        }
                    } else {
                        onStatus("$reason\nRetrying Sample ${idx + 1}...")
                        Thread.sleep(1000)
                    }
                }

                if (vectors.size == 3) {
                    val master = averageAndNormalize(vectors)
                    val prefs = Prefs(ctx)
                    prefs.voicePrint = serializePrint(master)
                    prefs.voiceLockEnabled = true
                    onComplete(true, "Voice Lock active! Only your voice will wake JARVIS.")
                } else if (!cancelled.get()) {
                    onComplete(false, "Enrollment failed. Please speak a bit louder in a quiet room.")
                }
            } catch (e: Exception) {
                onComplete(false, "Error: ${e.message ?: "enrollment failed"}")
            } finally {
                try { spkModel?.close() } catch (_: Exception) {}
                try { asrModel?.close() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun recordSingleSample(
        asrModel: Model,
        spkModel: SpeakerModel,
        cancelled: AtomicBoolean
    ): Pair<FloatArray?, String> {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            return null to "Microphone busy."
        }

        var rec: Recognizer? = null
        try {
            rec = Recognizer(asrModel, sampleRate.toFloat(), spkModel)
            val buf = ShortArray(2048)
            var elapsedMs = 0L
            var heardSpeech = false
            var silentMs = 0L
            var noiseFloor = 85.0
            var calChunks = 0
            var maxRms = 0.0
            var capturedVec: FloatArray? = null

            recorder.startRecording()
            while (elapsedMs < 4800L && !cancelled.get()) {
                val read = recorder.read(buf, 0, buf.size)
                if (read <= 0) continue
                val chunkMs = (read * 1000L) / sampleRate
                elapsedMs += chunkMs

                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = buf[i].toInt()
                    sumSq += (v * v).toDouble()
                }
                val rms = sqrt(sumSq / read)
                if (rms > maxRms) maxRms = rms

                if (calChunks < 2) {
                    noiseFloor = (noiseFloor + rms) * 0.5
                    calChunks++
                } else {
                    val thresh = (noiseFloor * 1.45).coerceIn(80.0, 420.0)
                    if (rms > thresh) {
                        heardSpeech = true
                        silentMs = 0L
                    } else {
                        silentMs += chunkMs
                    }
                }

                val isFinal = rec.acceptWaveForm(buf, read)
                if (isFinal) {
                    val v = extractSpkVector(rec.result)
                    if (v != null) capturedVec = v
                }
                if (heardSpeech && silentMs >= 950L && elapsedMs >= 2400L) break
            }

            if (cancelled.get()) return null to "Cancelled."
            val finalVec = capturedVec ?: extractSpkVector(rec.finalResult)
            if (finalVec != null) return finalVec to "OK"
            return if (maxRms < 40.0) {
                null to "No microphone audio detected (mic may be busy)."
            } else {
                null to "Voice was too short — speak the full sentence clearly."
            }
        } catch (e: Exception) {
            return null to "Audio error: ${e.message ?: "retry"}"
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
            try { rec?.close() } catch (_: Exception) {}
        }
    }
}
