package ru.parus32.arenaassistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

data class ArenaCard(
    val name: String,
    val cost: Int,
    val attack: Int,
    val health: Int,
    val type: String,
    val text: String,
    val cardClass: String,
    val race: String,
    val score: Int,
    val scoreSource: String
)

class CardCatalog(context: Context) {
    private data class RawCard(
        val id: String, val name: String, val englishName: String, val cost: Int, val attack: Int, val health: Int,
        val type: String, val text: String, val cardClass: String,
        val race: String, val classes: Set<String>
    )

    private val cards: List<RawCard> = try {
        val englishNames = runCatching {
            val enArray = JSONArray(context.assets.open("cards.collectible.en.json").bufferedReader().use { it.readText() })
            buildMap {
                for (i in 0 until enArray.length()) {
                    val entry = enArray.optJSONObject(i) ?: continue
                    val id = entry.optString("id")
                    val name = entry.optString("name").trim()
                    if (id.isNotBlank() && name.isNotBlank()) put(id, name)
                }
            }
        }.getOrDefault(emptyMap())
        val json = context.assets.open("cards.collectible.json").bufferedReader().use { it.readText() }
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                if (name.isBlank()) continue
                val classArray = item.optJSONArray("classes")
                val cardClasses = buildSet {
                    if (classArray != null) {
                        for (j in 0 until classArray.length()) add(classArray.optString(j))
                    }
                }
                val id = item.optString("id")
                add(RawCard(
                    id, name, englishNames[id].orEmpty(), item.optInt("cost"), item.optInt("attack"), item.optInt("health"),
                    item.optString("type"), item.optString("text"), item.optString("cardClass"),
                    item.optString("race"), cardClasses
                ))
            }
        }
    } catch (_: Exception) { emptyList() }

    private val ratings: Map<String, Map<String, Double>> = try {
        val json = context.assets.open("arena_ratings.json").bufferedReader().use { it.readText() }
        val root = JSONObject(json)
        buildMap {
            val keys = root.keys()
            while (keys.hasNext()) {
                val classKey = keys.next()
                val values = root.optJSONObject(classKey) ?: continue
                val table = buildMap {
                    val cardNames = values.keys()
                    while (cardNames.hasNext()) {
                        val name = cardNames.next()
                        put(normalize(name), values.optDouble(name))
                    }
                }
                put(classKey, table)
            }
        }
    } catch (_: Exception) { emptyMap() }

    private data class SearchIndex(
        val byLength: Map<Int, List<Pair<RawCard, String>>>,
        val byTrigram: Map<String, List<Pair<RawCard, String>>>
    )

    private val eligibleIndexCache = HashMap<String, SearchIndex>()

    private fun trigrams(value: String): Set<String> =
        if (value.length < 3) setOf(value) else value.windowed(3).toSet()

    private fun eligibleIndex(heroClassKey: String): SearchIndex =
        synchronized(eligibleIndexCache) {
            eligibleIndexCache.getOrPut(heroClassKey) {
                val eligible = cards.asSequence()
                    .filter { isAvailableForClass(it, heroClassKey) }
                    .flatMap { card -> listOf(card.name, card.englishName).filter { it.isNotBlank() }.distinct().map { card to normalize(it) } }
                    .filter { (_, key) -> key.length in 5..40 && key.isNotEmpty() }
                    .toList()
                val grams = HashMap<String, MutableList<Pair<RawCard, String>>>()
                eligible.forEach { pair ->
                    trigrams(pair.second).forEach { gram -> grams.getOrPut(gram) { ArrayList() }.add(pair) }
                }
                SearchIndex(eligible.groupBy { it.second.length }, grams)
            }
        }

    fun findFromOcr(ocrText: String, heroClassKey: String = "any", progress: (String) -> Unit = {}): List<ArenaCard> {
        // Scan the entire OCR output. UI labels and overlay text may precede card titles.
        val words = ocrText.lowercase(Locale.ROOT)
            .replace("ё", "е")
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .take(500)

        val candidates = LinkedHashSet<String>()
        for (i in words.indices) {
            val phrase = StringBuilder()
            for (j in i until minOf(words.size, i + 5)) {
                phrase.append(words[j])
                if (phrase.length in 5..40) candidates.add(phrase.toString())
            }
        }
        // Sample across the whole screen text instead of stopping at its beginning.
        val candidateList = candidates.toList().let { all ->
            if (all.size <= 600) all
            else all.chunked((all.size + 599) / 600).map { it.last() }
        }
        if (candidateList.isEmpty()) return emptyList()
        progress("Подготовка индекса карт…")

        // Cached trigram index tolerates OCR errors in the first character while
        // keeping the number of expensive edit-distance comparisons bounded.
        val index = eligibleIndex(heroClassKey)
        progress("Проверяю ${candidateList.size} вариантов текста…")
        val found = LinkedHashMap<String, Pair<RawCard, Double>>()
        var checked = 0
        for (candidate in candidateList) {
            val candidateGrams = trigrams(candidate)
            val shortlist = LinkedHashMap<String, Triple<RawCard, String, Int>>()
            val minLength = (candidate.length - 2).coerceAtLeast(5)
            val maxLength = candidate.length + 2

            // Fast path: same initial character, including cards with no shared trigram.
            for (length in minLength..maxLength) {
                index.byLength[length].orEmpty().asSequence()
                    .filter { it.second.first() == candidate.first() }
                    .forEach { shortlist[it.second] = Triple(it.first, it.second, candidateGrams.intersect(trigrams(it.second)).size) }
            }

            // Fuzzy path: shared trigrams allow the first character to be misread.
            for (gram in candidateGrams) {
                for (pair in index.byTrigram[gram].orEmpty()) {
                    if (pair.second.length !in minLength..maxLength) continue
                    val old = shortlist[pair.second]
                    val overlap = (old?.third ?: 0) + 1
                    shortlist[pair.second] = Triple(pair.first, pair.second, overlap)
                }
            }

            val likelyCards = shortlist.values
                .sortedByDescending { it.third }
                .take(120)
            for ((card, matchedAlias, _) in likelyCards) {
                // Compare OCR against the exact alias that entered the index.
                // Previously English aliases shortlisted the right card but the
                // final distance was incorrectly measured against its Russian name.
                val cardKey = matchedAlias
                val maxDistance = maxOf(2, (maxOf(cardKey.length, candidate.length) * 0.28).toInt())
                val distance = boundedDistance(candidate, cardKey, maxDistance) ?: continue
                val ratio = 1.0 - distance.toDouble() / maxOf(candidate.length, cardKey.length)
                if (ratio < 0.55) continue
                val old = found[card.name]
                if (old == null || ratio > old.second) found[card.name] = card to ratio
            }
            checked++
            if (checked % 20 == 0) progress("Проверено вариантов: $checked/${candidateList.size}…")
        }
        progress("Совпадений найдено: ${found.size}. Формирую результат…")

        return found.values.map { (card, _) ->
            val tierScore = arenaScore(normalize(card.name), heroClassKey)
            ArenaCard(
                card.name, card.cost, card.attack, card.health, card.type, card.text,
                card.cardClass, card.race,
                (tierScore ?: estimate(card).toDouble()).roundToInt(),
                if (tierScore != null) "HearthArena" else "ориентировочная оценка"
            )
        }.sortedByDescending { it.score }.take(3)
    }

    // Levenshtein with a strict cutoff: reject a candidate as soon as it cannot
    // possibly reach the OCR similarity threshold.
    private fun boundedDistance(a: String, b: String, limit: Int): Int? {
        if (kotlin.math.abs(a.length - b.length) > limit) return null
        if (a == b) return 0
        if (limit == 0) return null
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            var rowMin = current[0]
            val from = maxOf(1, i + 1 - limit)
            val to = minOf(b.length, i + 1 + limit)
            for (j in 1 until from) current[j] = limit + 1
            for (j in from..to) {
                val cost = if (a[i] == b[j - 1]) 0 else 1
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
                rowMin = minOf(rowMin, current[j])
            }
            for (j in (to + 1)..b.length) if (j <= b.length) current[j] = limit + 1
            if (rowMin > limit) return null
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length].takeIf { it <= limit }
    }

    private fun nameMatchScore(candidate: String, cardName: String): Double {
        if (candidate.contains(cardName)) return 1.0
        val minLength = (cardName.length - 1).coerceAtLeast(1)
        val maxLength = cardName.length + 1
        var best = 0.0
        for (length in minLength..maxLength) {
            if (length > candidate.length) continue
            for (start in 0..candidate.length - length) {
                val fragment = candidate.substring(start, start + length)
                val ratio = similarity(fragment, cardName)
                if (ratio > best) best = ratio
                if (best >= 0.999) return best
            }
        }
        return best
    }

    private fun hasArenaRating(cardKey: String, heroClassKey: String): Boolean =
        if (heroClassKey == "any") ratings.values.any { it.containsKey(cardKey) }
        else ratings[heroClassKey]?.containsKey(cardKey) == true || ratings["any"]?.containsKey(cardKey) == true

    private fun arenaScore(cardKey: String, heroClassKey: String): Double? =
        if (heroClassKey == "any") ratings.values.mapNotNull { it[cardKey] }.maxOrNull()
        else ratings[heroClassKey]?.get(cardKey) ?: ratings["any"]?.get(cardKey)

    private fun isAvailableForClass(card: RawCard, heroClassKey: String): Boolean {
        if (heroClassKey == "any") return true
        val selected = when (heroClassKey) {
            "death-knight" -> "DEATHKNIGHT"
            "demon-hunter" -> "DEMONHUNTER"
            else -> heroClassKey.uppercase(Locale.ROOT)
        }
        return card.cardClass == "NEUTRAL" || card.cardClass == selected || selected in card.classes
    }

    private fun estimate(card: RawCard): Int {
        var value = if (card.type == "MINION") {
            56 + ((card.attack + card.health) - card.cost * 2.0).toInt() * 3
        } else 54
        val text = card.text.lowercase(Locale.ROOT)
        val bonuses = listOf(
            "провокац" to 7, "предсмертный хрип" to 6, "боевой клич" to 5,
            "натиск" to 5, "божественный щит" to 6, "похищение жизни" to 5,
            "наносит" to 5, "уничтож" to 8, "возьмите" to 5, "замороз" to 3
        )
        bonuses.forEach { (word, bonus) -> if (text.contains(word)) value += bonus }
        if (card.type == "SPELL" && (text.contains("уничтож") || text.contains("наносит"))) value += 5
        if (card.type == "WEAPON") value += 3
        return value.coerceIn(25, 95)
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT).replace("ё", "е").filter { it.isLetterOrDigit() }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isBlank() || b.isBlank()) return 0.0
        val previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            val swap = previous.copyOf()
            for (j in current.indices) previous[j] = current[j]
            current = swap
        }
        return 1.0 - previous[b.length].toDouble() / max(a.length, b.length)
    }
}
