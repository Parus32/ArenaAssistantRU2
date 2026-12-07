package ru.parus32.arenaassistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class DeckCard(
    val name: String,
    val cost: Int,
    val type: String,
    val race: String
)

class DeckTracker(context: Context) {
    private val preferences = context.getSharedPreferences("arena_assistant_deck", Context.MODE_PRIVATE)

    fun cards(): List<DeckCard> {
        return try {
            val array = JSONArray(preferences.getString("cards", "[]"))
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    add(DeckCard(
                        item.optString("name"),
                        item.optInt("cost"),
                        item.optString("type"),
                        item.optString("race")
                    ))
                }
            }
        } catch (_: Exception) { emptyList() }
    }

    fun add(card: ArenaCard): Boolean {
        val current = cards().toMutableList()
        if (current.size >= 30) return false
        current.add(DeckCard(card.name, card.cost, card.type, card.race))
        save(current)
        return true
    }

    fun removeLast(): Boolean {
        val current = cards().toMutableList()
        if (current.isEmpty()) return false
        current.removeAt(current.lastIndex)
        save(current)
        return true
    }

    fun clear() {
        preferences.edit().putString("cards", "[]").apply()
    }

    fun synergyBonus(card: ArenaCard): Int {
        val deck = cards()
        if (deck.isEmpty()) return 0
        var bonus = 0
        val race = card.race.uppercase()
        if (race.isNotBlank() && race != "INVALID") {
            val sameRace = deck.count { it.race.equals(race, ignoreCase = true) }
            bonus += (sameRace * 2).coerceAtMost(6)
        }

        val sameCost = deck.count { it.cost == card.cost }
        bonus += when (card.cost) {
            0 -> 0
            1 -> if (sameCost < 2) 1 else if (sameCost >= 7) -2 else 0
            2 -> if (sameCost < 4) 3 else if (sameCost >= 7) -2 else 0
            3 -> if (sameCost < 3) 2 else if (sameCost >= 7) -2 else 0
            4 -> if (sameCost < 2) 2 else if (sameCost >= 5) -2 else 0
            5 -> if (sameCost < 2) 2 else if (sameCost >= 4) -2 else 0
            else -> if (sameCost < 2) 2 else if (sameCost >= 4) -2 else 0
        }
        val minions = deck.count { it.type == "MINION" }
        if (card.type == "MINION" && minions < 15) bonus += 1
        if (card.type == "SPELL" && minions < 10) bonus -= 1
        return bonus.coerceIn(-4, 10)
    }

    fun summary(): String {
        val deck = cards()
        val curve = (1..6).map { cost -> deck.count { if (cost == 6) it.cost >= 6 else it.cost == cost } }
        return "Колода: ${deck.size}/30 · кривая 1–6+: ${curve.joinToString("/")}"
    }

    private fun save(cards: List<DeckCard>) {
        val array = JSONArray()
        cards.forEach { card ->
            array.put(JSONObject().apply {
                put("name", card.name)
                put("cost", card.cost)
                put("type", card.type)
                put("race", card.race)
            })
        }
        preferences.edit().putString("cards", array.toString()).apply()
    }
}
