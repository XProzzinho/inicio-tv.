package com.geanalves.tvhome

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Ajustes do Jarvis na TV. Ficam só na TV. */
class JarvisConfig(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    var chave: String
        get() = sp.getString("chave", "") ?: ""
        set(v) = sp.edit().putString("chave", v.trim()).apply()

    var modelo: String
        get() = (sp.getString("modelo", null) ?: "").ifBlank { MODELO_PADRAO }
        set(v) = sp.edit().putString("modelo", v.trim()).apply()

    /** Como o Jarvis chama você. */
    var tratamento: String
        get() = (sp.getString("tratamento", null) ?: "").ifBlank { "senhor" }
        set(v) = sp.edit().putString("tratamento", v.trim()).apply()

    /** O botão do microfone do controle abre o Jarvis (precisa da Acessibilidade do Início ligada). */
    var botao: Boolean
        get() = sp.getBoolean("botao", true)
        set(v) = sp.edit().putBoolean("botao", v).apply()

    /** Um botão do controle escolhido em "Aprender botão" (0 = nenhum). */
    var teclaExtra: Int
        get() = sp.getInt("tecla", 0)
        set(v) = sp.edit().putInt("tecla", v).apply()

    var voz: String
        get() = sp.getString("voz", "") ?: ""
        set(v) = sp.edit().putString("voz", v).apply()

    fun ehTeclaDoJarvis(code: Int): Boolean =
        code in TECLAS_MICROFONE || (teclaExtra != 0 && code == teclaExtra)

    companion object {
        const val MODELO_PADRAO = "gemini-3.5-flash-lite"
        /** O botão do microfone manda uma destas, depende do controle. */
        val TECLAS_MICROFONE = setOf(
            android.view.KeyEvent.KEYCODE_SEARCH,
            android.view.KeyEvent.KEYCODE_VOICE_ASSIST,
            android.view.KeyEvent.KEYCODE_ASSIST,
        )
    }
}

/** A voz do Jarvis: o sintetizador do Android, em português do Brasil. */
class JarvisFala(ctx: Context, private val cfg: JarvisConfig) {
    private val main = Handler(Looper.getMainLooper())
    private var pronto = false
    private val fila = ArrayList<Pair<String, () -> Unit>>()
    private val aoTerminar = HashMap<String, () -> Unit>()
    private var n = 0

    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { st ->
        main.post {
            pronto = st == TextToSpeech.SUCCESS
            if (pronto) preparar()
            val q = ArrayList(fila); fila.clear()
            for ((t, cb) in q) if (pronto) falar(t, cb) else cb()
        }
    }

    private fun preparar() {
        tts.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        tts.language = Locale("pt", "BR")
        if (cfg.voz.isNotBlank()) tts.voices?.firstOrNull { it.name == cfg.voz }?.let { tts.voice = it }
        tts.setSpeechRate(1.05f)
        tts.setPitch(0.9f)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = fim(id)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = fim(id)
            override fun onError(id: String, errorCode: Int) = fim(id)
            override fun onStop(id: String, interrupted: Boolean) = fim(id)
        })
    }

    val estaPronto get() = pronto

    fun vozes(): List<String> = if (!pronto) emptyList() else (tts.voices ?: emptySet())
        .filter { it.locale.language == "pt" }
        .sortedWith(compareBy({ it.locale.country != "BR" }, { it.isNetworkConnectionRequired }, { it.name }))
        .map { it.name }

    fun trocarVoz(nome: String) {
        cfg.voz = nome
        if (!pronto) return
        val v = tts.voices?.firstOrNull { it.name == nome }
        if (v != null) tts.voice = v else tts.language = Locale("pt", "BR")
    }

    private fun fim(id: String) { main.post { aoTerminar.remove(id)?.invoke() } }

    fun falar(texto: String, depois: () -> Unit = {}) {
        if (!pronto) { fila.add(texto to depois); return }
        val id = "f${n++}"
        aoTerminar[id] = depois
        if (tts.speak(texto, TextToSpeech.QUEUE_FLUSH, Bundle(), id) != TextToSpeech.SUCCESS) fim(id)
    }

    fun parar() {
        aoTerminar.clear()
        tts.stop()
    }

    fun desligar() {
        aoTerminar.clear()
        tts.stop()
        tts.shutdown()
    }
}

