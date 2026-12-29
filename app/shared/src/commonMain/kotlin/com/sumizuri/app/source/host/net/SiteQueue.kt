package com.sumizuri.app.source.host.net

import com.sumizuri.app.data.text.nowMillis
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.statement.request
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

// The most requests any site gets at once.
internal const val MostAtOnce = 50

// How many good answers it takes to try one more at a site that was busy before, so it is not annoyed again and again.
private const val TryMoreAfter = 200

// The engine of the sources and the pictures, as the usual one lets only a few requests go to one site at once.
internal expect fun siteEngine(): HttpClientEngine

// Has the requests of a web client wait in the queue of their site, which every client shares, and keep their place until the whole answer is read.
internal val QueuesBySite = createClientPlugin("QueuesBySite") {
    onRequest { request, _ ->
        val queue = siteQueue(request.url.host)
        queue.enter()
        request.executionContext.invokeOnCompletion(queue::leave)
    }
    onResponse { response ->
        busyWait(response.status.value, response.headers)?.let(siteQueue(response.request.url.host)::busy)
    }
}

private val queues = MutableStateFlow<Map<String, SiteQueue>>(emptyMap())

private fun siteQueue(host: String): SiteQueue {
    val site = host.lowercase()
    return queues.updateAndGet { if (site in it) it else it + (site to SiteQueue()) }.getValue(site)
}

// The requests to one site, from everything that asks it. More go out at once while it answers well, and fewer after it says it is busy.
private class SiteQueue {
    private data class State(val running: Int = 0, val limit: Int = 6, val good: Int = 0, val restUntil: Long = 0)

    private val state = MutableStateFlow(State())

    suspend fun enter() {
        while (true) {
            val free = state.first { it.running < it.limit }
            val rest = free.restUntil - nowMillis()
            if (rest > 0) {
                delay(rest.milliseconds)
            } else if (state.compareAndSet(free, free.copy(running = free.running + 1))) {
                return
            }
        }
    }

    fun leave(failure: Throwable?) = state.update {
        (if (failure == null) it.answered() else it).copy(running = it.running - 1)
    }

    // The limit only grows while it is what holds requests back.
    private fun State.answered(): State = when {
        running < limit || limit == MostAtOnce -> this
        good + 1 < (if (restUntil == 0L) limit else TryMoreAfter) -> copy(good = good + 1)
        else -> copy(limit = limit + 1, good = 0)
    }

    // The site asked for a break. Of requests sent together only the first one to hear it lowers the limit.
    fun busy(wait: Duration) {
        val now = nowMillis()
        state.update {
            it.copy(
                limit = if (it.restUntil > now) it.limit else maxOf(1, it.limit * 3 / 4),
                good = 0,
                restUntil = maxOf(it.restUntil, now + wait.inWholeMilliseconds),
            )
        }
    }
}
