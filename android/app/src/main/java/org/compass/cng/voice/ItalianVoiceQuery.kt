package org.compass.cng.voice

import org.compass.cng.domain.fuel.FuelType
import java.text.Normalizer
import java.util.Locale

/** Rule-based and conservative: preserve proper names; no fuzzy automatic destination selection. */
object ItalianVoiceQuery {
    // ASR can separate the enclitic pronoun: "porta mi", "accompagna mi", "mostra mi".
    // Require a full command word so names such as Porta Milano remain unchanged.
    private val commands = Regex("^(?:per favore\\s+)?(?:porta\\s*mi|accompagna\\s*mi|mostra\\s*mi|guida\\s*mi|(?:vorrei|voglio)\\s+andare|avvia\\s+(?:la\\s+)?navigazione|raggiungi|naviga|vai|andiamo|cerca|trova)\\b\\s*", RegexOption.IGNORE_CASE)
    private val preposition = Regex("^(?:(?:fino\\s+)?(?:alla|alle|allo|agli|al|ai|a|in|verso|dalla|dalle|dallo|dagli|dal|dai|da)\\s+|(?:all|dall)['’]\\s*|(?:il|lo|la|i|gli|le|un|una)\\s+)", RegexOption.IGNORE_CASE)
    private val ones = listOf("zero", "uno", "due", "tre", "quattro", "cinque", "sei", "sette", "otto", "nove",
        "dieci", "undici", "dodici", "tredici", "quattordici", "quindici", "sedici", "diciassette", "diciotto", "diciannove")
    private val numbers = buildMap {
        ones.forEachIndexed { i, word -> put(word, i) }
        listOf("venti", "trenta", "quaranta", "cinquanta", "sessanta", "settanta", "ottanta", "novanta").forEachIndexed { i, ten ->
            put(ten, (i + 2) * 10)
            for (n in 1..9) put((if (n == 1 || n == 8) ten.dropLast(1) else ten) + ones[n], (i + 2) * 10 + n)
        }
        put("cento", 100)
    }
    private val numberWords = """([\p{L}\d]+(?: [\p{L}\d]+){0,9})(?![\p{L}\d°ºª/.-])"""
    private val numberedRoad = Regex(
        """\b(strada (?:statale|provinciale|regionale)|SS|SP|SR) (?:numero )?$numberWords""",
        RegexOption.IGNORE_CASE,
    )
    private val civicMarker = Regex("""\b(?:numero civico|civico|numero) $numberWords""", RegexOption.IGNORE_CASE)
    private val slash = Regex("""^ barra (.+)$""", RegexOption.IGNORE_CASE)
    private val letter = Regex("""^ lettera ([a-z])(?= |$)""", RegexOption.IGNORE_CASE)
    private val finalLetter = Regex("""^ ([a-z])$""", RegexOption.IGNORE_CASE)

    /** Read civic suffixes only where the surrounding text identifies a civic or a number. */
    private fun leadingCivic(text: String): Pair<String, String>? {
        val (number, tail) = leadingNumber(text) ?: return null
        slash.matchEntire(tail)?.let { match ->
            val rest = match.groupValues[1]
            val subNumber = leadingNumber(rest)
            if (subNumber != null) return "$number/${subNumber.first}" to subNumber.second
            val subLetter = rest.removePrefix("lettera ").takeIf { it.matches(Regex("[a-zA-Z]")) }
            if (subLetter != null) return "$number/${subLetter.uppercase(Locale.ITALIAN)}" to ""
            return null
        }
        val suffix = letter.find(tail) ?: finalLetter.matchEntire(tail)
        if (suffix != null) {
            return number + suffix.groupValues[1].uppercase(Locale.ITALIAN) to tail.drop(suffix.value.length)
        }
        return number to tail
    }

    /** Parse only after an explicit marker. Never join separate digit groups. */
    private fun leadingNumber(text: String): Pair<String, String>? {
        if (text.isEmpty()) return null
        val words = text.split(' ')
        val first = words.first()
        if (first.all { it in '0'..'9' }) {
            if (first.length !in 1..4 || words.getOrNull(1)?.firstOrNull()?.isDigit() == true) return null
            return first to text.drop(first.length)
        }
        for (count in words.size downTo 1) {
            val prefix = words.take(count)
            if (prefix.any { word -> word.any(Char::isDigit) }) continue
            val value = civic(prefix.joinToString("")) ?: continue
            return value.toString() to text.drop(prefix.sumOf { it.length } + count - 1)
        }
        return null
    }

