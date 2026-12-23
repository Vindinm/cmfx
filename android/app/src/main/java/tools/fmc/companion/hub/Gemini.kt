package tools.fmc.companion.hub

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.BuildConfig
import tools.fmc.companion.SecureStore
import tools.fmc.companion.hubkit.ChatsProto
import tools.fmc.companion.hubkit.GeminiProto
import java.net.HttpURLConnection
import java.net.URL

/** Keys: one typed in the app (SecureStore) wins; else the one built in (CI secrets). iOS: Secrets. */
object Secrets {
    private fun store() = SecureStore(Hub.context)
    private fun get(k: String, built: String) = store()[k]?.takeIf { it.isNotEmpty() } ?: built
    var spotifyClient: String
        get() = get("spotify-client", BuildConfig.SPOTIFY_CLIENT_ID)
        set(v) { store()["spotify-client"] = v.ifEmpty { null } }
    var geminiKey: String
        get() = get("gemini-key", BuildConfig.GEMINI_KEY)
        set(v) { store()["gemini-key"] = v.ifEmpty { null } }
    var googleClient: String
        get() = get("google-client", BuildConfig.GOOGLE_CLIENT_ID)
        set(v) { store()["google-client"] = v.ifEmpty { null } }
    val spotifyBuilt get() = BuildConfig.SPOTIFY_CLIENT_ID.isNotEmpty()
    val geminiBuilt get() = BuildConfig.GEMINI_KEY.isNotEmpty()
    val googleBuilt get() = BuildConfig.GOOGLE_CLIENT_ID.isNotEmpty()
}

// Universal OpenAI-compatible watch assistant with on-watch RU / Translit toggle.
// Key formats in CMFX API key field:
//   1) Just key:          gsk_... (Groq), sk-... (DeepSeek), sk-or-... (OpenRouter), sk-proj-... (OpenAI), AIza... (Gemini)
//   2) Key + model:       gsk_...|openai/gpt-oss-20b
//   3) Custom endpoint:   https://api.example.com/v1|your-key|model-id

object Gemini : WatchService {
    override val app = "Gemini"

    private enum class Provider { GROQ, DEEPSEEK, OPENROUTER, OPENAI, GEMINI, CUSTOM }

    private data class Config(
        val provider: Provider,
        val name: String,
        val baseUrl: String,
        val checkUrl: String,
        val key: String,
        val customModel: String?,
        val defaultApiModel: String
    )

    private fun detectProvider(key: String): Provider = when {
        key.startsWith("gsk_") -> Provider.GROQ
        key.startsWith("sk-or-") -> Provider.OPENROUTER
        key.startsWith("AIza") -> Provider.GEMINI
        key.startsWith("sk-proj-") -> Provider.OPENAI
        key.startsWith("sk-") -> Provider.DEEPSEEK
        else -> Provider.GROQ
    }

    private fun config(): Config {
        val raw = runCatching { Secrets.geminiKey }.getOrDefault("").trim()
        val parts = raw.split("|").map { it.trim() }.filter { it.isNotEmpty() }

        if (parts.size >= 2 && parts[0].startsWith("http", ignoreCase = true)) {
            val cleanUrl = parts[0].trimEnd('/').removeSuffix("/chat/completions").trimEnd('/')
            val customModel = parts.getOrNull(2)
            return Config(
                provider = Provider.CUSTOM,
                name = "Custom",
                baseUrl = cleanUrl,
                checkUrl = "$cleanUrl/models",
                key = parts[1],
                customModel = customModel,
                defaultApiModel = customModel ?: "gpt-4o-mini"
            )
        }

        val key = parts.getOrNull(0) ?: ""
        val customModel = parts.getOrNull(1)
        return when (val p = detectProvider(key)) {
            Provider.GROQ -> Config(
                provider = p,
                name = "Groq",
                baseUrl = "https://api.groq.com/openai/v1",
                checkUrl = "https://api.groq.com/openai/v1/models",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "qwen/qwen3.8-27b"
            )
            Provider.DEEPSEEK -> Config(
                provider = p,
                name = "DeepSeek",
                baseUrl = "https://api.deepseek.com",
                checkUrl = "https://api.deepseek.com/models",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "deepseek-flash"
            )
            Provider.OPENROUTER -> Config(
                provider = p,
                name = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
                checkUrl = "https://openrouter.ai/api/v1/auth/key",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "openrouter/free"
            )
            Provider.OPENAI -> Config(
                provider = p,
                name = "OpenAI",
                baseUrl = "https://api.openai.com/v1",
                checkUrl = "https://api.openai.com/v1/models",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "gpt-4o-mini"
            )
            Provider.GEMINI -> Config(
                provider = p,
                name = "Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                checkUrl = "https://generativelanguage.googleapis.com/v1beta/openai/models",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "gemini-3.8-flash"
            )
            Provider.CUSTOM -> Config(
                provider = p,
                name = "Custom",
                baseUrl = "https://api.groq.com/openai/v1",
                checkUrl = "https://api.groq.com/openai/v1/models",
                key = key,
                customModel = customModel,
                defaultApiModel = customModel ?: "qwen/qwen3.8-27b"
            )
        }
    }

