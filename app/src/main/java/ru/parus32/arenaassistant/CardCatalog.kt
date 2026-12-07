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
        val name: String, val cost: Int, val attack: Int, val health: Int,
        val type: String, val text: String, val cardClass: String,
        val race: String, val classes: Set<String>
    )

    private val cards: List<RawCard> = try {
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
                add(RawCard(
                    name, item.optInt("cost"), item.optInt("attack"), item.optInt("health"),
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

    fun findFromOcr(ocrText: String, heroClassKey: String = "any"): List<ArenaCard> {
        // Restrict OCR candidates to short word windows. Comparing every substring
        // of every full OCR line against the entire card database was prohibitively slow.
        val words = ocrText.lowercase(Locale.ROOT)
            .replace("ё", "е")
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        val candidates = LinkedHashSet<String>()
        for (i in words.indices) {
            var phrase = ""
            for (j in i until minOf(words.size, i + 5)) {
                phrase += words[j]
                if (phrase.length >= 4) candidates.add(phrase)
                phrase = phrase.dropLast(words[j].length)
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val eligible = cards.asSequence()
            .filter { isAvailableForClass(it, heroClassKey) }
            .map { it to normalize(it.name) }
            .filter { (_, key) -> key.length >= 5 && (ratings.isEmpty() || hasArenaRating(key, heroClassKey)) }
            .toList()

        val found = LinkedHashMap<String, Pair<RawCard, Double>>()
        for ((card, cardKey) in eligible) {
            var bestRatio = 0.0
            for (candidate in candidates) {
                if (kotlin.math.abs(candidate.length - cardKey.length) > 2) continue
                val ratio = similarity(candidate, cardKey)
                if (ratio > bestRatio) bestRatio = ratio
                if (bestRatio >= 0.999) break
            }
            val threshold = if (cardKey.length < 8) 0.999 else 0.88
            if (bestRatio >= threshold) found[card.name] = card to bestRatio
        }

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