    fun normalize(raw: String): String {
        var text = Normalizer.normalize(raw, Normalizer.Form.NFC).replace(Regex("\\s+"), " ").trim()
            .trim(' ', '.', '!', '?', '"')
        val hasCommand = commands.containsMatchIn(text)
        text = text.replaceFirst(commands, "")
        if (hasCommand) text = text.replaceFirst(preposition, "").trim()
        // A numbered road is not a house number. Keep its designation attached to the road.
        text = numberedRoad.replace(text) { match ->
            val number = leadingNumber(match.groupValues[2])
            if (number == null) match.value else
                "${match.groupValues[1]} ${number.first}${number.second}"
        }
        text = civicMarker.replace(text) { match ->
            val number = leadingCivic(match.groupValues[1])
            if (number == null) match.value else ", ${number.first}${number.second}"
        }
        text = text.replace(Regex("\\s+,"), ",").replace(Regex(",\\s*,"), ",")
        // A whole number-only query or comma-delimited segment has an explicit boundary.
        // Leave unrestricted words inside a street, locality or business name intact.
        text = text.split(',').joinToString(",") { segment ->
            val trimmed = segment.trim()
            val number = leadingCivic(trimmed)
            if (number != null && number.second.isEmpty()) segment.replace(trimmed, number.first)
            else segment
        }
        // Normalize street markers without rewriting names such as Via Quattro Novembre.
        text = text.replace(Regex("^viale\\s+", RegexOption.IGNORE_CASE), "Viale ")
            .replace(Regex("^piazza\\s+", RegexOption.IGNORE_CASE), "Piazza ")
            .replace(Regex("^via\\s+", RegexOption.IGNORE_CASE), "Via ")
        return text.trim().take(200)
    }
    internal fun civic(value: String): Int? {
        val word = key(value)
        word.toIntOrNull()?.let { return it.takeIf { n -> n in 0..9999 } }
        numbers[word]?.let { return it }
        if (word.startsWith("mille")) return if (word == "mille") 1000 else
            civic(word.removePrefix("mille"))?.takeIf { it < 1000 }?.plus(1000)
        val thousands = word.indexOf("mila")
        if (thousands > 0) {
            val n = numbers[word.substring(0, thousands)]?.takeIf { it in 2..9 } ?: return null
            val rest = word.substring(thousands + 4)
            return if (rest.isEmpty()) n * 1000 else civic(rest)?.takeIf { it < 1000 }?.plus(n * 1000)
        }
        val hundred = word.indexOf("cent")
        if (hundred >= 0) {
            val n = if (hundred == 0) 1 else numbers[word.substring(0, hundred)]?.takeIf { it in 2..9 } ?: return null
            val tail = word.substring(hundred + 4)
            for (rest in listOf(tail.removePrefix("o"), tail)) {
                if (rest.isEmpty()) return n * 100
                numbers[rest]?.takeIf { it < 100 }?.let { return n * 100 + it }
            }
        }
        return null
    }
    fun key(text: String): String = Normalizer.normalize(text.lowercase(Locale.ITALIAN), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace('’', '\'').replace(Regex("\\s+"), " ").trim()
    fun requestedFuel(query: String): FuelType? {
        val normalized = key(query)
        val stationRequest = Regex(
            "\\b(distributore|distributori|rifornimento|rifornire|stazione|stazioni|fare il pieno)\\b",
        ).containsMatchIn(normalized)
        val matches = mapOf(
            FuelType.CNG to setOf("metano", "cng"),
            FuelType.LPG to setOf("gpl", "lpg"),
            FuelType.GASOLINE to setOf("benzina"),
            FuelType.DIESEL to setOf("gasolio", "diesel"),
        ).filterValues { names ->
            normalized in names || (stationRequest && normalized.split(' ').any { it in names })
        }
        return matches.keys.singleOrNull()
    }
}
