package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

// The Ship → Localization tab (docs/vscode/ship/translations.md). The app's language itself is switched with
// deviceSettings.setLocale / resetLocale.

/** A value of a catalog. [kind]: text, or code (a function, a concatenation…) shown as written; [start]..[end]: its source in the file; [line]: 1-based. */
@Serializable
data class L10nEntry(val value: String, val kind: String, val start: Int, val end: Int, val line: Int)

/** One language of a catalog: [file] absolute; [line] where its entries are (1-based); [untranslatable]: keys a translator must leave (Android translatable="false"). */
@Serializable
data class L10nLanguage(
    val code: String,
    val file: String,
    val line: Int,
    val entries: Map<String, L10nEntry>,
    val untranslatable: List<String>,
)

/**
 * A problem of one key in one language: [problem] missing, empty, same (as the source), placeholders (differ) or
 * notInSource; [label] as the plugin writes it; [detail] for placeholders: the ones here and in the source.
 */
@Serializable
data class L10nProblem(val problem: String, val label: String, val detail: String? = null)

/**
 * A catalog: [format] json, code, apple or android, [formatLabel] its name; [keys] the source language's keys in its
 * order, then those only other languages have; [problems] by key, then language; [unused] keys no code refers to.
 */
@Serializable
data class L10nCatalog(
    val id: String,
    val name: String,
    val format: String,
    val formatLabel: String,
    val source: String,
    val keys: List<String>,
    val languages: List<L10nLanguage>,
    val problems: Map<String, Map<String, L10nProblem>>,
    val unused: List<String>,
)

/** The catalogs read without running the app (with the editors' unsaved text). [root] null: no React Native app here. */
@Serializable
data class L10nScan(val root: String?, val millis: Long, val catalogs: List<L10nCatalog>)

/** Sets [key] in [language] of [catalogId] (added when missing); [raw]: [value] is code (catalogs in code only). */
@Serializable
data class L10nSetValue(val catalogId: String, val language: String, val key: String, val value: String, val raw: Boolean = false)

@Serializable
data class L10nWritten(val written: Boolean, val scan: L10nScan)

/** Opens the file at [key] in [language] (where that language's entries are, when it has no such key). */
@Serializable
data class L10nOpen(val catalogId: String, val language: String, val key: String)

@Serializable
data class L10nScreenMatch(val catalogId: String, val key: String, val language: String, val text: String)

/** The catalog keys whose text the device shows now, and the texts found in no catalog. */
@Serializable
data class L10nOnScreen(val matches: List<L10nScreenMatch>, val notFound: List<String>)

@Serializable
data class L10nLocale(val locale: String)

/** The screen's texts that stay the same in the other language. */
@Serializable
data class L10nTexts(val texts: List<String>)

/** Layout problems with pseudo-localized text. */
@Serializable
data class L10nLayout(val issues: List<A11yIssueItem>)

@Serializable
data class L10nPseudo(val on: Boolean)

object L10nProtocol {
    val scan = Method("l10n.scan", EMPTY, L10nScan.serializer())
    val setValue = Method("l10n.setValue", L10nSetValue.serializer(), L10nWritten.serializer())
    val open = Method("l10n.open", L10nOpen.serializer(), EMPTY)
    val onScreen = Method("l10n.onScreen", EMPTY, L10nOnScreen.serializer())
    /** Restarts the app twice (to the language and back) and puts the preview or route back: long. */
    val untranslated = Method("l10n.untranslated", L10nLocale.serializer(), L10nTexts.serializer())
    val pseudoLayout = Method("l10n.pseudoLayout", EMPTY, L10nLayout.serializer())
    val setPseudo = Method("l10n.setPseudo", L10nPseudo.serializer(), EMPTY)

    val all = listOf(scan, setValue, open, onScreen, untranslated, pseudoLayout, setPseudo)
}
