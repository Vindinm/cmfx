package tools.fmc.companion.hubkit

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID

// CMFX iOS HubKit, in Kotlin: the watch apps' messages. Every message ≤ 128 bytes, text cut on a character.

const val MSG_MAX = 128

fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
fun ch(c: Char) = c.code.toByte()
fun le16(v: Int) = bytes(v and 0xFF, (v shr 8) and 0xFF)
fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
fun ByteArray.text(from: Int) = if (size <= from) "" else String(this, from, size - from, Charsets.UTF_8)

/** A growing message. */
class Msg(first: Char? = null) {
    private val b = java.io.ByteArrayOutputStream()
    init { first?.let { b.write(it.code) } }
    fun u8(v: Int) = apply { b.write(v and 0xFF) }
    fun le16(v: Int) = apply { u8(v); u8(v shr 8) }
    fun le32(v: Int) = apply { le16(v); le16(v ushr 16) }
    fun add(d: ByteArray) = apply { b.write(d) }
    val size get() = b.size()
    fun done(): ByteArray = b.toByteArray()
}

/** Bytes that fit [n] without cutting a character; emoji as text, or with [emoji] as one code point each. */
fun utf8(s: String, n: Int, emoji: Boolean = false): ByteArray {
    val b = (if (emoji) Emoji.watch(s) else Emoji.text(s)).toByteArray(Charsets.UTF_8)
    if (b.size <= n) return b
    var end = maxOf(n, 0)
    while (end > 0 && (b[end].toInt() and 0xC0) == 0x80) end--
    return b.copyOf(end)
}

fun field(s: String, n: Int, emoji: Boolean = false): ByteArray = utf8(s, n, emoji).let { byteArrayOf(it.size.toByte()) + it }

fun rgb565(r: Int, g: Int, b: Int) = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)

/** Emoji as text the watch can draw: the common ones as their text faces, the rest as `*`. */
object Emoji {
    private val faces: Map<Int, String> = buildMap {
        listOf(
            "😀😃😄😁😆😊☺🙂😸" to ":)", "😂🤣😹" to "XD", "😅" to "^^;", "😉😜" to ";)", "😛😝😋" to ":P",
            "😍🥰😘😻" to ":*", "😎" to "B)", "😢😥😿🥲" to ":'(", "😭" to "T_T", "🙁☹😞😔😟😕" to ":(",
            "😮😯😲😱🙀" to ":O", "😐😑😶" to ":|", "😡😠🤬" to ">:(", "🤔" to "(hmm)", "😴" to "zzz",
            "🙄" to "(eyeroll)", "😳" to "o_o", "🤗" to "(hug)", "🤷" to "(shrug)", "🤦" to "(facepalm)",
            "❤♥💖💗💕💞💓💘💝🧡💛💚💙💜🖤🤍🤎😇" to "<3", "💔" to "</3", "👍" to "(y)", "👎" to "(n)",
            "👌" to "(ok)", "🙏" to "(pray)", "👏" to "(clap)", "👋" to "(wave)", "💪" to "(strong)",
            "✌" to "(v)", "🤞" to "(fingers crossed)", "🔥" to "(fire)", "🎉🥳🎊" to "(party)", "🎂" to "(cake)",
            "✅✔☑" to "(done)", "❌✖" to "(x)", "⭐🌟" to "(star)", "💯" to "(100)", "👀" to "(eyes)",
            "🌹🌸💐" to "(flower)", "☀🌞" to "(sun)", "🌙" to "(moon)", "⚡" to "(zap)", "💤" to "zzz",
            "🤝" to "(deal)", "🙌" to "(yay)", "😬" to ":S", "🤪" to "XP", "🥺" to "(please)", "😤" to "(huff)",
        ).forEach { (list, t) -> list.codePoints().forEach { if (it > 0xFF) put(it, t) } }
    }

