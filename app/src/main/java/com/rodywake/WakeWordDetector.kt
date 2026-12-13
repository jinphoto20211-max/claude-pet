package com.rodywake

import android.content.Context
import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

class WakeWordDetector(
    private val context: Context,
    keywordFile: String,
    private val threshold: Float = 0.30f
) {
    private val env = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession
    private val vadSession: OrtSession
    private val kwSession: OrtSession
    private val kwWindowSize: Int

    private val melBuffer = ArrayDeque<FloatArray>()
    private val embHistory = ArrayDeque<FloatArray>()

    private var vadH = FloatArray(128)
    private var vadC = FloatArray(128)
    private var speechActive = false
    private var vadHangover = 0
    private var lastDetectTime = 0L
    private var consecutiveHits = 0

    init {
        val opts = OrtSession.SessionOptions()
        melSession = env.createSession(loadAsset("melspectrogram.onnx"), opts)
        embSession = env.createSession(loadAsset("embedding_model.onnx"), opts)
        vadSession = env.createSession(loadAsset("silero_vad.onnx"), opts)
        kwSession = env.createSession(loadAsset(keywordFile), opts)

        val info = kwSession.inputInfo.values.firstOrNull()?.info as? TensorInfo
        val shape = info?.shape
        kwWindowSize = if (shape != null && shape.size >= 2 && shape[1] > 0) shape[1].toInt() else 16
        repeat(kwWindowSize) { embHistory.addLast(FloatArray(96)) }
    }

    private fun loadAsset(name: String): ByteArray {
        return context.assets.open(name).use { it.readBytes() }
    }

    fun reset() {
        melBuffer.clear()
        embHistory.clear()
        repeat(kwWindowSize) { embHistory.addLast(FloatArray(96)) }
        vadH.fill(0f)
        vadC.fill(0f)
        speechActive = false
        vadHangover = 0
        consecutiveHits = 0
    }

    fun processChunk(pcm16: ShortArray): Float? {
        val chunk = FloatArray(pcm16.size) { i -> pcm16[i] / 32768.0f }

        val vadProb = runVad(chunk)
        if (vadProb > 0.5f) {
            speechActive = true
            vadHangover = 12
        } else if (speechActive) {
            vadHangover -= 1
            if (vadHangover <= 0) speechActive = false
        }

        val melInputName = melSession.inputNames.first()
        val melTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chunk), longArrayOf(1, chunk.size.toLong()))
        val melOutFloats: FloatArray
        melTensor.use {
            melSession.run(mapOf(melInputName to it)).use { res ->
                val outTensor = res.get(0) as OnnxTensor
                val fb = outTensor.floatBuffer
                melOutFloats = FloatArray(fb.remaining())
                fb.get(melOutFloats)
            }
        }

        for (i in melOutFloats.indices) {
            melOutFloats[i] = melOutFloats[i] / 10.0f + 2.0f
        }
        for (j in 0 until 5) {
            val frame = FloatArray(32)
            System.arraycopy(melOutFloats, j * 32, frame, 0, 32)
            melBuffer.addLast(frame)
        }

        var maxScore: Float? = null
        while (melBuffer.size >= 76) {
            val flatMel = FloatArray(76 * 32)
            val iter = melBuffer.iterator()
            for (r in 0 until 76) {
                val row = iter.next()
                System.arraycopy(row, 0, flatMel, r * 32, 32)
            }

            val embInputName = embSession.inputNames.first()
            val embTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(flatMel), longArrayOf(1, 76, 32, 1))
            val embVec = FloatArray(96)
            embTensor.use {
                embSession.run(mapOf(embInputName to it)).use { res ->
                    val outTensor = res.get(0) as OnnxTensor
                    val fb = outTensor.floatBuffer
                    fb.get(embVec, 0, minOf(96, fb.remaining()))
                }
            }

            embHistory.removeFirst()
            embHistory.addLast(embVec)

            val flatEmb = FloatArray(kwWindowSize * 96)
            var idx = 0
            for (v in embHistory) {
                System.arraycopy(v, 0, flatEmb, idx * 96, 96)
                idx++
            }

            val kwInputName = kwSession.inputNames.first()
            val kwTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(flatEmb), longArrayOf(1, kwWindowSize.toLong(), 96))
            val score: Float
            kwTensor.use {
                kwSession.run(mapOf(kwInputName to it)).use { res ->
                    val outTensor = res.get(0) as OnnxTensor
                    score = outTensor.floatBuffer.get(0)
                }
            }

            if (maxScore == null || score > maxScore) maxScore = score

            val now = System.currentTimeMillis()
            if (speechActive && score > threshold) {
                consecutiveHits++
                if (consecutiveHits >= 2 && (now - lastDetectTime > 3500L)) {
                    lastDetectTime = now
                    consecutiveHits = 0
                    repeat(8) { if (melBuffer.isNotEmpty()) melBuffer.removeFirst() }
                    return score
                }
            } else {
                consecutiveHits = 0
            }

            repeat(8) { if (melBuffer.isNotEmpty()) melBuffer.removeFirst() }
        }

        return if (maxScore != null && maxScore > 0.05f) -maxScore else null
    }

    private fun runVad(chunk: FloatArray): Float {
        return try {
            val inTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chunk), longArrayOf(1, chunk.size.toLong()))
            val srTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16000L)), longArrayOf())
            val hTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(vadH), longArrayOf(2, 1, 64))
            val cTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(vadC), longArrayOf(2, 1, 64))

            inTensor.use { iT ->
                srTensor.use { sT ->
                    hTensor.use { hT ->
                        cTensor.use { cT ->
                            vadSession.run(mapOf("input" to iT, "sr" to sT, "h" to hT, "c" to cT)).use { res ->
                                val outT = res.get("output").orElse(null) as? OnnxTensor
                                val hnT = res.get("hn").orElse(null) as? OnnxTensor
                                val cnT = res.get("cn").orElse(null) as? OnnxTensor
                                hnT?.floatBuffer?.get(vadH)
                                cnT?.floatBuffer?.get(vadC)
                                outT?.floatBuffer?.get(0) ?: 0f
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            0f
        }
    }

    fun close() {
        melSession.close()
        embSession.close()
        vadSession.close()
        kwSession.close()
    }
}
