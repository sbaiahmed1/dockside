package dev.dockside.daemon.rpc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A request of the protocol: `<domain>.<verb>`, with its parameters and result. */
class Method<P, R>(val name: String, val params: KSerializer<P>, val result: KSerializer<R>)

/** A notification the daemon sends: `<domain>/<event>`, with its payload. */
class Event<T>(val name: String, val payload: KSerializer<T>)

/** No parameters, or no result: encoded as `{}`. */
@Serializable
object Empty

val EMPTY: KSerializer<Empty> = Empty.serializer()
val STRING: KSerializer<String> = String.serializer()

/** An error answered to a request (docs/vscode/foundations/daemon-protocol.md, "Errors and cancellation"). */
class RpcException(val code: Int, message: String, val data: JsonElement? = null) : RuntimeException(message)

object RpcErrors {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    /** The client cancelled the request (`$/cancelRequest`), as in the Language Server Protocol. */
    const val REQUEST_CANCELLED = -32800

    const val NO_DEVICE = -32001
    const val APP_NOT_CONNECTED = -32002
    const val NOT_AVAILABLE = -32003
    const val TIMED_OUT = -32004
    const val PROTOCOL_MISMATCH = -32010
}

/** The JSON settings of the protocol: unknown fields are ignored (an older daemon, a newer client), defaults sent. */
val protocolJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
