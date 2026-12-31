package com.jmcomic.app.api

private val separators = Regex("[\\s,，;；、　]+")
private val idPattern = Regex("([pPｐＰ]?)([0-9０-９]+)")

/**
 * 解析搜索框输入：支持空格/逗号/分号/换行分隔；纯数字为本子 ID，p+数字为章节 ID。
 * 返回 Pair(本子ID列表, 章节ID列表)，重复项会被去重且保持出现顺序。
 */
fun parseIds(text: String): Pair<List<String>, List<String>> {
    val albums = LinkedHashSet<String>()
    val photos = LinkedHashSet<String>()
    text.splitToSequence(separators).forEach { raw ->
        val match = idPattern.matchEntire(raw.trim()) ?: return@forEach
        // 输入法可能给出全角数字，前导零也不应导致重复任务或重复的列表键。
        val digits = match.groupValues[2]
        val id = buildString(digits.length) {
            digits.forEach { append(it.digitToInt()) }
        }.trimStart('0').ifEmpty { "0" }
        if (match.groupValues[1].isEmpty()) albums.add(id) else photos.add(id)
    }
    return albums.toList() to photos.toList()
}
