package io.happyclaw.domain

import java.net.URLEncoder

data class CarDestination(val name: String, val query: String) {
    // Only the query is supplied by the reply. Never forward a link's scheme or parameters.
    val geoUri: String get() = "geo:0,0?q=" + URLEncoder.encode(query, "UTF-8").replace("+", "%20")
}

/** Explicit places only. Unlabelled number pairs and ordinary prose are not navigation requests. */
object CarNavigationExtractor {
    private const val NUMBER = """[+-]?[0-9]{1,3}(?:\.[0-9]{1,12})?"""
    private const val PAIR = """$NUMBER\s*[,，]\s*$NUMBER"""
    private val geoLink = Regex(
        """(?:\[([^\[\]`]{1,80})\]\(|^|(?<=[\s(（<：:，。；、]))geo:($PAIR)(?=$|[\s)）>，。；、！]|\.(?:\s|$))""",
        RegexOption.IGNORE_CASE,
    )
    private val field = Regex("""^(?:(?:[-*+>]|\d+[.)、])\s*)?[*_]{0,2}(地址|地点|坐标|经纬度)[*_]{0,2}\s*[:：](.*)$""")
    private val coordinates = Regex(PAIR)
    private val whitespace = Regex("""\s+""")
    private val inlineCode = Regex("`[^`]*`")
    private val unsafeText = Regex("""[\p{Cc}\p{Cf}`<>\[\]]|[a-zA-Z][\w+.-]*:|www\.|@""", RegexOption.IGNORE_CASE)
    private val placeholders = setOf("待定", "未知", "暂无", "无", "未提供", "待确认", "线上", "null", "tbd")

    fun extract(content: String): List<CarDestination> {
        val result = linkedMapOf<String, CarDestination>()
        var fence: String? = null
        for (raw in content.lineSequence()) {
            val line = raw.trim()
            if (fence != null) {
                if (line.startsWith(fence)) fence = null
                continue
            }
            if (line.startsWith("```") || line.startsWith("~~~")) {
                fence = line.take(3)
                continue
            }
            val text = line.replace(inlineCode, "`")
            val place = labelledPlace(text)
            if (place != null) {
                result.putIfAbsent(place.query.lowercase(), place)
            } else {
                for (link in geoLink.findAll(text)) {
                    val (label, pair) = link.destructured
                    val target = coordinatePlace(pair, label) ?: continue
                    result.putIfAbsent(target.query, target)
                    if (result.size == 2) break
                }
            }
            if (result.size == 2) break
        }
        return result.values.toList()
    }

    private fun labelledPlace(line: String): CarDestination? {
        val (label, raw) = field.matchEntire(line)?.destructured ?: return null
        // Sentence punctuation can sit inside or outside Markdown emphasis.
        val value = raw.trimStart { it.isWhitespace() || it in "*_" }
            .trimEnd { it.isWhitespace() || it in "*_。；;" }
        val pair = value.removeSurrounding("(", ")").removeSurrounding("（", "）").trim()
        if (coordinates.matches(pair)) return coordinatePlace(pair, "")
        if (label == "坐标" || label == "经纬度") return null
        if (value.length !in 2..200 || value.none { it.isLetter() } || unsafeText.containsMatchIn(value)) return null
        val address = value.replace(whitespace, " ")
        if (address.lowercase() in placeholders) return null
        return CarDestination(address, address)
    }

    private fun coordinatePlace(pair: String, label: String): CarDestination? {
        val (lat, lng) = pair.split(',', '，').map { it.trim().toBigDecimal().stripTrailingZeros() }
        if (lat.abs() > 90.toBigDecimal() || lng.abs() > 180.toBigDecimal()) return null
        val query = "${lat.toPlainString()},${lng.toPlainString()}"
        val name = label.trim().takeIf { it.isNotEmpty() && !unsafeText.containsMatchIn(it) } ?: query
        return CarDestination(name, query)
    }
}
