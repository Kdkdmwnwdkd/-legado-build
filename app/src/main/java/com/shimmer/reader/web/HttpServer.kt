package com.shimmer.reader.web

import android.graphics.Bitmap
import fi.iki.elonen.NanoHTTPD
import com.shimmer.reader.api.ReturnData
import com.shimmer.reader.api.controller.BookController
import com.shimmer.reader.api.controller.BookSourceController
import com.shimmer.reader.api.controller.BookSourceWebController
import com.shimmer.reader.api.controller.ReplaceRuleController
import com.shimmer.reader.api.controller.RssSourceController
import com.shimmer.reader.help.coroutine.Coroutine
import com.shimmer.reader.service.WebService
import com.shimmer.reader.utils.GSON
import com.shimmer.reader.utils.LogUtils
import com.shimmer.reader.utils.stackTraceStr
import com.shimmer.reader.web.mcp.McpServer
import com.shimmer.reader.web.utils.AssetsWeb
import kotlinx.coroutines.runBlocking
import okio.Pipe
import okio.buffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class HttpServer(port: Int) : NanoHTTPD(port) {
    private val assetsWeb = AssetsWeb("web")

    override fun serve(session: IHTTPSession): Response {
        WebService.serve()
        var returnData: ReturnData? = null
        val ct = ContentType(session.headers["content-type"]).tryUTF8()
        session.headers["content-type"] = ct.contentTypeHeader
        var uri = session.uri

        val startAt = System.currentTimeMillis()
        LogUtils.d(TAG) {
            "${session.method.name} - $uri - ${redactQuery(session.queryParameterString)} - Start($startAt)"
        }

        try {
            if (!WebAuth.isAllowedOrigin(session.headers)) {
                return plainResponse(Response.Status.FORBIDDEN, "跨站来源不允许访问")
            }
            if (session.method == Method.OPTIONS) {
                val response = newFixedLengthResponse("")
                response.addHeader("Access-Control-Allow-Methods", "GET, POST")
                response.addHeader(
                    "Access-Control-Allow-Headers",
                    "content-type, ${WebAuth.HEADER_TOKEN}, ${WebAuth.LEGACY_HEADER_TOKEN}, authorization"
                )
                session.headers["origin"]?.let {
                    response.addHeader("Access-Control-Allow-Origin", it)
                }
                return response
            }
            if (uri == McpServer.PATH) {
                return serveMcp(session)
            }

            val queryToken = session.parameters[WebAuth.QUERY_TOKEN]?.firstOrNull()
            val authorized = WebAuth.isAuthorized(session.headers, queryToken)

            // 首页：带令牌访问时下发 Cookie 并重定向，把地址栏里的令牌抹掉；
            // 没有令牌时返回授权页，避免直接看到一堆报错的 SPA 界面。
            if (session.method == Method.GET && (uri == "/" || uri == "/index.html")) {
                if (!queryToken.isNullOrEmpty() && authorized) {
                    val response = newFixedLengthResponse(Response.Status.FOUND, "text/html", "")
                    response.addHeader("Location", if (uri == "/") "/" else "/index.html")
                    response.addHeader("Set-Cookie", WebAuth.setCookieHeader())
                    return response
                }
                if (!authorized) {
                    return newFixedLengthResponse(
                        Response.Status.OK,
                        "text/html; charset=utf-8",
                        WebAuth.loginPage(invalid = !queryToken.isNullOrEmpty())
                    ).apply {
                        addHeader("Cache-Control", "no-store")
                        addHeader("X-Content-Type-Options", "nosniff")
                    }
                }
            }

            val apiRequest = uri in POST_ROUTES || uri in GET_ROUTES
            if (apiRequest && !authorized) {
                return unauthorizedResponse(session)
            }

            when (session.method) {
                Method.POST -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val postData = files["postData"]

                    returnData = runBlocking {
                        when (uri) {
                            "/saveBookSource" -> BookSourceController.saveSource(postData)
                            "/saveBookSources" -> BookSourceController.saveSources(postData)
                            "/importBookSource" -> BookSourceWebController.importBookSource(postData)
                            "/importBookSources" -> BookSourceWebController.importBookSources(postData)
                            "/loginBookSource" -> BookSourceWebController.saveLoginData(postData)
                            "/saveBookSourceLogin" -> BookSourceWebController.saveLoginData(postData)
                            "/deleteBookSources" -> BookSourceController.deleteSources(postData)
                            "/saveBook" -> BookController.saveBook(postData)
                            "/deleteBook" -> BookController.deleteBook(postData)
                            "/saveBookProgress" -> BookController.saveBookProgress(postData)
                            "/addLocalBook" -> BookController.addLocalBook(session.parameters, files)
                            "/saveReadConfig" -> BookController.saveWebReadConfig(postData)
                            "/saveRssSource" -> RssSourceController.saveSource(postData)
                            "/saveRssSources" -> RssSourceController.saveSources(postData)
                            "/deleteRssSources" -> RssSourceController.deleteSources(postData)
                            "/saveReplaceRule" -> ReplaceRuleController.saveRule(postData)
                            "/deleteReplaceRule" -> ReplaceRuleController.delete(postData)
                            "/testReplaceRule" -> ReplaceRuleController.testRule(postData)
                            else -> null
                        }
                    }
                }

                Method.GET -> {
                    val parameters = session.parameters

                    returnData = when (uri) {
                        "/getBookSource" -> BookSourceController.getSource(parameters)
                        "/getBookSources" -> BookSourceController.sources
                        "/getBookSourceLoginInfo" -> BookSourceWebController.getLoginData(parameters)
                        "/getBookSourceLogin" -> BookSourceWebController.getLoginData(parameters)
                        "/getBookSourceDiscoverSources" -> BookSourceWebController.getDiscoverSources()
                        "/getBookSourceDiscover" -> BookSourceWebController.getDiscoverSources()
                        "/getBookSourceExploreKinds" -> BookSourceWebController.getDiscoverKinds(parameters)
                        "/getBookSourceExploreBooks" -> BookSourceWebController.getDiscoverBooks(parameters)
                        "/getBookSourceDiscoverBooks" -> BookSourceWebController.getDiscoverBooks(parameters)
                        "/getBookshelf" -> BookController.bookshelf
                        "/getChapterList" -> BookController.getChapterList(parameters)
                        "/refreshToc" -> BookController.refreshToc(parameters)
                        "/getBookContent" -> BookController.getBookContent(parameters)
                        "/cover" -> BookController.getCover(parameters)
                        "/image" -> BookController.getImg(parameters)
                        "/getReadConfig" -> BookController.getWebReadConfig()
                        "/getRssSource" -> RssSourceController.getSource(parameters)
                        "/getRssSources" -> RssSourceController.sources
                        "/getReplaceRules" -> ReplaceRuleController.allRules
                        else -> null
                    }
                }

                else -> Unit
            }

            if (returnData == null) {
                if (uri.endsWith("/"))
                    uri += "index.html"
                return assetsWeb.getResponse(uri)
            }

            val response = if (returnData.data is Bitmap) {
                val outputStream = ByteArrayOutputStream()
                (returnData.data as Bitmap).compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                val byteArray = outputStream.toByteArray()
                outputStream.close()
                val inputStream = ByteArrayInputStream(byteArray)
                newFixedLengthResponse(
                    Response.Status.OK,
                    "image/png",
                    inputStream,
                    byteArray.size.toLong()
                )
            } else {
                val data = returnData.data
                if (data is List<*> && data.size > 3000) {
                    val pipe = Pipe(16 * 1024)
                    Coroutine.async {
                        pipe.sink.buffer().outputStream().bufferedWriter(Charsets.UTF_8).use {
                            GSON.toJson(returnData, it)
                        }
                    }
                    newChunkedResponse(
                        Response.Status.OK,
                        "application/json",
                        pipe.source.buffer().inputStream()
                    )
                } else {
                    newFixedLengthResponse(GSON.toJson(returnData))
                }
            }
            response.addHeader("Access-Control-Allow-Methods", "GET, POST")
            session.headers["origin"]?.let {
                response.addHeader("Access-Control-Allow-Origin", it)
            }
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - ${redactQuery(session.queryParameterString)} - End($startAt)"
            }
            return response
        } catch (e: Exception) {
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - ${redactQuery(session.queryParameterString)} - Error End($startAt)\n$e\n${e.stackTraceStr}"
            }
            return newFixedLengthResponse(e.message)
        }

    }

    private fun serveMcp(session: IHTTPSession): Response {
        if (session.method != Method.POST) {
            return plainResponse(Response.Status.METHOD_NOT_ALLOWED, "MCP endpoint expects POST")
        }
        val queryToken = session.parameters[WebAuth.QUERY_TOKEN]?.firstOrNull()
        if (!WebAuth.isAuthorized(session.headers, queryToken)) {
            return plainResponse(Response.Status.UNAUTHORIZED, "未授权：缺少或错误的 Web 访问令牌")
        }
        val files = HashMap<String, String>()
        session.parseBody(files)
        val result = McpServer.handle(files["postData"].orEmpty())
        if (result.body.isEmpty()) {
            return newFixedLengthResponse(Response.Status.ACCEPTED, "application/json", "").apply {
                result.sessionId?.let { addHeader("Mcp-Session-Id", it) }
            }
        }
        val response = newFixedLengthResponse(
            Response.Status.OK,
            "application/json; charset=utf-8",
            result.body
        )
        result.sessionId?.let { response.addHeader("Mcp-Session-Id", it) }
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun unauthorizedResponse(session: IHTTPSession): Response {
        val body = GSON.toJson(ReturnData().setErrorMsg("未授权：缺少或错误的 Web 访问令牌"))
        val response = newFixedLengthResponse(
            Response.Status.UNAUTHORIZED,
            "application/json; charset=utf-8",
            body
        )
        response.addHeader("Cache-Control", "no-store")
        response.addHeader("WWW-Authenticate", "Bearer realm=\"shimmer\"")
        session.headers["origin"]?.let {
            response.addHeader("Access-Control-Allow-Origin", it)
        }
        return response
    }

    private fun plainResponse(status: Response.Status, text: String): Response {
        return newFixedLengthResponse(status, "text/plain; charset=utf-8", text).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    private fun redactQuery(query: String?): String? {
        if (query.isNullOrEmpty()) return query
        return query.replace(TOKEN_QUERY_REGEX) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}=***"
        }
    }

    companion object {
        private const val TAG = "HttpServer"
        private val TOKEN_QUERY_REGEX = Regex("(^|&|\\?)(token|relay_token)=([^&]*)", RegexOption.IGNORE_CASE)

        private val POST_ROUTES = setOf(
            "/saveBookSource", "/saveBookSources", "/importBookSource", "/importBookSources",
            "/loginBookSource", "/saveBookSourceLogin", "/deleteBookSources", "/saveBook",
            "/deleteBook", "/saveBookProgress", "/addLocalBook", "/saveReadConfig",
            "/saveRssSource", "/saveRssSources", "/deleteRssSources", "/saveReplaceRule",
            "/deleteReplaceRule", "/testReplaceRule"
        )

        private val GET_ROUTES = setOf(
            "/getBookSource", "/getBookSources", "/getBookSourceLoginInfo", "/getBookSourceLogin",
            "/getBookSourceDiscoverSources", "/getBookSourceDiscover", "/getBookSourceExploreKinds",
            "/getBookSourceExploreBooks", "/getBookSourceDiscoverBooks", "/getBookshelf",
            "/getChapterList", "/refreshToc", "/getBookContent", "/cover", "/image",
            "/getReadConfig", "/getRssSource", "/getRssSources", "/getReplaceRules"
        )
    }

}
