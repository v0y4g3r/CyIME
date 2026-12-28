package com.kingzcheung.xime.rime

/**
 * 统一辅助码（声调 / 笔画 / 形码，用户 11-30、12-01）：打拼音时任何一个字后面按「辅」（实体键盘 `），
 * 补这个字的形码、开头几笔或声调，整句照样出，只把这个字筛成对得上的。
 *
 * 这里只记“第几个输入位置后面补了什么”，不碰拼音：拼音照常进 Rime，辅助码不进编码。
 * 各位置算出“哪些字对得上”（[AuxCodeTables]）后交给引擎（RimeEngine.setAuxCode），引擎在造句、词、单字里只查集合。
 *
 * 每条条件的码记成一串：小写字母 = 形码，H S P N Z = 横竖撇点折，1–5 = 声调（5 轻声）。
 * 落点有两种：正常的输入偏移（按在那个字后面补码），和 [FIRST]——段首第一个字，引擎那边是 `^` 规则。
 * 自动的笔画筛选（键上划、候选页笔画行）走 [FIRST]，从头一个字往右筛，不再固定在输入末尾。
 * 退格先退辅助码；删到条件前面（或换了一段输入）条件就没了，和引擎同一条规则（[prune]）。
 */
internal class AuxCodeSession {
    data class Condition(val offset: Int, val codes: String)

    private val conditions = ArrayList<Condition>()
    /** 输入在条件写下时的样子：条件前面的输入改了，这条就不算了。 */
    private var snapshot = ""
    /** 正在补码的那一条（按了「辅」还没完）。 */
    var openOffset: Int? = null
        private set
    /** 引导输入输满自动收起的那一条（如 he;dn）：紧接着按退格先删第二码并重开补码，再退第一码，再退引导步。 */
    private var autoClosedOffset: Int? = null

    val isEmpty: Boolean get() = conditions.isEmpty() && openOffset == null
    val isOpen: Boolean get() = openOffset != null

    fun conditions(): List<Condition> = conditions.toList()

    /** 只有键上划下 / 笔画行点下的笔画（横竖撇点折），没开着补码：辅助码开关都关着时也要留到上屏。 */
    fun strokesOnly(): Boolean = openOffset == null && conditions.all { c -> c.codes.all { it in "HSPNZ" } }

    fun reset() { conditions.clear(); snapshot = ""; openOffset = null; autoClosedOffset = null }

    /** 输入变了：去掉够不着或前面改过的条件。返回有没有变化。 */
    fun prune(input: String): Boolean {
        if (isEmpty) return false
        if (input.isEmpty()) { reset(); return true }
        val holds = { offset: Int ->
            // 段首条件按整串输入算：追加字母可能把两个音节并成一个（xi+an→xian），前半段的字位会跟着变。
            // 和引擎的 CyimeAuxQuery::Holds 同一条规则。
            if (offset == FIRST) input == snapshot
            else offset in 1..input.length && offset <= snapshot.length &&
                input.regionMatches(0, snapshot, 0, offset)
        }
        val before = conditions.size
        conditions.removeAll { !holds(it.offset) }
        var changed = conditions.size != before
        if (openOffset?.let(holds) == false) { openOffset = null; changed = true }
        if (autoClosedOffset?.let { it != input.length || !holds(it) } == true) autoClosedOffset = null
        if (!isEmpty) snapshot = input
        return changed
    }

    /** 「辅」：在 [input] 结尾这个位置开一条；已经开着就收起。输入为空时什么都不做。 */
    fun toggle(input: String): Boolean {
        if (openOffset != null) { close(); return true }
        if (input.isEmpty()) return false
        prune(input)
        snapshot = input
        openOffset = input.length
        autoClosedOffset = null
        return true
    }

    fun close() {
        autoClosedOffset = null
        val offset = openOffset ?: return
        openOffset = null
        conditions.removeAll { it.offset == offset && it.codes.isEmpty() }
    }

