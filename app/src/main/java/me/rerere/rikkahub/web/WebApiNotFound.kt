package me.rerere.rikkahub.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.respond
import me.rerere.rikkahub.web.dto.ErrorResponse

/** Format unmatched routes without replacing a route's explicit error response. */
internal fun StatusPagesConfig.orbisNotFoundFallback() {
    unhandled { call ->
        val status = call.response.status()
        if (status == null || status == HttpStatusCode.NotFound) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("Not Found", 404))
        }
    }
}