    private fun emojiCp(cp: Int) = cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF ||
        cp in 0x2300..0x23FF || cp in 0x2190..0x21FF || cp == 0x2122 || cp == 0x2139 || cp in 0x3030..0x303D || cp == 0x3297 || cp == 0x3299
    private fun joiner(cp: Int) = cp == 0x200D || cp == 0xFE0F || cp == 0xFE0E || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F || cp == 0x20E3

    /** Each emoji as (its first code point, the rest of it); other characters alone. */
    private fun clusters(s: String): List<Pair<Int, Boolean>> {
        val out = mutableListOf<Pair<Int, Boolean>>()
        val cps = s.codePoints().toArray()
        var i = 0
        while (i < cps.size) {
            val c = cps[i]
            val isE = c >= 0x2000 && (emojiCp(c) || faces.containsKey(c)) && !(c in 0x2190..0x21FF && cps.getOrNull(i + 1) != 0xFE0F)
            if (!isE) { out += c to false; i++; continue }
            out += c to true
            i++
            // its tone, joiners and what they join, a flag's second letter
            if (c in 0x1F1E6..0x1F1FF && i < cps.size && cps[i] in 0x1F1E6..0x1F1FF) i++
            while (i < cps.size && joiner(cps[i])) {
                if (cps[i] == 0x200D && i + 1 < cps.size) i += 2 else i++
            }
        }
        return out
    }

    fun text(s: String): String {
        if (s.codePoints().noneMatch { it >= 0x2000 }) return s
        val sb = StringBuilder()
        for ((c, e) in clusters(s)) when {
            !e -> sb.appendCodePoint(c)
            faces[c] != null -> sb.append(faces[c])
            c in 0x1F1E6..0x1F1FF -> sb.append("(flag)")
            else -> sb.append('*')
        }
        return sb.toString()
    }

    fun watch(s: String): String {
        if (s.codePoints().noneMatch { it >= 0x2000 }) return s
        val sb = StringBuilder()
        for ((c, _) in clusters(s)) sb.appendCodePoint(c)
        return sb.toString()
    }
}

/** The chats app (cmf-watch-sdk sdk/examples/chats/src/model.rs): WhatsApp, Gemini, Mail, Notes. */
object ChatsProto {
    const val maxRows = 12; const val maxMsgs = 12; const val maxQuick = 6
    const val TEXT = 120
    const val plain = 0; const val todo = 3; const val done = 4
    const val voice = 5
    const val voiceRate = 8000
    const val dpSide = 12

    data class Row(
        val id: Int, val unread: Boolean = false, val name: String, val preview: String,
        val count: Int = 0, val status: Boolean = false, val isNew: Boolean = false,
    ) {
        val unreadByte get() = if (status) 255 else if (isNew) 254 else if (count > 0) minOf(count, 99) else if (unread) 1 else 0
    }

    fun list(rows: List<Row>): List<ByteArray> {
        val r = rows.take(maxRows)
        return listOf(bytes('L'.code, r.size)) + r.mapIndexed { i, row ->
            bytes('C'.code, i, row.id, row.unreadByte) + field(row.name, 24, true) + field(row.preview, 40, true)
        }
    }

    fun picker(title: String) = byteArrayOf(ch('K')) + utf8(title, 24)
    fun sync(pct: Int) = bytes('Y'.code, pct.coerceIn(0, 100))
    fun open(id: Int, title: String) = bytes('H'.code, id) + utf8(title, 24, true)
    private fun meByte(me: Boolean, state: Int) = if (me) 1 or (state.coerceIn(0, 2) shl 1) else 0
    fun message(idx: Int, me: Boolean = false, state: Int = 0, kind: Int = plain, text: String) =
        bytes('M'.code, idx and 0xFF, meByte(me, state), kind) + utf8(text, TEXT, true)
    fun append(me: Boolean = false, state: Int = 0, kind: Int = plain, text: String) =
        bytes('A'.code, meByte(me, state), kind) + utf8(text, TEXT, true)
    fun state(idx: Int, state: Int) = bytes('S'.code, idx and 0xFF, state.coerceIn(0, 2))
    fun online(on: Boolean) = bytes('P'.code, if (on) 1 else 0)
    fun typing(what: Int) = bytes('Z'.code, what.coerceIn(0, 2))
    fun seen(s: String) = byteArrayOf(ch('W')) + utf8(s, 40)

