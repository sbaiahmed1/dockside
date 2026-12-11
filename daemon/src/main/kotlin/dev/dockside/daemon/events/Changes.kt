package dev.dockside.daemon.events

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile

/**
 * The changes of a state from now on, without its value now (the client reads that with a request). Not
 * `drop(1)`: a domain's collector starts later than the domain, so a change made in between (a request answered
 * right after `daemon.hello`) would be the first value it sees, and would be dropped as if it were the old one.
 */
fun <T> StateFlow<T>.changes(): Flow<T> {
    val now = value
    return dropWhile { it == now }
}

/** The same for a state computed from others: [now] is its value when the domain starts. */
fun <T> Flow<T>.changesFrom(now: T): Flow<T> = distinctUntilChanged().dropWhile { it == now }
