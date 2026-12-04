package com.interviewassistant.android

/** Tracks finalized transcript IDs and conservatively submits only interview prompts. */
internal class QuestionQueue {
    private var consumed = 0L
    private val pending = ArrayDeque<String>()
    private val background = ArrayDeque<String>()
    val size get() = pending.size
    fun baseline(count: Long) { consumed = count; clear() }
    fun collect(finals: List<String>, count: Long) {
        val added = (count - consumed).coerceIn(0, finals.size.toLong()).toInt()
        consumed = count
        finals.takeLast(added).map(String::trim).forEach { text ->
            when {
                isFiller(text) -> Unit
                isUsefulQuestion(text) -> enqueue(text)
                else -> {
                    background.addLast(text.takeLast(400))
                    while (background.size > 3) background.removeFirst()
                }
            }
        }
    }
    fun collectCorrected(finals: List<String>, count: Long, contextHints: String) {
        collect(finals.map { normalizeTechnicalTerms(it, contextHints) }, count)
    }
    /** Explicit manual submissions bypass the conservative speech classifier. */
    fun enqueue(text: String) {
        val contextual = if (background.isEmpty()) text else
            "<spoken_background>\n${background.joinToString("\n")}\n</spoken_background>\nQuestion: $text"
        background.clear()
        pending.addLast(contextual)
    }
    fun next(): String? = pending.removeFirstOrNull()
    fun clear() { pending.clear(); background.clear() }
}

private fun normalizedSpeech(text: String) = text.lowercase().trim().trimEnd('.', '!', '?', '。', '！', '？', ',', '，')
private fun isFiller(text: String): Boolean = normalizedSpeech(text).let { it.isBlank() || it in setOf(
    "嗯", "啊", "哦", "好", "好的", "对", "是", "谢谢", "谢谢你", "ok", "okay", "yes", "yeah", "uh", "um", "thanks", "thank you",
) }

/** Deliberately lightweight: ambiguous statements wait for a prompt or manual correction. */
internal fun isUsefulQuestion(text: String): Boolean {
    if (isFiller(text)) return false
    val value = normalizedSpeech(text)
    if (text.trimEnd().endsWith('?') || text.trimEnd().endsWith('？')) return true
    if (Regex("^(?:(?:and|but|so|then|also|okay|ok)[, ]+)*(?:what|why|how|when|where|which|who|whose|whom)\\b").containsMatchIn(value)) return true
    if (Regex("^(?:(?:and|but|so|then|also)[, ]+)*(?:can|could|would|will|do|does|did|have|has|is|are|was|were|should)\\b").containsMatchIn(value)) return true
    if (Regex("^(?:please[, ]+)?(?:explain|describe|compare|discuss|design|implement|write|solve|show|tell|walk|give|elaborate|expand|clarify|justify|demonstrate|introduce)\\b").containsMatchIn(value)) return true
    if (Regex("^(?:go on|continue|any alternatives|any trade.?offs|for example|an example|more details)\\b").containsMatchIn(value)) return true
    if (Regex("^(?:我们想了解一下|想了解一下|请结合|结合一个实际案例|如果让你|假设让你|你能不能|能不能请你|能否请你)").containsMatchIn(value)) return true
    if (Regex("^(?:那|那么|所以|再|你|您|请|能否|能不能|可以|可否|有没有|是否|为什么|为何|怎么|如何|什么|哪|谁|多少|几)").containsMatchIn(value) &&
        Regex("为什么|为何|怎么|如何|什么|哪[个些里种]|谁|多少|是否|能否|能不能|可否|有没有|[吗呢么]$|请.*(?:说|讲|谈|介绍|解释|比较|设计|实现|写|分析|举例|继续|展开)|^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)").containsMatchIn(value)) return true
    return Regex("^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)|[吗呢]$").containsMatchIn(value)
}
