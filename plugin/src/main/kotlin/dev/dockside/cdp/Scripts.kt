package dev.dockside.cdp

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.serialization.json.JsonPrimitive

/** The scripts the app has loaded (id → URL), from the debugger's scriptParsed events. */
object Scripts {
    /** Asks the app's debugger for its scripts (Debugger.enable replays scriptParsed for each). */
    suspend fun list(client: CdpClient): Map<Int, String> {
        val out = java.util.concurrent.ConcurrentHashMap<Int, String>()
        coroutineScope {
            val collecting = launch(start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { e ->
                    if (e.method != "Debugger.scriptParsed") return@collect
                    val id = (e.params["scriptId"] as? JsonPrimitive)?.content?.toIntOrNull()
                    val url = (e.params["url"] as? JsonPrimitive)?.content
                    if (id != null && !url.isNullOrEmpty()) out[id] = url
                }
            }
            try {
                runCatching { client.send("Debugger.enable") }
                delay(500)
            } finally {
                collecting.cancel()
            }
        }
        return out
    }

    /**
     * The URL of the app's main bundle (served by Metro), or null: the one React Native loaded
     * (SourceCode.scriptURL), else the longest bundle URL among the debugger's scripts. The scripts
     * are not always replayed (a large app, or another debugger session), so the app is asked first.
     */
    suspend fun bundleUrl(client: CdpClient): String? =
        loadedScriptUrl(client)?.takeIf(::isBundle)
            ?: list(client).values.filter(::isBundle).maxByOrNull { it.length }

    private fun isBundle(url: String) = ".bundle" in url && url.startsWith("http")

    const val SCRIPT_URL_EXPRESSION = """(function () {
  try {
    var m = (globalThis.nativeModuleProxy && globalThis.nativeModuleProxy.SourceCode) ||
      (globalThis.__turboModuleProxy && globalThis.__turboModuleProxy('SourceCode'));
    var c = m && (typeof m.getConstants === 'function' ? m.getConstants() : m);
    return (c && c.scriptURL) || null;
  } catch (e) { return null; }
})()"""

    private suspend fun loadedScriptUrl(client: CdpClient): String? = runCatching {
        val reply = client.send("Runtime.evaluate", kotlinx.serialization.json.buildJsonObject {
            put("expression", JsonPrimitive(SCRIPT_URL_EXPRESSION))
            put("returnByValue", JsonPrimitive(true))
        }, timeoutSeconds = 5)
        // send() returns the reply's result: { result: { type, value } }.
        val result = reply["result"] as? kotlinx.serialization.json.JsonObject
        (result?.get("value") as? JsonPrimitive)?.takeIf { it.isString }?.content
    }.getOrNull()
}
