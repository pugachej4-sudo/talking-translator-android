package com.talk.translator

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/** Офлайн-распознавание речи Whisper через sherpa-onnx. Подключается только если сборка скачала sherpa-onnx. */
class WhisperImpl : OfflineAsr {
    private var rec: OfflineRecognizer? = null

    override fun load(modelDir: String, lang: String): Boolean {
        val d = File(modelDir)
        val enc = d.walkTopDown().firstOrNull { it.isFile && it.name.endsWith("encoder.int8.onnx") } ?: return false
        val dec = d.walkTopDown().firstOrNull { it.isFile && it.name.endsWith("decoder.int8.onnx") } ?: return false
        val tok = d.walkTopDown().firstOrNull { it.isFile && it.name.endsWith("tokens.txt") } ?: return false
        val whisper = OfflineWhisperModelConfig(
            encoder = enc.absolutePath,
            decoder = dec.absolutePath,
            language = lang,
            task = "transcribe"
        )
        val mc = OfflineModelConfig(
            whisper = whisper,
            tokens = tok.absolutePath,
            numThreads = minOf(6, Runtime.getRuntime().availableProcessors()),
            debug = false,
            provider = "cpu"
        )
        try { rec?.release() } catch (e: Throwable) { }
        rec = OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(modelConfig = mc))
        return true
    }

    override fun transcribe(samples: FloatArray): String {
        val r = rec ?: return ""
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, 16000)
            r.decode(s)
            return r.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    override fun release() {
        try { rec?.release() } catch (e: Throwable) { }
        rec = null
    }
}
