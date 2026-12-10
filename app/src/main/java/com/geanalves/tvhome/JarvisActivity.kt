package com.geanalves.tvhome

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * O Jarvis na TV: abre por cima de qualquer app quando você aperta o microfone do controle,
 * escuta, pergunta ao Gemini, fala a resposta e some sozinho.
 * Aberto com o extra "ajustes" (pelo bloco Jarvis dos ajustes do Início), mostra a configuração.
 */
class JarvisActivity : Activity() {
    private lateinit var cfg: JarvisConfig
    private lateinit var fala: JarvisFala
    private lateinit var ouvido: JarvisOuvido
    private val main = Handler(Looper.getMainLooper())
    private var tom: ToneGenerator? = null

    private lateinit var reator: Reator
    private lateinit var titulo: TextView
    private lateinit var texto: TextView
    private lateinit var dica: TextView
    private var ocupado = false
    private var aprendendo = false
    private var servidor: ServerSocket? = null

    private val fechar = Runnable { if (!isFinishing) finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = JarvisConfig(this)
        fala = JarvisFala(this, cfg)
        ouvido = JarvisOuvido(this)
        tom = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull()
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.argb(110, 0, 0, 0)))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (intent.getBooleanExtra("ajustes", false)) montarAjustes() else { montarConversa(); comecar() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("ajustes", false)) return
        if (!::reator.isInitialized) { montarConversa() }
        // Apertou o microfone de novo: escuta outra vez (interrompe a fala).
        fala.parar()
        ouvido.cancelar()
        ocupado = false
        comecar()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        ouvido.cancelar()
        fala.desligar()
        tom?.release()
        servidor?.let { runCatching { it.close() } }
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (aprendendo && event.action == KeyEvent.ACTION_UP && event.keyCode != KeyEvent.KEYCODE_BACK) {
            aprendendo = false
            cfg.teclaExtra = event.keyCode
            aviso?.text = "Pronto: o botão \"${KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")}\" agora chama o Jarvis."
            return true
        }
        // O microfone com o Jarvis aberto: escuta de novo (quando a Acessibilidade não pegou antes).
        if (::reator.isInitialized && cfg.ehTeclaDoJarvis(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_UP) onNewIntent(Intent(this, JarvisActivity::class.java))
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- Conversa ----------

    private fun montarConversa() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        reator = Reator(this)
        titulo = TextView(this).apply {
            text = "J.A.R.V.I.S."; textSize = 22f; setTextColor(Color.rgb(230, 244, 255))
            typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.2f
        }
        texto = TextView(this).apply {
            textSize = 24f; setTextColor(Color.WHITE); maxLines = 4
            setPadding(0, dp(6), 0, dp(6))
        }
        dica = TextView(this).apply {
            textSize = 14f; setTextColor(Color.rgb(138, 160, 184))
            text = "Microfone: falar de novo  ·  Voltar: fechar"
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titulo); addView(texto); addView(dica)
        }
        val cartao = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(22), dp(36), dp(22))
            background = GradientDrawable().apply {
                cornerRadius = dp(36).toFloat(); setColor(Color.argb(236, 14, 20, 36))
                setStroke(dp(1), Color.argb(90, 90, 216, 255))
            }
            addView(reator, LinearLayout.LayoutParams(dp(120), dp(120)).apply { rightMargin = dp(26) })
            addView(col, LinearLayout.LayoutParams(dp(640), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(FrameLayout(this).apply {
            addView(cartao, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(48) })
        })
        cartao.alpha = 0f; cartao.translationY = 60 * d
        cartao.animate().alpha(1f).translationY(0f).setDuration(300).start()
    }

    private fun estado(m: Reator.Mode, t: String) {
        reator.mode = m
        texto.text = t
    }

    private fun comecar() {
        main.removeCallbacks(fechar)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            estado(Reator.Mode.IDLE, "Preciso da permissão do microfone. Aperte OK em Permitir.")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        ocupado = true
        estado(Reator.Mode.LISTENING, "Pois não, ${cfg.tratamento}?")
        tom?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        main.postDelayed({
            ouvido.ouvir(
                parcial = { texto.text = it },
                aoTexto = { t -> if (t == null) nadaOuvido() else pensar(t, null) },
                aoAudio = { wav -> if (wav == null) nadaOuvido() else pensar(null, wav) },
                erro = { m -> falar(m) },
            )
        }, 200)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (::reator.isInitialized) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) comecar()
            else falar("Sem o microfone eu não consigo te ouvir, ${cfg.tratamento}.")
        }
    }

    private fun nadaOuvido() {
        ocupado = false
        estado(Reator.Mode.IDLE, "Não ouvi nada. Aperte o microfone e fale.")
        main.postDelayed(fechar, 2500)
    }

    private fun pensar(t: String?, wav: ByteArray?) {
        estado(Reator.Mode.THINKING, t ?: "Entendendo…")
        val cerebro = JarvisCerebro(this, cfg)
        thread(name = "jarvis-pensa") {
            val r = try {
                if (t != null) cerebro.perguntarTexto(t) else cerebro.perguntarAudio(wav!!)
            } catch (e: JarvisCerebro.Erro) { e.fala } catch (e: Exception) { "Algo deu errado aqui, ${cfg.tratamento}." }
            main.post { if (!isFinishing) falar(r) }
        }
    }

    private fun falar(r: String) {
        estado(Reator.Mode.SPEAKING, r)
        fala.falar(r) {
            ocupado = false
            if (isFinishing) return@falar
            // Fez uma pergunta: já escuta a resposta.
            if (r.trimEnd().endsWith("?")) comecar()
            else { reator.mode = Reator.Mode.IDLE; main.postDelayed(fechar, 2500) }
        }
    }

    // ---------- Ajustes ----------

    private var aviso: TextView? = null

    private fun montarAjustes() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val branco = Color.rgb(230, 244, 255)
        val fraco = Color.rgb(138, 160, 184)
        val azul = Color.rgb(90, 216, 255)
        fun rotulo(t: String, tam: Float = 15f, cor: Int = branco) = TextView(this).apply {
            text = t; textSize = tam; setTextColor(cor); setPadding(0, dp(4), 0, dp(4))
        }
        fun botao(t: String, acao: () -> Unit) = TextView(this).apply {
            text = t; textSize = 15f; setTextColor(Color.rgb(5, 7, 13)); gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
            val bg = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(azul) }
            background = bg
            isFocusable = true; isClickable = true
            setOnClickListener { acao() }
            setOnFocusChangeListener { v, f ->
                bg.setColor(if (f) Color.WHITE else azul)
                v.animate().scaleX(if (f) 1.08f else 1f).scaleY(if (f) 1.08f else 1f).setDuration(120).start()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(6), dp(12), dp(6)) }
        }

        val esq = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        esq.addView(rotulo("Jarvis", 26f, azul).apply { typeface = Typeface.DEFAULT_BOLD })
        esq.addView(rotulo("Aperte o botão do microfone do controle e fale.", 16f, fraco))
        val status = rotulo("", 16f)
        esq.addView(status)
        fun atualizar() {
            val acess = acessibilidadeLigada()
            val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            status.text = buildString {
                append(if (cfg.chave.isNotBlank()) "✅ Chave do Gemini salva\n" else "❌ Falta a chave do Gemini\n")
                append(if (mic) "✅ Microfone liberado\n" else "❌ Falta liberar o microfone\n")
                append(if (acess) "✅ Botão do microfone em qualquer app" else "⚠️ Ligue \"Início - volume em número\" na Acessibilidade para o botão do microfone funcionar em qualquer app")
            }
        }
        atualizar()

        esq.addView(rotulo("Chave do Gemini (ou use o celular pelo QR ao lado):", 14f, fraco))
        val campo = EditText(this).apply {
            setText(cfg.chave); hint = "Cole a chave"; setTextColor(branco); setHintTextColor(fraco)
            setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        esq.addView(campo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        aviso = rotulo("", 15f, azul)
        val linha1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val primeiro = botao("Salvar e testar") {
            cfg.chave = campo.text.toString()
            aviso?.text = "Testando…"
            thread {
                val m = try { JarvisCerebro(this, cfg).testar() } catch (e: JarvisCerebro.Erro) { e.fala } catch (e: Exception) { "Erro: ${e.message}" }
                main.post { aviso?.text = m; atualizar() }
            }
        }
        linha1.addView(primeiro)
        linha1.addView(botao("Microfone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2) })
        linha1.addView(botao("Acessibilidade") {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Throwable) {
                aviso?.text = "Esta TV não abre a tela de Acessibilidade por aqui."
            }
        })
        esq.addView(linha1)
        val linha2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        linha2.addView(botao("Ouvir a voz") { fala.falar("Boa noite, ${cfg.tratamento}. Todos os sistemas operacionais.") })
        linha2.addView(botao("Trocar voz") {
            val vozes = fala.vozes()
            if (vozes.isEmpty()) { aviso?.text = "Nenhuma voz em português instalada."; return@botao }
            val i = (vozes.indexOf(cfg.voz) + 1) % vozes.size
            fala.trocarVoz(vozes[i])
            aviso?.text = "Voz ${i + 1} de ${vozes.size}"
            fala.falar("Esta é a voz ${i + 1}.")
        })
        linha2.addView(botao("Aprender botão") {
            aprendendo = true
            aviso?.text = "Aperte o botão do controle que vai chamar o Jarvis…"
        })
        esq.addView(linha2)
        val linha3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val alternar = botao("") {}
        fun rotuloBotao() { alternar.text = "Microfone abre o Jarvis: " + if (cfg.botao) "SIM" else "NÃO" }
        rotuloBotao()
        alternar.setOnClickListener { cfg.botao = !cfg.botao; rotuloBotao() }
        linha3.addView(alternar)
        linha3.addView(botao("Testar o Jarvis") {
            startActivity(Intent(this, JarvisActivity::class.java))
        })
        esq.addView(linha3)
        esq.addView(aviso)

        // QR: o celular abre uma página na TV e cola a chave por lá.
        val dir = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val qr = ImageView(this)
        val legenda = rotulo("Aponte a câmera do celular\n(mesmo Wi-Fi da TV)", 13f, fraco).apply { gravity = Gravity.CENTER }
        dir.addView(qr, LinearLayout.LayoutParams(dp(190), dp(190)))
        dir.addView(legenda)
        iniciarServidor { url ->
            if (url == null) { legenda.text = "Sem Wi-Fi: digite a chave no campo." ; return@iniciarServidor }
            qr.setImageBitmap(qrCode(url, dp(190)))
            legenda.text = "Aponte a câmera do celular\n(mesmo Wi-Fi da TV)\n$url"
        }
        aoChaveRecebida = { chave ->
            cfg.chave = chave
            campo.setText(chave)
            aviso?.text = "Chave recebida do celular!"
            atualizar()
        }

        val cartao = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(32), dp(24), dp(32), dp(24))
            background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(Color.argb(245, 14, 20, 36)) }
            addView(esq, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(dir, LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(20) })
        }
        // Cabe na tela da TV (960 dp de largura numa TV Full HD).
        val largura = minOf(resources.configuration.screenWidthDp - 48, 1000)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(FrameLayout(this@JarvisActivity).apply {
                addView(cartao, FrameLayout.LayoutParams(dp(largura), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            })
        })
        // Sem abrir o teclado sozinho: o foco começa no primeiro botão.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        primeiro.post { primeiro.requestFocus() }
    }

    private fun acessibilidadeLigada(): Boolean {
        val lista = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return lista.contains("$packageName/") && lista.contains("VolumeService")
    }

    private fun qrCode(url: String, tam: Int): Bitmap {
        val m = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, tam, tam, mapOf(com.google.zxing.EncodeHintType.MARGIN to 1))
        val px = IntArray(tam * tam) { if (m[it % tam, it / tam]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, tam, tam, Bitmap.Config.ARGB_8888)
    }

    private var aoChaveRecebida: ((String) -> Unit)? = null

    /**
     * Uma página minúscula servida pela TV, só enquanto esta tela está aberta, num endereço com
     * um código aleatório: o celular abre pelo QR e cola a chave (digitar com o controle é sofrido).
     */
    private fun iniciarServidor(pronto: (String?) -> Unit) {
        val ip = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        if (ip == null) { pronto(null); return }
        val codigo = (1..6).map { "abcdefghjkmnpqrstuvwxyz23456789".random() }.joinToString("")
        val s = try { ServerSocket(0) } catch (e: Exception) { pronto(null); return }
        servidor = s
        pronto("http://$ip:${s.localPort}/$codigo")
        thread(name = "jarvis-chave") {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                try {
                    c.soTimeout = 10_000
                    val ent = c.getInputStream().bufferedReader()
                    val linha = ent.readLine() ?: continue
                    var tam = 0
                    while (true) {
                        val h = ent.readLine() ?: break
                        if (h.isEmpty()) break
                        if (h.lowercase().startsWith("content-length:")) tam = h.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                    val certo = linha.split(' ').getOrNull(1)?.trimStart('/')?.substringBefore('?') == codigo
                    val html = if (!certo) {
                        "<h2>Endereço errado. Leia o QR de novo na TV.</h2>"
                    } else if (linha.startsWith("POST") && tam in 1..2000) {
                        val corpo = CharArray(tam).also { var lido = 0; while (lido < tam) { val n = ent.read(it, lido, tam - lido); if (n < 0) break; lido += n } }
                        val chave = URLDecoder.decode(String(corpo).substringAfter("chave=").substringBefore('&'), "UTF-8").trim()
                        if (chave.length in 20..200) {
                            main.post { aoChaveRecebida?.invoke(chave) }
                            "<h2>✅ Chave salva na TV!</h2><p>Pode fechar esta página.</p>"
                        } else "<h2>Essa chave parece incompleta.</h2><a href=''>Tentar de novo</a>"
                    } else {
                        "<h2>Jarvis da TV</h2><p>Cole aqui a chave do Gemini (do aistudio.google.com):</p>" +
                            "<form method='POST'><input name='chave' autocomplete='off' style='width:100%;font-size:18px;padding:10px'>" +
                            "<p><button style='font-size:18px;padding:10px 24px'>Mandar para a TV</button></p></form>"
                    }
                    val pagina = "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width'>" +
                        "<title>Jarvis</title></head><body style='font-family:sans-serif;background:#0E1424;color:#E6F4FF;padding:20px'>$html</body></html>"
                    val b = pagina.toByteArray()
                    c.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(b); flush()
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { c.close() }
                }
            }
        }
    }
}