    /** Dynamic model list based on the active API key. "auto" picks the provider's default or custom model. */
    val free: List<Pair<String, String>>
        get() {
            val cfg = config()
            return when (cfg.provider) {
                Provider.GROQ -> listOf(
                    "auto" to (cfg.customModel?.substringAfterLast("/")?.take(14) ?: "Auto Qwen"),
                    "qwen/qwen3.8-27b" to "Qwen 3.8 27B",
                    "openai/gpt-oss-20b" to "GPT-OSS 20B",
                    "openai/gpt-oss-120b" to "GPT-OSS 120B"
                )
                Provider.DEEPSEEK -> listOf(
                    "auto" to (cfg.customModel?.take(14) ?: "Auto DS"),
                    "deepseek-flash" to "DS Flash",
                    "deepseek-v4-pro" to "DS V4 Pro"
                )
                Provider.OPENROUTER -> listOf(
                    "auto" to (cfg.customModel?.substringAfterLast("/")?.take(14) ?: "Auto Free"),
                    "deepseek/deepseek-v4-flash:free" to "DS V4 Free",
                    "openrouter/free" to "OR Free"
                )
                Provider.OPENAI -> listOf(
                    "auto" to (cfg.customModel?.take(14) ?: "Auto GPT"),
                    "gpt-4o-mini" to "GPT-4o Mini",
                    "gpt-4.1-mini" to "GPT-4.1 Mini"
                )
                Provider.GEMINI -> listOf(
                    "auto" to (cfg.customModel?.removePrefix("gemini-")?.take(14) ?: "Auto Gem"),
                    "gemini-3.8-flash" to "3.8 Flash",
                    "gemini-3.5-flash-lite" to "3.5 Lite"
                )
                Provider.CUSTOM -> listOf(
                    "auto" to (cfg.customModel?.substringAfterLast("/")?.take(14) ?: "Custom")
                )
            }
        }

    const val defaultModel = "auto"
    const val defaultEffort = "OFF"

    private val allEfforts = listOf(
        "OFF" to "Off",
        "LOW" to "Low",
        "MEDIUM" to "Medium",
        "HIGH" to "High"
    )

    fun efforts(m: String = model): List<Pair<String, String>> = allEfforts

    private fun fit(e: String, m: String): String {
        val ok = efforts(m).map { it.first }
        if (e in ok) return e
        val i = allEfforts.indexOfFirst { it.first == e }.coerceAtLeast(0)
        return ok.minByOrNull { v -> kotlin.math.abs(allEfforts.indexOfFirst { it.first == v } - i) } ?: defaultEffort
    }

    val models: List<String> get() = free.map { it.first }
    private const val NEW_CHAT = 1
    private const val KEEP = 3

    private fun prefs() = Hub.context.getSharedPreferences("gemini", Context.MODE_PRIVATE)

    var model: String
        get() = prefs().getString("model", defaultModel)!!.takeIf { m -> free.any { it.first == m } } ?: defaultModel
        set(v) = prefs().edit().putString("model", v).putString("effort", fit(effort, v)).apply()

    var effort: String
        get() = fit(prefs().getString("effort", defaultEffort)!!, model)
        set(v) = prefs().edit().putString("effort", v).apply()

    /** false = normal Cyrillic Russian, true = Latin transliteration. Toggled from watch quick menu. */
    var translit: Boolean
        get() = prefs().getBoolean("translit", false)
        set(v) = prefs().edit().putBoolean("translit", v).apply()

    private fun resolveModel(cfg: Config): String {
        val selected = model
        return if (selected == "auto") cfg.defaultApiModel else selected
    }

    private fun formatOut(text: String): String = if (translit) toLatin(text) else text

