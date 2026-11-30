package app.strata.browser.tidy

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import kotlin.math.sqrt

/**
 * Model2Vec potion-base-8M on the device (assets/tidy, packed by scripts/build-tidy-model.mjs):
 * a static vector per WordPiece token. A text's vector is the mean of its tokens' rows, unknown
 * tokens left out, then normalized, as model2vec's StaticModel.encode does. The tokenizer is the
 * model's own (BERT uncased): BertNormalizer (control characters dropped, whitespace unified,
 * spaces around CJK, accents stripped, lowercase), BertPreTokenizer (whitespace and punctuation)
 * and greedy longest-match WordPiece with "##" continuations. No ML runtime, no network: a
 * lookup and an average, microseconds per tab.
 */
class TidyModel private constructor(
    private val vocab: HashMap<String, Int>,
    val dims: Int,
    private val scales: FloatArray,
    private val table: ByteArray,
    private val tableOffset: Int,
) {
    private val unk = vocab["[UNK]"] ?: -1

    /** Token ids of [text] without special tokens or [UNK]. */
    fun tokenize(text: String): IntArray {
        val out = ArrayList<Int>()
        for (word in preTokenize(normalize(text))) {
            for (id in wordPiece(word)) if (id != unk) out += id
            if (out.size >= MAX_TOKENS) break
        }
        return out.take(MAX_TOKENS).toIntArray()
    }

    /** The normalized mean vector of [text]'s tokens (all zeros when none is known). */
    fun embed(text: String): FloatArray {
        val ids = tokenize(text)
        val v = FloatArray(dims)
        if (ids.isEmpty()) return v
        for (id in ids) {
            val s = scales[id]
            val base = tableOffset + id * dims
            for (d in 0 until dims) v[d] += table[base + d] * s
        }
        val n = sqrt(v.fold(0.0) { acc, x -> acc + x * x }).toFloat()
        if (n > 0f) for (d in 0 until dims) v[d] /= n
        return v
    }

    private fun wordPiece(word: String): List<Int> {
        val cps = word.codePoints().toArray()
        if (cps.size > MAX_WORD) return listOf(unk)
        val out = ArrayList<Int>()
        var start = 0
        while (start < cps.size) {
            var end = cps.size
            var found = -1
            while (start < end) {
                val piece = String(cps, start, end - start)
                val id = vocab[if (start > 0) "##$piece" else piece]
                if (id != null) { found = id; break }
                end--
            }
            if (found < 0) return listOf(unk)
            out += found
            start = end
        }
        return out
    }

    companion object {
        private const val MAX_WORD = 100
        private const val MAX_TOKENS = 512

        /** Reads the packed model, or null when the build left it out (or it doesn't read). */
        fun load(open: (String) -> InputStream?): TidyModel? = runCatching {
            val bin = open("tidy/model.bin")?.use { it.readBytes() } ?: return null
            val words = open("tidy/vocab.txt")?.use { it.bufferedReader(Charsets.UTF_8).readLines() } ?: return null
            val head = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
            if (String(bin, 0, 4, Charsets.US_ASCII) != "STV1") return null
            val rows = head.getInt(4)
            val dims = head.getInt(8)
            if (rows <= 0 || dims <= 0 || bin.size != 12 + rows * 4 + rows * dims) return null
            val scales = FloatArray(rows) { head.getFloat(12 + it * 4) }
            val vocab = HashMap<String, Int>(words.size * 2)
            words.take(rows).forEachIndexed { i, w -> vocab.putIfAbsent(w, i) }
            TidyModel(vocab, dims, scales, bin, 12 + rows * 4)
        }.getOrNull()

        /** BertNormalizer(clean_text, handle_chinese_chars, strip_accents, lowercase). */
        internal fun normalize(text: String): String {
            val sb = StringBuilder(text.length + 8)
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                when {
                    cp == 0 || cp == 0xFFFD -> {}
                    cp == '\t'.code || cp == '\n'.code || cp == '\r'.code || Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() -> sb.append(' ')
                    isControl(cp) -> {}
                    isCjk(cp) -> sb.append(' ').appendCodePoint(cp).append(' ')
                    else -> sb.appendCodePoint(cp)
                }
            }
            val decomposed = Normalizer.normalize(sb, Normalizer.Form.NFD)
            val out = StringBuilder(decomposed.length)
            var j = 0
            while (j < decomposed.length) {
                val cp = decomposed.codePointAt(j)
                j += Character.charCount(cp)
                if (Character.getType(cp) != Character.NON_SPACING_MARK.toInt()) out.appendCodePoint(cp)
            }
            return out.toString().lowercase(Locale.ROOT)
        }

        /** BertPreTokenizer: words split at whitespace, every punctuation character a word of its own. */
        internal fun preTokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            fun flush() { if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) } }
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                when {
                    Character.isWhitespace(cp) -> flush()
                    isPunctuation(cp) -> { flush(); out += String(Character.toChars(cp)) }
                    else -> cur.appendCodePoint(cp)
                }
            }
            flush()
            return out
        }

        private fun isControl(cp: Int): Boolean = when (Character.getType(cp)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.UNASSIGNED.toInt(), Character.PRIVATE_USE.toInt(), Character.SURROGATE.toInt() -> true
            else -> false
        }

        private fun isPunctuation(cp: Int): Boolean {
            if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
            return when (Character.getType(cp)) {
                Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(), Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(), Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt() -> true
                else -> false
            }
        }

        private fun isCjk(cp: Int): Boolean =
            cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2A6DF || cp in 0x2A700..0x2B73F ||
                cp in 0x2B740..0x2B81F || cp in 0x2B820..0x2CEAF || cp in 0xF900..0xFAFF || cp in 0x2F800..0x2FA1F
    }
}