/**
 * O ouvido do Jarvis na TV. Usa o reconhecimento de voz do Android (o do Google, que pega o
 * microfone do controle) quando existe. Se não existir (Google desativado, Fire TV), grava o
 * pedido e manda o áudio direto para o Gemini, que entende a fala sozinho.
 */
class JarvisOuvido(private val ctx: Context) {
    private var sr: SpeechRecognizer? = null
    @Volatile private var gravando = false
    private val main = Handler(Looper.getMainLooper())

    val temReconhecimento get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    /** [aoTexto] com o que foi dito; [aoAudio] com um WAV quando não há reconhecimento; null = não ouviu nada. */
    fun ouvir(
        parcial: (String) -> Unit,
        aoTexto: (String?) -> Unit,
        aoAudio: (ByteArray?) -> Unit,
        erro: (String) -> Unit,
    ) {
        cancelar()
        if (!temReconhecimento) { gravar(aoAudio, erro); return }
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        sr = r
        var acabou = false
        fun fim(b: () -> Unit) {
            if (acabou) return
            acabou = true
            if (sr === r) sr = null
            r.destroy()
            b()
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onPartialResults(p: Bundle?) {
                p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let(parcial)
            }
            override fun onResults(p: Bundle?) {
                val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                fim { aoTexto(t?.takeIf { it.isNotBlank() }) }
            }
            override fun onError(e: Int) {
                fim {
                    when (e) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> aoTexto(null)
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> erro("Estou sem internet para entender a sua voz.")
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> erro("Preciso da permissão do microfone.")
                        // Reconhecimento quebrado nesta TV: tenta pelo Gemini.
                        else -> gravar(aoAudio, erro)
                    }
                }
            }
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pt-BR")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        )
    }

    /** Grava até você parar de falar (1,2 s de silêncio), no máximo 10 s. */
    @SuppressLint("MissingPermission")
    private fun gravar(aoAudio: (ByteArray?) -> Unit, erro: (String) -> Unit) {
        gravando = true
        thread(name = "jarvis-grava") {
            val taxa = 16000
            val min = AudioRecord.getMinBufferSize(taxa, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, taxa, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, taxa))
            } catch (e: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                main.post { erro("Não achei o microfone. Esta TV precisa de um controle com microfone.") }
                return@thread
            }
            val pcm = ByteArrayOutputStream()
            val bloco = ShortArray(taxa / 10) // 100 ms
            var chao = 0.0
            var falou = false
            var silencio = 0
            var n = 0
            rec.startRecording()
            try {
                while (gravando && n < 100) {
                    var got = 0
                    while (got < bloco.size) {
                        val r = rec.read(bloco, got, bloco.size - got)
                        if (r <= 0) break
                        got += r
                    }
                    if (got < bloco.size) break
                    n++
                    var s = 0.0
                    for (v in bloco) s += v.toDouble() * v
                    val rms = sqrt(s / bloco.size)
                    if (n <= 3) { chao = if (n == 1) rms else (chao + rms) / 2; continue }
                    val voz = rms > maxOf(chao * 3, 250.0)
                    if (voz) { falou = true; silencio = 0 } else if (falou) silencio++
                    val bb = ByteBuffer.allocate(bloco.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (v in bloco) bb.putShort(v)
                    pcm.write(bb.array())
                    if (falou && silencio >= 12) break
                    if (!falou && n >= 60) break // 6 s sem ninguém falar
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
            val ok = gravando && falou
            gravando = false
            main.post { aoAudio(if (ok) wav(pcm.toByteArray(), taxa) else null) }
        }
    }

    fun cancelar() {
        gravando = false
        sr?.let { it.cancel(); it.destroy() }
        sr = null
    }

    private fun wav(pcm: ByteArray, taxa: Int): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(taxa).putInt(taxa * 2)
            .putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }
}
