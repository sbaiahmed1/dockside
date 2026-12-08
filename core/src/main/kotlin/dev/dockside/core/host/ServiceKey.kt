package dev.dockside.core.host

/**
 * A project service of the core: `companion object : ServiceKey<X>(::X)` makes `X.getInstance(ctx)` give the
 * one [X] of that project, made the first time it is asked for (like IntelliJ's light project services).
 * The service lives as long as the project's [DocksideContext]: its work runs in [DocksideContext.scope],
 * and if it is [AutoCloseable] it is closed with the context.
 */
abstract class ServiceKey<T : Any>(private val create: (DocksideContext) -> T) {
    fun getInstance(ctx: DocksideContext): T = ctx.service(this, create)
}
