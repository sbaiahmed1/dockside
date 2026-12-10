package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.L10nCatalog
import dev.dockside.daemon.protocol.L10nEntry
import dev.dockside.daemon.protocol.L10nLanguage
import dev.dockside.daemon.protocol.L10nLayout
import dev.dockside.daemon.protocol.L10nOnScreen
import dev.dockside.daemon.protocol.L10nProblem
import dev.dockside.daemon.protocol.L10nProtocol
import dev.dockside.daemon.protocol.L10nScan
import dev.dockside.daemon.protocol.L10nScreenMatch
import dev.dockside.daemon.protocol.L10nTexts
import dev.dockside.daemon.protocol.L10nWritten
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.l10n.LocalizationService
import dev.dockside.l10n.TranslationService
import dev.dockside.l10n.Translations
import dev.dockside.l10n.Translations.Problem

/**
 * The Ship → Localization tab (docs/vscode/ship/translations.md), over core [TranslationService] (catalogs read with
 * the editors' unsaved text through `editor.unsavedDocuments`, values written through `editor.applyEdits`) and
 * [LocalizationService] (the screen in another language, pseudo-localized layout).
 */
class L10nDomain(private val context: () -> DocksideContext) : Domain {
    private fun translations() = TranslationService.getInstance(context())
    private fun localization() = LocalizationService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(L10nProtocol.scan) { wire(translations().scan()) }
        connection.handle(L10nProtocol.setValue) { p ->
            val service = translations()
            val written = service.setValue(p.catalogId, p.language, p.key, p.value, p.raw)
            L10nWritten(written, wire(service.state.value))
        }
        connection.handle(L10nProtocol.open) { p ->
            val service = translations()
            val catalog = (service.state.value ?: service.scan())?.catalogs?.firstOrNull { it.id == p.catalogId }
            if (catalog != null) service.open(catalog, p.language, p.key)
            Empty
        }
        connection.handle(L10nProtocol.onScreen) {
            val result = translations().onScreen()
            L10nOnScreen(result.matches.map { L10nScreenMatch(it.catalog.id, it.key, it.language, it.text) }, result.notFound)
        }
        connection.handle(L10nProtocol.untranslated) { p -> L10nTexts(localization().untranslated(p.locale)) }
        connection.handle(L10nProtocol.pseudoLayout) {
            L10nLayout(localization().pseudoLayout().mapIndexed { i, issue -> A11yDomain.item(i, issue, null) })
        }
        connection.handle(L10nProtocol.setPseudo) { p ->
            localization().setPseudo(p.on)
            Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {}

    companion object {
        fun wire(state: TranslationService.State?): L10nScan =
            if (state == null) L10nScan(null, 0, emptyList()) else L10nScan(state.root.absolutePath, state.millis, state.catalogs.map { wire(it, state.unused[it.id].orEmpty()) })

        fun wire(c: Translations.Catalog, unused: Set<String>): L10nCatalog {
            val problems = c.keys.mapNotNull { key ->
                val byLanguage = c.languages.mapNotNull { l -> Translations.problem(c, key, l.code)?.let { l.code to problem(c, key, l.code, it) } }.toMap()
                byLanguage.takeIf { it.isNotEmpty() }?.let { key to it }
            }.toMap()
            return L10nCatalog(
                id = c.id,
                name = c.name,
                format = c.format.name.lowercase(),
                formatLabel = c.format.label,
                source = c.source,
                keys = c.keys,
                languages = c.languages.map { l ->
                    L10nLanguage(
                        code = l.code,
                        file = l.file.absolutePath,
                        line = l.line,
                        entries = l.entries.mapValues { (_, e) -> L10nEntry(e.value, e.kind.name.lowercase(), e.start, e.end, e.line) },
                        untranslatable = l.untranslatable.toList(),
                    )
                },
                problems = problems,
                unused = c.keys.filter { it in unused },
            )
        }

        private fun problem(c: Translations.Catalog, key: String, code: String, p: Problem): L10nProblem {
            val id = when (p) {
                Problem.MISSING -> "missing"
                Problem.EMPTY -> "empty"
                Problem.SAME_AS_SOURCE -> "same"
                Problem.PLACEHOLDERS -> "placeholders"
                Problem.NOT_IN_SOURCE -> "notInSource"
            }
            val detail = if (p != Problem.PLACEHOLDERS) null else {
                val here = Translations.placeholders(c.language(code)?.entries?.get(key)?.value.orEmpty())
                val source = Translations.placeholders(c.sourceLanguage?.entries?.get(key)?.value.orEmpty())
                "${here.joinToString().ifEmpty { "none" }} here, ${source.joinToString().ifEmpty { "none" }} in ${c.source}"
            }
            return L10nProblem(id, p.label, detail)
        }
    }
}
