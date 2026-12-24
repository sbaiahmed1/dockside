package dev.dockside.project

import dev.dockside.device.android.AdbShell
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * What an app is started with, by name: a text, a whole number, a number, or true or false. iOS gets `-name value` arguments, which
 * its UserDefaults answer with too; Android gets extras of the intent, of the same type.
 */
data class LaunchArguments(val values: Map<String, Any> = emptyMap()) {
    init {
        for ((name, value) in values) {
            require(NAME.matches(name)) { "\"$name\" cannot be the name of a launch argument: use letters, digits, dots, dashes and underscores, and begin with a letter." }
            require(name !in OURS) { "$name is set by Dockside, to point the app at its bundler." }
            require(value !is Double || value.isFinite()) { "$name is too large a number." }
            require(value is String || value is Boolean || value is Long || value is Double) { "$name must be a text, a number, true or false." }
        }
    }

    fun ios(): List<String> = values.flatMap { (name, value) -> listOf("-$name", "$value") }

    /** Options of `am start`, quoted for the device's shell. It reads a number as a float, smaller than what iOS takes. */
    fun android(): List<String> = values.flatMap { (name, value) ->
        val option = when (value) {
            is Boolean -> "--ez"
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) "--ei" else "--el"
            is Double -> "--ef".also {
                val read = value.toFloat()
                if (read.isInfinite() || read == 0f && value != 0.0) throw IllegalStateException("$name is too ${if (read == 0f) "small" else "large"} a number for Android.")
            }
            else -> "--es"
        }
        listOf(option, name, AdbShell.quote("$value"))
    }

    /** With [change] made to each text, such as filling in secrets. */
    fun map(change: (String) -> String) = LaunchArguments(values.mapValues { (_, v) -> if (v is String) change(v) else v })

    companion object {
        val NONE = LaunchArguments()
        private val NAME = Regex("[A-Za-z][A-Za-z0-9._-]*")
        private val OURS = setOf("RCT_jsLocation", "RCT_packager_scheme")

        /** From `{"name": value}`; blank is none. */
        fun parse(json: String): LaunchArguments {
            if (json.isBlank()) return NONE
            val read = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
                ?: throw IllegalArgumentException("The arguments must be a JSON object, such as {\"skipOnboarding\": true, \"user\": \"ada\"}.")
            return LaunchArguments(read.mapValues { (name, v) ->
                val value = v as? JsonPrimitive
                (if (value == null || value.isString) value?.content else value.booleanOrNull ?: value.longOrNull ?: value.doubleOrNull)
                    ?: throw IllegalArgumentException("$name must be a text, a number, true or false.")
            })
        }

        /** A plain word of YAML as what it stands for. */
        fun typed(word: String): Any = when {
            word == "true" || word == "false" -> word == "true"
            Regex("-?(0|[1-9][0-9]*)").matches(word) -> word.toLongOrNull() ?: word
            Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+([eE][-+]?[0-9]+)?|[eE][-+]?[0-9]+)").matches(word) -> word.toDouble().takeIf { it.isFinite() } ?: word
            else -> word
        }
    }
}
