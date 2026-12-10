package com.geanalves.tvhome

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * O cérebro do Jarvis na TV: manda o pedido (texto ou áudio) para o Google Gemini,
 * faz o que ele pedir na TV e devolve o que o Jarvis vai falar.
 */
class JarvisCerebro(private val ctx: Context, private val cfg: JarvisConfig) {
    class Erro(val fala: String) : Exception(fala)

    private val prefs = Prefs(ctx)
    private val main = Handler(Looper.getMainLooper())

    companion object {
        /** A conversa recente, para ele lembrar do que acabou de ser dito (some depois de 5 min). */
        private val historico = ArrayList<JSONObject>()
        private var ultimaVez = 0L

        fun norm(s: String): String =
            Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9 ]"), "").trim()
    }

    fun perguntarTexto(texto: String): String =
        perguntar(JSONArray().put(JSONObject().put("text", texto)), texto)

    fun perguntarAudio(wav: ByteArray): String = perguntar(
        JSONArray()
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text", "(O pedido está no áudio acima. Responda ao que a pessoa falou.)")),
        null,
    )

    @Synchronized
    private fun perguntar(partes: JSONArray, texto: String?): String {
        val t = cfg.tratamento
        synchronized(historico) {
            if (System.currentTimeMillis() - ultimaVez > 5 * 60_000) historico.clear()
            ultimaVez = System.currentTimeMillis()
        }
        if (cfg.chave.isBlank())
            return "${t.replaceFirstChar { it.uppercase() }}, ainda não tenho a chave do Gemini. Abra os ajustes do Início e escolha Jarvis."
        val user = JSONObject().put("role", "user").put("parts", partes)
        val turno = ArrayList<JSONObject>(synchronized(historico) { ArrayList(historico) }).apply { add(user) }
        repeat(5) {
            val c = gerar(turno)
            val conteudo = c.optJSONObject("content") ?: throw Erro("Prefiro não responder isso, $t.")
            val ps = conteudo.optJSONArray("parts") ?: JSONArray()
            val chamadas = (0 until ps.length()).mapNotNull { ps.getJSONObject(it).optJSONObject("functionCall") }
            if (chamadas.isEmpty()) {
                val fala = (0 until ps.length())
                    .filter { !ps.getJSONObject(it).optBoolean("thought") }
                    .joinToString(" ") { ps.getJSONObject(it).optString("text") }
                    .replace(Regex("[*_#`>]+"), "").replace(Regex("\\s+"), " ").trim()
                    .ifBlank { "Feito, $t." }
                synchronized(historico) {
                    // O áudio não fica no histórico (pesado): fica só a resposta.
                    if (texto != null) historico.add(user)
                    else historico.add(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "(pedido falado)"))))
                    historico.add(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", fala))))
                    while (historico.size > 16) historico.removeAt(0)
                }
                return fala
            }
            turno.add(conteudo)
            val respostas = JSONArray()
            for (ch in chamadas) {
                val nome = ch.optString("name")
                val r = executar(nome, ch.optJSONObject("args") ?: JSONObject())
                val fr = JSONObject().put("name", nome).put("response", r)
                if (ch.has("id")) fr.put("id", ch.getString("id"))
                respostas.put(JSONObject().put("functionResponse", fr))
            }
            turno.add(JSONObject().put("role", "user").put("parts", respostas))
        }
        return "Pronto, $t."
    }

    private fun gerar(conteudos: List<JSONObject>): JSONObject {
        val corpo = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sistema()))))
            .put("contents", JSONArray(conteudos))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", funcoes())))
            .put("generationConfig", JSONObject().put("temperature", 0.8).put("maxOutputTokens", 1024))
        val r = http("models/${cfg.modelo}:generateContent", corpo.toString())
        return r.optJSONArray("candidates")?.optJSONObject(0) ?: throw Erro("Prefiro não responder isso, ${cfg.tratamento}.")
    }

    /** Para a tela de ajustes conferir a chave. */
    fun testar(): String {
        val corpo = JSONObject().put("contents", JSONArray().put(
            JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Responda só: ok")))))
        http("models/${cfg.modelo}:generateContent", corpo.toString())
        return "Chave funcionando (${cfg.modelo})."
    }

    private fun http(caminho: String, corpo: String?): JSONObject {
        val c = URL("https://generativelanguage.googleapis.com/v1beta/$caminho").openConnection() as HttpURLConnection
        val t = cfg.tratamento
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 45_000
            c.setRequestProperty("x-goog-api-key", cfg.chave)
            if (corpo != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(corpo.toByteArray()) }
            }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(txt).getJSONObject("error").optString("message") }.getOrDefault("")
                throw Erro(when (code) {
                    400 -> if (msg.contains("API key", true)) "A chave do Gemini não é válida, $t. Confira nos ajustes do Jarvis."
                           else "O Gemini não entendeu o pedido, $t."
                    401, 403 -> "A chave do Gemini foi recusada, $t."
                    404 -> "O modelo ${cfg.modelo} não existe mais, $t. Troque nos ajustes do Jarvis."
                    429 -> "Atingimos o limite gratuito do Gemini por agora, $t. Tente daqui a um minuto."
                    else -> "Os servidores do Gemini estão com problema, $t."
                })
            }
            return JSONObject(txt)
        } catch (e: Erro) {
            throw e
        } catch (e: java.io.IOException) {
            throw Erro("Estou sem internet, $t.")
        } finally {
            c.disconnect()
        }
    }

    private fun sistema(): String {
        val agora = Date()
        val dia = SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", Locale("pt", "BR")).format(agora)
        val hora = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(agora)
        val apps = AppRepo.load(ctx).filter { it.pkg != ctx.packageName }.joinToString(", ") { it.label }.take(1500)
        val perfil = prefs.nome(prefs.perfil)
        val t = cfg.tratamento
        return buildString {
            appendLine("Você é o JARVIS, o assistente do estilo do Homem de Ferro: um mordomo digital elegante, leal, educado e com humor seco. Fala português do Brasil e trata o usuário por \"$t\".")
            appendLine("Você mora na TV da sala, dentro do Início TV (a tela inicial). O que você responde é FALADO em voz alta: responda curto (uma a três frases), sem emojis, listas, markdown ou links, com números e horas do jeito que se fala.")
            appendLine("Quando o pedido for uma ação na TV, CHAME a função em vez de explicar: abrir apps, procurar canal, filme ou série no Lumi TV, YouTube, volume, mudo, brilho, recado na tela, anotar, tela de descanso. Depois de agir, confirme em poucas palavras.")
            appendLine("O Lumi TV é o app de TV ao vivo e de filmes e séries desta TV: para \"bota no canal X\", \"quero ver o filme Y\", use buscar_no_lumi.")
            appendLine("Não invente fatos atuais (notícias, placares, preços, clima de agora): diga que não tem isso ao vivo.")
            appendLine()
            appendLine("Agora: $dia, $hora. Cidade: Pirapora, MG.")
            appendLine("Perfil em uso no Início: $perfil.")
            appendLine("Apps instalados: $apps")
            appendLine()
            appendLine("Anotações guardadas (sua memória):")
            val notas = notas()
            appendLine(if (notas.isEmpty()) "(nenhuma)" else notas.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n"))
        }
    }

    // ---------- Funções que o Gemini pode chamar ----------

    private fun funcoes(): JSONArray {
        fun fn(nome: String, desc: String, vararg p: Triple<String, String, String>, obrig: List<String> = p.map { it.first }) =
            JSONObject().put("name", nome).put("description", desc).apply {
                if (p.isNotEmpty()) {
                    val props = JSONObject()
                    for ((n, tipo, d) in p) props.put(n, JSONObject().put("type", tipo).put("description", d))
                    put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(obrig)))
                }
            }
        fun p(n: String, t: String, d: String) = Triple(n, t, d)
        return JSONArray()
            .put(fn("abrir_app", "Abre um aplicativo da TV pelo nome (YouTube, Netflix, Prime Video, Lumi TV, Globoplay...).",
                p("nome", "string", "nome do app")))
            .put(fn("buscar_no_lumi", "Procura um canal de TV ao vivo, filme ou série no app Lumi TV e abre a busca.",
                p("busca", "string", "nome do canal, filme ou série"),
                p("tipo", "string", "\"canal\" para TV ao vivo, \"filme\" para filmes e séries")))
            .put(fn("youtube", "Procura um vídeo, música ou canal no YouTube da TV.",
                p("busca", "string", "o que procurar")))
            .put(fn("volume", "Muda o volume da TV.", p("nivel", "integer", "de 0 a 100")))
            .put(fn("mudo", "Tira ou põe o som no mudo.", p("ligar", "boolean", "true para mudo, false para voltar o som")))
            .put(fn("brilho", "Muda o brilho da tela (o véu escuro do Início).", p("nivel", "integer", "de 10 a 100")))
            .put(fn("recado_na_tela", "Põe um recado/lembrete na tela inicial do Início, no perfil em uso.",
                p("texto", "string", "o recado, curto"),
                p("dia", "string", "\"hoje\", \"amanha\" ou uma data AAAA-MM-DD")))
            .put(fn("anotar", "Guarda uma anotação na memória do Jarvis.", p("texto", "string", "o que anotar")))
            .put(fn("apagar_anotacao", "Apaga uma anotação da memória pelo número.", p("numero", "integer", "número na lista, começa em 1")))
            .put(fn("tela_de_descanso", "Volta para o Início e mostra a tela de descanso (relógio e céu)."))
            .put(fn("ir_para_inicio", "Volta para a tela inicial (Início)."))
    }

    private fun ok(m: String) = JSONObject().put("resultado", m)
    private fun falhou(m: String) = JSONObject().put("erro", m)

    private fun abrir(i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Throwable) { false }

    /** Algumas coisas só podem ser feitas na thread da tela. */
    private fun naTela(b: () -> Unit) {
        val fim = CountDownLatch(1)
        main.post { try { b() } finally { fim.countDown() } }
        fim.await(3, TimeUnit.SECONDS)
    }

    private fun executar(nome: String, a: JSONObject): JSONObject = try {
        when (nome) {
            "abrir_app" -> abrirApp(a.optString("nome"))
            "buscar_no_lumi" -> lumi(a.optString("busca"), a.optString("tipo"))
            "youtube" -> youtube(a.optString("busca"))
            "volume" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val n = a.optInt("nivel", 30).coerceIn(0, 100)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (n * max + 50) / 100, AudioManager.FLAG_SHOW_UI)
                ok("volume em $n")
            }
            "mudo" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (a.optBoolean("ligar", true)) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                ok(if (a.optBoolean("ligar", true)) "no mudo" else "som de volta")
            }
            "brilho" -> {
                var n = 0
                naTela { n = Brilho.aplicar(ctx, a.optInt("nivel", 100)) }
                ok("brilho em $n%")
            }
            "recado_na_tela" -> recado(a.optString("texto"), a.optString("dia", "hoje"))
            "anotar" -> { val n = addNota(a.optString("texto")); ok("anotação $n guardada") }
            "apagar_anotacao" -> apagarNota(a.optInt("numero"))?.let { ok("apagada: $it") } ?: falhou("não existe essa anotação")
            "tela_de_descanso" -> if (abrir(Intent(ctx, MainActivity::class.java).putExtra("abrir", "descanso"))) ok("tela de descanso") else falhou("não deu")
            "ir_para_inicio" -> if (abrir(Intent(ctx, MainActivity::class.java))) ok("no Início") else falhou("não deu")
            else -> falhou("função desconhecida")
        }
    } catch (e: Exception) {
        falhou("erro: ${e.message}")
    }

    private fun abrirApp(nome: String): JSONObject {
        val q = norm(nome)
        if (q.isBlank()) return falhou("faltou o nome do app")
        val apps = AppRepo.load(ctx).filter { it.pkg != ctx.packageName }
        val melhor = apps.minByOrNull { nota(norm(it.label), q) } ?: return falhou("nenhum app")
        if (nota(norm(melhor.label), q) > 3 + q.length / 3) return falhou("não achei o app \"$nome\"")
        if (!abrir(Intent(melhor.intent))) return falhou("não abriu")
        prefs.marcarUso(melhor.pkg)
        return ok("abri ${melhor.label}")
    }

    private fun nota(a: String, q: String): Int = when {
        a == q -> 0
        a.startsWith(q) || q.startsWith(a) -> 1
        a.contains(q) || q.contains(a) -> 2
        else -> 3 + lev(a, q)
    }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var ant = d[0]; d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, ant + if (a[i - 1] == b[j - 1]) 0 else 1)
                ant = t
            }
        }
        return d[b.length]
    }

    private fun lumi(busca: String, tipo: String): JSONObject {
        val i = Intent().setClassName("com.geanalves.tvonline", "com.geanalves.tvonline.IptvActivity")
            .putExtra("busca", busca)
        if (norm(tipo).startsWith("filme") || norm(tipo).startsWith("serie")) i.putExtra("modo", "vod")
        return if (abrir(i)) ok("procurando \"$busca\" no Lumi TV") else falhou("o Lumi TV não está instalado")
    }

    private fun youtube(q: String): JSONObject {
        for (pkg in listOf("com.google.android.youtube.tv", "com.amazon.firetv.youtube", "com.google.android.youtube")) {
            val i = Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, q).putExtra("query", q)
            if (i.resolveActivity(ctx.packageManager) != null && abrir(i)) return ok("procurando \"$q\" no YouTube")
        }
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
        return if (abrir(web)) ok("abri o YouTube com \"$q\"") else falhou("o YouTube não está instalado")
    }

    private fun recado(texto: String, dia: String): JSONObject {
        val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val c = Calendar.getInstance()
        val data = when (norm(dia)) {
            "", "hoje" -> iso.format(c.time)
            "amanha" -> { c.add(Calendar.DAY_OF_MONTH, 1); iso.format(c.time) }
            else -> runCatching { iso.format(iso.parse(dia)!!) }.getOrElse { iso.format(c.time) }
        }
        Lembretes.adicionar(ctx, texto, prefs.perfil, data)
        naTela { Lembretes.aoMudar?.invoke() }
        return ok("recado na tela para ${Lembretes.quando(data)}")
    }

    // ---------- Memória (anotações) ----------

    private val sp = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    private fun notas(): List<String> {
        val a = JSONArray(sp.getString("notas", "[]"))
        return (0 until a.length()).map { a.getString(it) }
    }

    private fun addNota(t: String): Int {
        val a = JSONArray(sp.getString("notas", "[]")).put(t)
        while (a.length() > 100) a.remove(0)
        sp.edit().putString("notas", a.toString()).apply()
        return a.length()
    }

    private fun apagarNota(n: Int): String? {
        val a = JSONArray(sp.getString("notas", "[]"))
        if (n < 1 || n > a.length()) return null
        val t = a.getString(n - 1)
        a.remove(n - 1)
        sp.edit().putString("notas", a.toString()).apply()
        return t
    }
}
