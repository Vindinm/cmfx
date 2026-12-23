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

// Watch assistant configured for OpenRouter free models (sk-or-v1-...).
// Paste your OpenRouter API key into the Gemini API key field in CMFX settings.

object Gemini : WatchService {
    override val app = "Gemini"

    private const val BASE_URL = "https://openrouter.ai/api/v1"

    /** OpenRouter free models: API id to the short name shown on the watch. */
    val free = listOf(
        "deepseek/deepseek-v4-flash:free" to "DS V4 Free",
        "deepseek/deepseek-v4.1-flash-1017:free" to "DS V4.1 Free",
        "openrouter/free" to "Auto Free"
    )

    /** Defaults: DeepSeek V4 Flash Free with reasoning off for faster watch replies. */
    const val defaultModel = "deepseek/deepseek-v4-flash:free"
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
            "\u2022 Thinking: ${efforts().firstOrNull { it.first == effort }?.second ?: effort}"
        )
    )

    fun short(m: String) = free.firstOrNull { it.first == m }?.second ?: m.substringAfterLast("/")

    private enum class Pick { MODEL, EFFORT }
    private var picking: Pick? = null

    private suspend fun sendPick() {
        val rows = mutableListOf<ChatsProto.Row>()
        when (picking) {
            Pick.MODEL -> models.forEachIndexed { k, m ->
                rows += ChatsProto.Row(2 + k, name = short(m), preview = if (m == model) "In use" else "Free")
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
            name = c.turns.firstOrNull { it.user }?.text ?: "Chat",
            preview = c.turns.lastOrNull { !it.user }?.text ?: ""
        )
        return ChatsProto.list(rows) + quick()
    }

    private fun chat(c: Convo): List<ByteArray> {
        val bubbles = c.turns.flatMap { t ->
            ChatsProto.chunks(GeminiProto.clean(t.text), GeminiProto.bubble)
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
            if (Secrets.geminiKey.isEmpty()) {
                Hub.send(app, s.feed("Add your OpenRouter API key in CMFX on the phone."))
                return
            }
            val full = StringBuilder()
            stream(c.turns) { piece ->
                full.append(piece)
                Hub.send(app, s.feed(piece))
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
            runCatching { Hub.send(app, s.feed(" (error: ${e.message})")) }
        }
    }

    private fun request(turns: List<Turn>, withReasoning: Boolean): HttpURLConnection {
        val messages = JSONArray().put(
            JSONObject()
                .put("role", "system")
                .put(
                    "content",
                    "You answer on a small round watch. Reply in the user's language. Plain sentences, no markdown, no lists, no emoji. At most 60 words."
                )
        )
        for (t in turns) {
            messages.put(
                JSONObject()
                    .put("role", if (t.user) "user" else "assistant")
                    .put("content", t.text)
            )
        }

        val body = JSONObject()
            .put("model", model)
            .put("stream", true)
            .put("messages", messages)

        if (withReasoning) {
            if (effort == "OFF") {
                body.put("reasoning", JSONObject().put("enabled", false))
            } else {
                body.put("reasoning", JSONObject().put("effort", effort.lowercase()))
            }
        }

        val c = URL("$BASE_URL/chat/completions").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15_000
        c.readTimeout = 45_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("Authorization", "Bearer ${Secrets.geminiKey.trim()}")
        c.setRequestProperty("HTTP-Referer", "https://github.com/InukaAsith/cmfx")
        c.setRequestProperty("X-Title", "CMFX Watch")
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        return c
    }

    private suspend fun stream(turns: List<Turn>, piece: suspend (String) -> Unit) {
        val c = withContext(Dispatchers.IO) {
            var c = request(turns, true)
            // if a free provider rejects the reasoning parameter, retry without it
            if (c.responseCode == 400) {
                c.disconnect()
                c = request(turns, false)
            }
            c
        }
        try {
            val code = withContext(Dispatchers.IO) { c.responseCode }
            if (code != 200) {
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        JSONObject(c.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() ?: "")
                            .optJSONObject("error")?.optString("message")
                    }.getOrNull()
                }
                throw HubError("OpenRouter $code${if (!err.isNullOrEmpty()) ": $err" else ""}")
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
                    throw HubError("OpenRouter: $it")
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

    /** The page's "Check the key": verifies the OpenRouter key via /auth/key without spending quota. */
    suspend fun check() {
        status = null
        status = withContext(Dispatchers.IO) {
            runCatching {
                val c = URL("$BASE_URL/auth/key").openConnection() as HttpURLConnection
                c.setRequestProperty("Authorization", "Bearer ${Secrets.geminiKey.trim()}")
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                val code = c.responseCode
                if (code == 200) "The key works: ${short(model)} is ready." else {
                    val msg = runCatching {
                        JSONObject(c.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() ?: "")
                            .optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    "OpenRouter $code: ${msg ?: "the key was refused"}"
                }
            }.getOrElse { it.message }
        }
    }
}