    fun lastSeen(t: ZonedDateTime, now: ZonedDateTime = ZonedDateTime.now()): String {
        val hm = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
        val d = t.withZoneSameInstant(now.zone).toLocalDate()
        val today = now.toLocalDate()
        return when (d) {
            today -> "last seen ${t.format(hm)}"
            today.minusDays(1) -> "last seen yesterday ${t.format(hm)}"
            else -> "last seen ${t.format(DateTimeFormatter.ofPattern("d MMM", Locale.UK))}"
        }
    }

    fun face(id: Int, rgba: ByteArray): List<ByteArray> = dp(rgba).map { bytes('g'.code, id) + it.copyOfRange(1, it.size) }

    fun dp(rgba: ByteArray): List<ByteArray> {
        val n = dpSide
        if (rgba.size < n * n * 4) return emptyList()
        return (0 until 3).map { part ->
            val m = Msg('G').u8(part)
            for (i in part * 4 * n until (part + 1) * 4 * n) m.le16(rgb565(rgba.u8(i * 4), rgba.u8(i * 4 + 1), rgba.u8(i * 4 + 2)))
            m.done()
        }
    }

    fun picture(idx: Int, rgb: ByteArray, width: Int, height: Int, scale: Int = 1): List<ByteArray> {
        val (palette, px) = Quantize.medianCut(rgb, 16)
        val header = Rle.header(width, height, scale, palette = palette.map { rgb565(it[0], it[1], it[2]) })
        val tokens = Rle.tokens(px, width, height)
        val i = idx and 0xFF
        val out = mutableListOf(bytes('i'.code, i) + header)
        var seq = 0; var at = 0
        while (at < tokens.size) {
            val end = minOf(at + 125, tokens.size)
            out += bytes('d'.code, i, seq and 0xFF) + tokens.copyOfRange(at, end)
            seq++; at = end
        }
        out += bytes('e'.code, i)
        return out
    }

    data class Bubble(val me: Boolean, val kind: Int, val text: String)

    /** `H`, then the last 12 messages newest first (each keeps its index). */
    fun chat(id: Int, title: String, msgs: List<Bubble>): List<ByteArray> =
        listOf(open(id, title)) + msgs.takeLast(maxMsgs).mapIndexed { i, b -> i to b }.reversed().map { (i, b) -> message(i, b.me, 0, b.kind, b.text) }

    fun buzz(id: Int) = bytes('N'.code, id)

    fun quick(q: List<String>) = q.take(maxQuick).mapIndexed { i, t -> bytes('Q'.code, i) + utf8(t, 24, true) }

    fun chunks(text: String, n: Int = TEXT): List<String> {
        val out = mutableListOf<String>()
        var cur = ""
        for (w0 in text.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            var w = w0
            val next = if (cur.isEmpty()) w else "$cur $w"
            if (next.toByteArray().size <= n) { cur = next; continue }
            if (cur.isNotEmpty()) { out += cur; cur = "" }
            while (w.toByteArray().size > n) {
                val head = String(utf8(w, n, true), Charsets.UTF_8)
                if (head.isEmpty()) break
                out += head
                w = w.drop(head.length)
            }
            cur = w
        }
        return if (cur.isEmpty()) out else out + cur
    }

    fun page(text: String, n: Int = TEXT): List<String> {
        val sentences = mutableListOf<String>()
        var cur = ""
        for (w in text.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            cur += if (cur.isEmpty()) w else " $w"
            if (w.last() in ".!?") { sentences += cur; cur = "" }
        }
        if (cur.isNotEmpty()) sentences += cur
        val out = mutableListOf<String>()
        cur = ""
        for (s in sentences) {
            val next = if (cur.isEmpty()) s else "$cur $s"
            if (next.toByteArray().size <= n) { cur = next; continue }
            if (cur.isNotEmpty()) { out += cur; cur = "" }
            if (s.toByteArray().size <= n) { cur = s; continue }
            val parts = chunks(s, n).toMutableList()
            cur = parts.removeAt(parts.lastIndex)
            out += parts
        }
        return if (cur.isEmpty()) out else out + cur
    }