    private fun toLatin(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                'А' -> out.append("A")
                'а' -> out.append("a")
                'Б' -> out.append("B")
                'б' -> out.append("b")
                'В' -> out.append("V")
                'в' -> out.append("v")
                'Г' -> out.append("G")
                'г' -> out.append("g")
                'Д' -> out.append("D")
                'д' -> out.append("d")
                'Е' -> out.append("E")
                'е' -> out.append("e")
                'Ё' -> out.append("Yo")
                'ё' -> out.append("yo")
                'Ж' -> out.append("Zh")
                'ж' -> out.append("zh")
                'З' -> out.append("Z")
                'з' -> out.append("z")
                'И' -> out.append("I")
                'и' -> out.append("i")
                'Й' -> out.append("Y")
                'й' -> out.append("y")
                'К' -> out.append("K")
                'к' -> out.append("k")
                'Л' -> out.append("L")
                'л' -> out.append("l")
                'М' -> out.append("M")
                'м' -> out.append("m")
                'Н' -> out.append("N")
                'н' -> out.append("n")
                'О' -> out.append("O")
                'о' -> out.append("o")
                'П' -> out.append("P")
                'п' -> out.append("p")
                'Р' -> out.append("R")
                'р' -> out.append("r")
                'С' -> out.append("S")
                'с' -> out.append("s")
                'Т' -> out.append("T")
                'т' -> out.append("t")
                'У' -> out.append("U")
                'у' -> out.append("u")
                'Ф' -> out.append("F")
                'ф' -> out.append("f")
                'Х' -> out.append("Kh")
                'х' -> out.append("kh")
                'Ц' -> out.append("Ts")
                'ц' -> out.append("ts")
                'Ч' -> out.append("Ch")
                'ч' -> out.append("ch")
                'Ш' -> out.append("Sh")
                'ш' -> out.append("sh")
                'Щ' -> out.append("Shch")
                'щ' -> out.append("shch")
                'Ъ', 'ъ' -> {}
                'Ы' -> out.append("Y")
                'ы' -> out.append("y")
                'Ь', 'ь' -> out.append("'")
                'Э' -> out.append("E")
                'э' -> out.append("e")
                'Ю' -> out.append("Yu")
                'ю' -> out.append("yu")
                'Я' -> out.append("Ya")
                'я' -> out.append("ya")
                '—', '–' -> out.append("-")
                '«', '»', '“', '”' -> out.append("\"")
                '’' -> out.append("'")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    @Volatile var status: String? = null; private set

    private val one = Dispatchers.Default.limitedParallelism(1)
    private var answering: Job? = null
    private var asking: String? = null
    private var current: Int? = null

    private class Turn(val user: Boolean, val text: String)
    private class Convo(val id: Int, val turns: MutableList<Turn>)

    private val convos: MutableList<Convo> by lazy {
        runCatching {
            val a = JSONArray(prefs().getString("convos", "[]"))
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i); val t = o.getJSONArray("turns")
                Convo(
                    o.getInt("id"),
                    (0 until t.length()).map {
                        Turn(t.getJSONObject(it).getBoolean("user"), t.getJSONObject(it).getString("text"))
                    }.toMutableList()
                )
            }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    private fun save() {
        val a = JSONArray()
        for (c in convos) a.put(JSONObject().put("id", c.id).put("turns", JSONArray().apply {
            c.turns.forEach { put(JSONObject().put("user", it.user).put("text", it.text)) }
        }))
        prefs().edit().putString("convos", a.toString()).apply()
    }

    override fun receive(context: Context, m: ByteArray) {
        val ask = ChatsProto.parse(m) ?: return
        Hub.scope.launch(one) {
            val p = picking
            if (ask is ChatsProto.Ask.Open && p != null) return@launch picked(p, ask.id)
            when (ask) {
                ChatsProto.Ask.Ready -> { picking = null; send(list()) }
                is ChatsProto.Ask.Open -> {
                    current = if (ask.id == NEW_CHAT) null else ask.id
                    val c = convos.firstOrNull { it.id == ask.id }
                    send(if (c != null) chat(c) else listOf(ChatsProto.open(NEW_CHAT, "Gemini")))
                }
                is ChatsProto.Ask.Send -> {
                    if (ask.text.startsWith("\u2022 Model") || ask.text.startsWith("\u2022 Thinking")) {
                        picking = if (ask.text.startsWith("\u2022 Model")) Pick.MODEL else Pick.EFFORT
                        return@launch sendPick()
                    }
                    if (ask.text.startsWith("\u2022 Text")) {
                        translit = !translit
                        val c = current?.let { cid -> convos.firstOrNull { it.id == cid } }
                        return@launch send((if (c != null) chat(c) else listOf(ChatsProto.open(NEW_CHAT, "Gemini"))) + quick())
                    }
                    if (ask.text == asking && answering != null) return@launch send(quick())
                    if (ask.id != NEW_CHAT && convos.any { it.id == ask.id }) current = ask.id
                    answering?.cancel()
                    asking = ask.text
                    answering = Hub.scope.launch(one) { answer(ask.text); answering = null; asking = null }
                }
                is ChatsProto.Ask.Remove -> {
                    convos.removeAll { it.id == ask.id }
                    if (current == ask.id) current = null
                    save()
                    send(list())
                }
                else -> {}
            }
        }
    }

    private suspend fun send(msgs: List<ByteArray>) { runCatching { Hub.send(app, msgs) } }

    private fun quick(): List<ByteArray> = ChatsProto.quick(
        listOf(
            "\u2022 Model: ${short(model)}",
            "\u2022 Thinking: ${efforts().firstOrNull { it.first == effort }?.second ?: effort}",
            "\u2022 Text: ${if (translit) "Translit" else "RU"}"
        )
    )

    fun short(m: String) = free.firstOrNull { it.first == m }?.second ?: m.substringAfterLast("/")

    private enum class Pick { MODEL, EFFORT }
    private var picking: Pick? = null

    private suspend fun sendPick() {
        val cfg = config()
        val rows = mutableListOf<ChatsProto.Row>()
        when (picking) {
            Pick.MODEL -> models.forEachIndexed { k, m ->
                rows += ChatsProto.Row(2 + k, name = short(m), preview = if (m == model) "In use" else cfg.name)
            }
            Pick.EFFORT -> efforts().forEachIndexed { k, (v, t) ->
                rows += ChatsProto.Row(2 + k, name = t, preview = if (v == effort) "In use" else "Thinking")
            }
            null -> return
        }
        send(listOf(ChatsProto.picker(if (picking == Pick.MODEL) "Model" else "Thinking")) + ChatsProto.list(rows))
    }

    private suspend fun picked(p: Pick, id: Int) {
        val k = id - 2
        when (p) {
            Pick.MODEL -> models.getOrNull(k)?.let { model = it }
            Pick.EFFORT -> efforts().getOrNull(k)?.let { effort = it.first }
        }
        picking = null
        val c = current?.let { cid -> convos.firstOrNull { it.id == cid } }
        send((if (c != null) chat(c) else listOf(ChatsProto.open(NEW_CHAT, "Gemini"))) + quick())
    }

    private fun list(): List<ByteArray> {
        val rows = mutableListOf(ChatsProto.Row(NEW_CHAT, name = "New chat", preview = "Ask anything", isNew = true))
        for (c in convos) rows += ChatsProto.Row(
            c.id,
            name = formatOut(c.turns.firstOrNull { it.user }?.text ?: "Chat"),
            preview = formatOut(c.turns.lastOrNull { !it.user }?.text ?: "")
        )
        return ChatsProto.list(rows) + quick()
    }

    private fun chat(c: Convo): List<ByteArray> {
        val bubbles = c.turns.flatMap { t ->
            ChatsProto.chunks(GeminiProto.clean(formatOut(t.text)), GeminiProto.bubble)
                .map { ChatsProto.Bubble(t.user, ChatsProto.plain, it) }
        }
        return ChatsProto.chat(c.id, "Gemini", bubbles.takeLast(10))
    }

    private suspend fun answer(prompt: String) {
        val s = GeminiProto.Streamer()
        val c: Convo = current?.let { id -> convos.firstOrNull { it.id == id } }?.also { convos.remove(it) }
            ?: Convo((2..250).first { id -> convos.none { it.id == id } }, mutableListOf())
        val fresh = c.turns.isEmpty()
        c.turns += Turn(true, prompt)
        convos.add(0, c)
        while (convos.size > KEEP) convos.removeAt(convos.lastIndex)
        current = c.id
        save()
        try {
            Hub.send(app, if (fresh) chat(c) else quick())
            val cfg = config()
            if (cfg.key.isEmpty()) {
                Hub.send(app, s.feed("Add your API key in CMFX on the phone."))
                return
            }
            val full = StringBuilder()
            stream(cfg, c.turns) { piece ->
                full.append(piece)
                Hub.send(app, s.feed(formatOut(piece)))
            }
            Hub.send(app, s.finish())
            c.turns += Turn(false, full.toString().ifEmpty { "(no answer)" })
            while (c.turns.size > 20) c.turns.removeAt(0)
            save()
            runCatching { Hub.send(app, list()) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            status = e.message
            runCatching { Hub.send(app, s.feed(" (error: ${formatOut(e.message ?: "unknown")})")) }
        }
    }

    private fun request(cfg: Config, turns: List<Turn>, withThinking: Boolean): HttpURLConnection {
        val sysPrompt = if (translit) {
            "You answer on a small round watch. Plain ASCII characters only, no markdown, no lists, no emoji, no Cyrillic letters. If the user writes in Russian or translit, reply in Russian using Latin transliteration (example: 'Privet! Vsyo otlichno, chem pomoch?'). At most 60 words."
        } else {
            "You answer on a small round watch. Always reply in Russian (even if the user writes in Latin translit like 'Privet'). Plain sentences, no markdown, no lists, no emoji. At most 60 words."
        }

        val messages = JSONArray().put(
            JSONObject()
                .put("role", "system")
                .put("content", sysPrompt)
        )
        for (t in turns) {
            messages.put(
                JSONObject()
                    .put("role", if (t.user) "user" else "assistant")
                    .put("content", t.text)
            )
        }

        val body = JSONObject()
            .put("model", resolveModel(cfg))
            .put("stream", true)
            .put("messages", messages)

        if (withThinking) {
            when (cfg.provider) {
                Provider.DEEPSEEK -> {
                    if (effort == "OFF") {
                        body.put("thinking", JSONObject().put("type", "disabled"))
                    } else {
                        body.put("thinking", JSONObject().put("type", "enabled"))
                        body.put("reasoning_effort", effort.lowercase())
                    }
                }
                Provider.OPENROUTER -> {
                    if (effort == "OFF") {
                        body.put("reasoning", JSONObject().put("enabled", false))
                    } else {
                        body.put("reasoning", JSONObject().put("effort", effort.lowercase()))
                    }
                }
                else -> {
                    if (effort != "OFF") {
                        body.put("reasoning_effort", effort.lowercase())
                    }
                }
            }
        }

        val c = URL("${cfg.baseUrl}/chat/completions").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15_000
        c.readTimeout = 45_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("Authorization", "Bearer ${cfg.key}")
        c.setRequestProperty("User-Agent", "CMFX-Watch/1.0")
        if (cfg.provider == Provider.OPENROUTER) {
            c.setRequestProperty("HTTP-Referer", "https://github.com/InukaAsith/cmfx")
            c.setRequestProperty("X-Title", "CMFX Watch")
        }
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        return c
    }

    private suspend fun stream(cfg: Config, turns: List<Turn>, piece: suspend (String) -> Unit) {
        val c = withContext(Dispatchers.IO) {
            var c = request(cfg, turns, true)
            if (c.responseCode == 400) {
                c.disconnect()
                c = request(cfg, turns, false)
            }
            c
        }
        try {
            val code = withContext(Dispatchers.IO) { c.responseCode }
            if (code != 200) {
                val err = withContext(Dispatchers.IO) {
                    val raw = runCatching { c.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() }.getOrNull().orEmpty()
                    runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: raw.take(120)
                }
                throw HubError("${cfg.name} $code${if (err.isNotEmpty()) ": $err" else ""}")
            }
            val r = c.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = withContext(Dispatchers.IO) { r.readLine() } ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                if (payload.isEmpty()) continue
                val j = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }?.let {
                    throw HubError("${cfg.name}: $it")
                }
                val choices = j.optJSONArray("choices") ?: continue
                for (i in 0 until choices.length()) {
                    val delta = choices.getJSONObject(i).optJSONObject("delta") ?: continue
                    if (!delta.isNull("content")) {
                        val content = delta.optString("content", "")
                        if (content.isNotEmpty()) piece(content)
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    /** The page's "Check the key": verifies the active provider key without spending tokens. */
    suspend fun check() {
        status = null
        status = withContext(Dispatchers.IO) {
            val cfg = config()
            if (cfg.key.isEmpty()) return@withContext "Add your API key first."
            runCatching {
                val c = URL(cfg.checkUrl).openConnection() as HttpURLConnection
                try {
                    c.setRequestProperty("Authorization", "Bearer ${cfg.key}")
                    c.setRequestProperty("User-Agent", "CMFX-Watch/1.0")
                    c.connectTimeout = 15_000
                    c.readTimeout = 15_000
                    val code = c.responseCode
                    if (code == 200) {
                        "OK (${cfg.name}): ${resolveModel(cfg)} is ready."
                    } else {
                        val raw = runCatching { c.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() }.getOrNull().orEmpty()
                        val msg = runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") }.getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?: raw.take(120)
                        "${cfg.name} $code: ${msg.ifEmpty { "the key was refused" }}"
                    }
                } finally {
                    c.disconnect()
                }
            }.getOrElse { it.message }
        }
    }
}
