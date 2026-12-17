package com.shimmer.reader.web

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import com.shimmer.reader.service.WebService
import com.shimmer.reader.web.socket.*

class WebSocketServer(port: Int) : NanoWSD(port) {

    override fun serve(session: NanoHTTPD.IHTTPSession): Response {
        if (isWebsocketRequested(session) && session.uri in WEBSOCKET_ROUTES) {
            if (!WebAuth.isAllowedOrigin(session.headers)) {
                return forbidden("跨站来源不允许访问")
            }
            val queryToken = session.parameters[WebAuth.QUERY_TOKEN]?.firstOrNull()
            if (!WebAuth.isAuthorized(session.headers, queryToken)) {
                return forbidden("未授权：缺少或错误的 Web 访问令牌")
            }
        }
        return super.serve(session)
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket? {
        WebService.serve()
        return when (handshake.uri) {
            "/bookSourceDebug" -> {
                BookSourceDebugWebSocket(handshake)
            }
            "/rssSourceDebug" -> {
                RssSourceDebugWebSocket(handshake)
            }
            "/searchBook" -> {
                BookSearchWebSocket(handshake)
            }
            else -> null
        }
    }

    private fun forbidden(message: String): Response {
        return newFixedLengthResponse(
            Response.Status.FORBIDDEN,
            "text/plain; charset=utf-8",
            message
        ).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    companion object {
        private val WEBSOCKET_ROUTES = setOf(
            "/bookSourceDebug",
            "/rssSourceDebug",
            "/searchBook"
        )
    }
}