    /** 引导输入输满形码或单声调后自动收起：紧接着退格可重新回到补码态并把引导键也算作一步退格。 */
    fun autoClose() {
        val offset = openOffset ?: return
        openOffset = null
        if (codesAt(offset).isEmpty()) {
            conditions.removeAll { it.offset == offset }
            autoClosedOffset = null
        } else {
            autoClosedOffset = offset
        }
    }

    /** 给开着的那条加一个码。声调只留最后一个，形码最多 [shapeLength] 个。 */
    fun add(code: Char, shapeLength: Int = 2): Boolean {
        val offset = openOffset ?: return false
        val current = codesAt(offset)
        val next = when {
            code in '1'..'5' -> current.filterNot { it in '1'..'5' } + code
            isShape(code) -> if (current.count(::isShape) >= shapeLength) return false else current + code
            code in "HSPNZ" -> current + code
            else -> return false
        }
        put(offset, next)
        return true
    }

    /** 刚收起的那条（就在输入结尾、后面没打别的）补声调：「辅 ky」自动收起后再按 4。 */
    fun addToneAtEnd(input: String, tone: Char): Boolean {
        if (tone !in '1'..'5' || input.isEmpty()) return false
        prune(input)
        val offset = input.length
        val current = conditions.firstOrNull { it.offset == offset }?.codes ?: ""
        snapshot = input
        put(offset, current.filterNot { it in '1'..'5' } + tone)
        return true
    }

    /** 大写字母直接给当前音节末尾追加 1–2 个形码（xiaoLD / xnLD），不保持补码打开态，后续小写字母照常作为下一字音码。 */
    fun addShapeAtEnd(input: String, shape: Char, shapeLength: Int = 2): Boolean {
        if (!isShape(shape) || input.isEmpty()) return false
        prune(input)
        if (openOffset != null) close()
        autoClosedOffset = null
        val offset = input.length
        val current = codesAt(offset)
        if (current.count(::isShape) >= shapeLength) return false
        snapshot = input
        put(offset, current + shape)
        return true
    }

    /**
     * 键盘上划笔画、展开页笔画行（12-13 他：两套笔画筛选要统一）：给当前输入结尾那个字加一笔，不打开补码态，
     * 后面的字母照常是拼音；和「辅」小键盘的笔画是同一条条件，整句候选都按它筛，退格一笔一笔退。
     */
    fun addStrokeAtEnd(input: String, stroke: Char): Boolean {
        if (stroke !in "HSPNZ" || input.isEmpty()) return false
        prune(input)
        if (openOffset == input.length) return add(stroke)
        if (openOffset != null) close()
        autoClosedOffset = null
        val offset = input.length
        snapshot = input
        put(offset, codesAt(offset) + stroke)
        return true
    }

    /**
     * 笔画筛选（自动路径）筛「段首第一个字」：引擎的 `^` 规则，不再固定筛输入末尾那个字。
     * 和 [addStrokeAtEnd] 的差别只在落点——这条完全不碰偏移，所以不会因为各候选分段不同而对不上。
     */
    fun addStrokeFirst(input: String, stroke: Char): Boolean {
        if (stroke !in "HSPNZ" || input.isEmpty()) return false
        prune(input)
        // 按了「辅」：落点已经点在输入末尾，照它的意思补在那条上，不挪到段首。
        if (openOffset == input.length) return add(stroke)
        if (openOffset != null) close()
        autoClosedOffset = null
        snapshot = input
        put(FIRST, codesAt(FIRST) + stroke)
        return true
    }

    /** 段首那条有没有码：自动笔画筛选正在筛第一个字。 */
    fun hasFirstCodes(): Boolean = conditions.any { it.offset == FIRST && it.codes.isNotEmpty() }

    /** 开着的那条还没补任何码。 */
    fun openCodesEmpty(): Boolean = openOffset?.let { codesAt(it).isEmpty() } ?: false