    sealed interface Ask {
        data object Ready : Ask
        data class Open(val id: Int) : Ask
        data class Send(val id: Int, val text: String) : Ask
        data class Tap(val idx: Int) : Ask
        data class Credit(val next: Int, val room: Int) : Ask
        data object Stop : Ask
        data class Filter(val tab: Int) : Ask
        data class React(val idx: Int, val emoji: String) : Ask
        data class ReplyTo(val idx: Int?) : Ask
        data class Delete(val idx: Int, val everyone: Boolean) : Ask
        data class Remove(val id: Int) : Ask
        data class OwnItem(val uid: Int, val k: Int, val text: String) : Ask
        data class OwnDelete(val uid: Int) : Ask
        data class OwnHave(val uids: List<Int>) : Ask
    }

    fun ownAck(uid: Int, k: Int) = byteArrayOf(ch('a')) + le16(uid) + bytes(k and 0xFF)
    fun ownGone(uid: Int) = byteArrayOf(ch('x')) + le16(uid)
    fun ownNote(uid: Int, title: String, lines: List<String>): List<ByteArray> =
        listOf(byteArrayOf(ch('U')) + le16(uid) + utf8(title, TEXT, true)) +
            lines.map { byteArrayOf(ch('V')) + le16(uid) + utf8(it, TEXT, true) } + listOf(byteArrayOf(ch('u')) + le16(uid))

    fun reaction(idx: Int, emoji: String): ByteArray {
        val e = toWatch(emoji).toByteArray(Charsets.UTF_8)
        return bytes('X'.code, idx and 0xFF) + e.copyOf(minOf(e.size, 8))
    }
    private val standIns = listOf("❤️" to "💗", "😮" to "😱", "😢" to "😭")
    fun toWatch(e: String): String {
        val bare = e.replace("️", "")
        return standIns.firstOrNull { it.first.replace("️", "") == bare }?.second ?: bare
    }
    fun fromWatch(e: String) = standIns.firstOrNull { it.second == e }?.first ?: e

    val voiceOpen = byteArrayOf(ch('O'))
    val voiceEnd = byteArrayOf(ch('E'))
    fun voiceBlocks(samples: ShortArray): List<ByteArray> =
        SpeakerProto.blocks(samples, pad = false).map { byteArrayOf(ch('B')) + it.copyOfRange(1, it.size) }

    /** A voice note on its way, paced by the watch's credit (`F next room`); a block lost goes again. */
    class VoiceStream(val blocks: List<ByteArray>) {
        private var sent = 0
        private var cNext = 0; private var cRoom = 0
        private var stalled = 0
        var ended = false; private set

        fun setCredit(next: Int, room: Int) {
            var n = (cNext and 0xFFFF.inv()) or next
            if (n < cNext - 0x8000) n += 0x10000
            if (n == cNext && sent > n) stalled++ else stalled = 0
            if (stalled >= 4) { sent = n; stalled = 0 }
            cNext = n; cRoom = room
        }

