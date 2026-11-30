package com.talk.translator

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Служба распознавания речи в ОТДЕЛЬНОМ процессе (:asr).
 * Если модель упадёт или не хватит памяти, закроется только этот процесс, а не всё приложение.
 * Сообщения: 1 — загрузить модель, 2 — распознать файл с аудио, 3 — освободить память.
 */
class AsrService : Service() {
    private var engine: OfflineAsr? = null
    private lateinit var worker: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("asr-worker")
        worker.start()
        messenger = Messenger(object : Handler(worker.looper) {
            override fun handleMessage(msg: Message) { handle(msg) }
        })
    }

    override fun onBind(intent: Intent?): IBinder? = messenger.binder

    override fun onDestroy() {
        try { engine?.release() } catch (e: Throwable) { }
        worker.quitSafely()
        super.onDestroy()
    }

    private fun engine(): OfflineAsr {
        engine?.let { return it }
        val e = Class.forName("com.talk.translator.WhisperImpl").getDeclaredConstructor().newInstance() as OfflineAsr
        engine = e
        return e
    }

    private fun reply(msg: Message, text: String, err: String?, ms: Long) {
        val r = Message.obtain(null, 10, msg.arg1, 0)
        val b = Bundle()
        b.putString("text", text)
        if (err != null) b.putString("err", err)
        b.putLong("ms", ms)
        r.data = b
        try { msg.replyTo?.send(r) } catch (e: Exception) { }
    }

    private fun handle(msg: Message) {
        val t0 = System.currentTimeMillis()
        val d = msg.data
        try {
            when (msg.what) {
                1 -> {
                    val ok = engine().load(d.getString("dir") ?: "", d.getString("lang") ?: "", d.getInt("max", 1))
                    reply(msg, "", if (ok) null else "файлы модели не найдены или повреждены (скачайте модель заново)", System.currentTimeMillis() - t0)
                }
                2 -> {
                    val bytes = File(d.getString("path") ?: "").readBytes()
                    val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    val samples = FloatArray(fb.remaining())
                    fb.get(samples)
                    val text = engine().transcribe(samples, d.getString("lang") ?: "")
                    reply(msg, text, null, System.currentTimeMillis() - t0)
                }
                3 -> {
                    try { engine?.release() } catch (e: Throwable) { }
                    reply(msg, "", null, 0L)
                }
            }
        } catch (e: Throwable) {
            reply(msg, "", e.javaClass.simpleName + ": " + e.message, System.currentTimeMillis() - t0)
        }
    }
}