    fun shapeCount(): Int = openOffset?.let { o -> codesAt(o).count(::isShape) } ?: 0

    fun shapeCountAtEnd(input: String): Int =
        if (input.isEmpty()) 0 else codesAt(input.length).count(::isShape)

    /** 退格：开着的那条先退一个码，退空就收起；没开着时先退输入末尾那条，再退段首那条。没东西可退返回 false，退格照常删拼音。 */
    fun backspace(input: String): Boolean {
        prune(input)
        val offset = openOffset
            ?: input.length.takeIf { end -> conditions.any { it.offset == end } }
            // 自动笔画筛选那条不在输入末尾，没有末尾条件时就退它。
            ?: FIRST.takeIf { conditions.any { c -> c.offset == FIRST } }
            ?: return false
        val current = codesAt(offset)
        if (current.isEmpty()) {
            if (openOffset == offset) { close(); return true }
            return false
        }
        val next = current.dropLast(1)
        put(offset, next)
        if (autoClosedOffset == offset) {
            autoClosedOffset = null
            openOffset = offset
        } else if (openOffset != offset && next.isEmpty()) {
            conditions.removeAll { it.offset == offset }
        }
        return true
    }

    private fun codesAt(offset: Int): String = conditions.firstOrNull { it.offset == offset }?.codes ?: ""

    private fun put(offset: Int, codes: String) {
        val index = conditions.indexOfFirst { it.offset == offset }
        if (index >= 0) conditions[index] = Condition(offset, codes)
        else { conditions.add(Condition(offset, codes)); conditions.sortBy { it.offset } }
    }

    /** 交给引擎的条件（每行“位置\t对得上的字”）；码还没打、或一个字都对不上的条不写。 */
    fun spec(allowed: (String) -> String?): String = buildString {
        for (c in conditions) {
            if (c.codes.isEmpty()) continue
            val chars = allowed(c.codes) ?: continue
            if (isNotEmpty()) append('\n')
            if (c.offset == FIRST) append('^') else append(c.offset)
            append('\t').append(chars)
        }
    }

    /** 候选栏拼音后面显示的：辅 ky·丶ˋ，开着的那条后面加 _；筛段首（自动笔画筛选）的那条前面加「首」。 */
    fun label(): String {
        if (isEmpty) return ""
        val parts = conditions.filter { it.codes.isNotEmpty() || it.offset == openOffset }.map { c ->
            (if (c.offset == FIRST) "首" else "") +
                c.codes.map(::glyph).joinToString("") + if (c.offset == openOffset) "_" else ""
        }.toMutableList()
        if (openOffset != null && conditions.none { it.offset == openOffset }) parts += "_"
        return if (parts.isEmpty()) "" else "辅 " + parts.joinToString("·")
    }

    companion object {
        /**
         * 段首那个字：自动笔画筛选的落点。引擎把它当 `^` 规则（这个段开头的词/句的第一个字），不是输入里的某个偏移，
         * 所以不带坐标、不随候选分段变化；第一个字定下来以后剩下的编码从下一个字开始，它自然指向下一个。
         */
        const val FIRST: Int = 0

        // 只在会话中用全角标记合并键点按，不能与精确左滑、笔画大写码混淆。
        fun isShape(code: Char) = code in 'a'..'z' || code in 'ａ'..'ｚ'
        fun mergedShape(letter: Char) = 'ａ' + (letter - 'a')
        fun glyph(code: Char): String = when (code) {
            in 'ａ'..'ｚ' -> ('a' + (code - 'ａ')).toString()
            'H' -> "一"; 'S' -> "丨"; 'P' -> "丿"; 'N' -> "丶"; 'Z' -> "乛"
            '1' -> "ˉ"; '2' -> "ˊ"; '3' -> "ˇ"; '4' -> "ˋ"; '5' -> "·"
            else -> code.toString()
        }
    }
}