        fun take(): List<ByteArray> {
            val out = mutableListOf<ByteArray>()
            sent = maxOf(sent, cNext)
            while (sent < blocks.size && sent < cNext + cRoom) out += blocks[sent++]
            // the end only once the watch has every block: an `E` while one is lost ended the note at the gap
            if (sent == blocks.size && cNext >= blocks.size && !ended) { ended = true; out += voiceEnd }
            return out
        }
    }

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        val n = m.size
        return when (m[0].toInt().toChar()) {
            'R' -> if (n == 1) Ask.Ready else null
            'o' -> if (n == 2) Ask.Open(m.u8(1)) else null
            't' -> if (n == 2) Ask.Tap(m.u8(1)) else null
            'F' -> if (n == 4) Ask.Credit(m.u16(1), m.u8(3)) else null
            'x' -> if (n == 1) Ask.Stop else null
            'f' -> if (n == 2) Ask.Filter(m.u8(1)) else null
            'k' -> if (n >= 2) Ask.React(m.u8(1), m.text(2)) else null
            'y' -> if (n == 2) Ask.ReplyTo(if (m.u8(1) == 255) null else m.u8(1)) else null
            'd' -> if (n == 3) Ask.Delete(m.u8(1), m.u8(2) != 0) else null
            'D' -> if (n == 2) Ask.Remove(m.u8(1)) else null
            'w' -> if (n >= 4) Ask.OwnItem(m.u16(1), m.u8(3), m.text(4)) else null
            'z' -> if (n == 3) Ask.OwnDelete(m.u16(1)) else null
            'j' -> if (n % 2 == 1) Ask.OwnHave((1 until n step 2).map { m.u16(it) }) else null
            's' -> if (n >= 3) m.text(2).trim().takeIf { it.isNotEmpty() }?.let { Ask.Send(m.u8(1), it) } else null
            else -> null
        }
    }

    fun action(text: String) = if (text.startsWith("• ")) text.drop(2) else null

    /** The phone's ids for the watch (a u8 each) ↔ its own keys; when they run out, the table starts again. */
    class Ids(private val first: Int = 1, private val last: Int = 255) {
        private val byKey = HashMap<String, Int>()
        private val byId = HashMap<Int, String>()
        private var next = first
        fun id(key: String): Int {
            byKey[key]?.let { return it }
            if (byId.size >= last - first + 1) { byKey.clear(); byId.clear(); next = first }
            while (byId[next] != null) next = if (next == last) first else next + 1
            val i = next
            byKey[key] = i; byId[i] = key
            next = if (i == last) first else i + 1
            return i
        }
        fun key(id: Int) = byId[id]
    }
}

/** The watch's Gemini app (the chats app in assistant mode). */
object GeminiProto {
    val prompts = listOf("Fun fact", "Quick workout idea", "Explain black holes", "Dinner idea", "Motivate me")
    const val bubble = 90

    fun hello(): List<ByteArray> = listOf(bytes('H'.code, 1) + "Gemini".toByteArray()) +
        prompts.mapIndexed { i, p -> bytes('Q'.code, i) + p.toByteArray() }

    fun clean(t: String): String {
        val s = t.replace("**", "").replace("`", "").replace("#", "").replace("—", "-").replace("–", "-")
            .replace("\n", " ").replace("* ", "")
        val keep = setOf(0x0401, 0x0451, 0x2116, 0x2019, 0x201C, 0x201D, 0x2026, 0x2022)
        val sb = StringBuilder()
        s.codePoints().forEach { c ->
            if (c in 0x20 until 0x7F || c in 0xA0..0xFF || c in 0x0410..0x044F || c in keep) sb.appendCodePoint(c)
        }
        return sb.toString()
    }

    /** Streams answer text: `A 0 0` starts a bubble, `T words…` fills it. */
    class Streamer {
        private var used: Int? = null
        fun feed(piece: String): List<ByteArray> {
            val out = mutableListOf<ByteArray>()
            fun flush(w0: String) {
                var w = w0
                if (used == null || used!! + w.toByteArray().size > bubble) {
                    out += bytes('A'.code, 0, 0); used = 0; w = w.trimStart(' ')
                }
                if (w.isEmpty()) return
                out += byteArrayOf(ch('T')) + utf8(w, 120)
                used = used!! + w.toByteArray().size
            }
            var word = StringBuilder()
            for (c in clean(piece)) {
                word.append(c)
                if (c == ' ') { flush(word.toString()); word = StringBuilder() }
            }
            if (word.isNotEmpty()) flush(word.toString())
            return out
        }
        fun finish(): List<ByteArray> = if (used == null) listOf(bytes('A'.code, 0, 0) + "(no answer)".toByteArray()) else emptyList()
    }
}

/** Email → what the watch shows, and a reply (RFC 2822). */
object MailText {
    fun strip(html: String): String {
        var s = html
        for ((p, r) in listOf("(?is)<(style|script|head)[^>]*>.*?</\\1>" to " ", "(?i)<br\\s*/?>" to "\n",
            "(?i)</(p|div|tr|li|h[1-6]|blockquote)>" to "\n", "(?s)<[^>]+>" to " ")) s = Regex(p).replace(s, r)
        return entities(s)
    }

    private val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "#39" to "'",
        "zwnj" to "", "hellip" to "…", "mdash" to "-", "ndash" to "-", "rsquo" to "’", "lsquo" to "'", "ldquo" to "“", "rdquo" to "”")

    fun entities(s: String): String = Regex("&(#?[A-Za-z0-9]{1,9});").replace(s) { m ->
        val name = m.groupValues[1]
        named[name.lowercase()] ?: if (name.startsWith("#")) {
            val num = name.drop(1)
            val v = if (num.lowercase().startsWith("x")) num.drop(1).toIntOrNull(16) else num.toIntOrNull()
            v?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
        } else m.value
    }

    fun body(text: String): String {
        var s = text.replace("\r\n", "\n").split("\n").filterNot { it.trim().startsWith(">") }.joinToString("\n")
        for (p in listOf("(?s)\\bOn [^\\n]{1,200}?(\\n[^\\n]{0,120}?)?wrote:", "(?m)^-+ ?Original Message ?-+")) {
            Regex(p).find(s)?.let { s = s.substring(0, it.range.first) }
        }
        return s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun name(from: String): String {
        val f = from.trim()
        val lt = f.indexOf('<')
        if (lt >= 0) {
            val n = f.substring(0, lt).trim(' ', '"', '\'')
            if (n.isNotEmpty()) return n
        }
        return address(f).substringBefore('@')
    }

    fun address(h: String): String {
        val lt = h.indexOf('<')
        if (lt >= 0) { val gt = h.indexOf('>', lt); if (gt > lt) return h.substring(lt + 1, gt).trim() }
        return h.trim(' ', '"', '\'')
    }

    fun word(s: String) = if (s.all { it.code < 128 }) s else "=?UTF-8?B?${Base64.getEncoder().encodeToString(s.toByteArray())}?="

    fun reply(to: String, subject: String, messageID: String, references: String, text: String,
              from: String? = null, date: ZonedDateTime? = null, id: String? = null): ByteArray {
        val subj = if (messageID.isEmpty() || subject.lowercase().startsWith("re:")) subject else "Re: $subject"
        val h = mutableListOf<String>()
        from?.let { h += "From: ${mailbox(it)}" }
        h += "To: ${mailbox(to)}"; h += "Subject: ${word(subj)}"
        date?.let { h += "Date: ${rfc5322(it)}" }
        id?.let { h += "Message-ID: $it" }
        if (messageID.isNotEmpty()) { h += "In-Reply-To: $messageID"; h += "References: ${"$references $messageID".trim()}" }
        h += listOf("MIME-Version: 1.0", "Content-Type: text/plain; charset=UTF-8", "Content-Transfer-Encoding: base64")
        val b64 = Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(text.toByteArray())
        return (h.joinToString("\r\n") + "\r\n\r\n" + b64 + "\r\n").toByteArray()
    }

    fun mailbox(s: String): String {
        val n = name(s); val a = address(s)
        if (n.isEmpty() || n == a.substringBefore('@')) return a
        val special = n.all { it.code < 128 } && n.any { it in "()<>[]:;@\\,.\"" }
        val shown = if (special) "\"" + n.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else word(n)
        return "$shown <$a>"
    }

    fun rfc5322(d: ZonedDateTime): String = d.format(DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US))
    fun newID(from: String) = "<${UUID.randomUUID().toString().lowercase()}@${address(from).substringAfterLast('@', "cmfx.local").ifEmpty { "cmfx.local" }}>"
}
