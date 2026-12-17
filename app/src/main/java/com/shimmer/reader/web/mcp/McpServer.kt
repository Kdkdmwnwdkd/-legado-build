package com.shimmer.reader.web.mcp

import com.shimmer.reader.BuildConfig
import com.shimmer.reader.help.ai.AiToolRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 把应用内的 AI 工具暴露成一个 MCP（Model Context Protocol）服务端。
 *
 * 只实现 MCP 的 JSON-RPC over HTTP 最小闭环：initialize / tools/list / tools/call / ping，
 * 够 Claude Code、Codex 这类客户端直接连上来查书架、搜书、读写书源、跑调试。
 * 工具清单复用应用自己的 [AiToolRegistry]，用户在 AI 工具设置里关了哪些，这里就少哪些。
 */
object McpServer {

    const val PATH = "/mcp"
    private const val PROTOCOL_VERSION = "2025-06-18"
    private val SUPPORTED_PROTOCOL_VERSIONS = setOf("2025-06-18", "2025-03-26", "2024-11-05")
    private const val TOOL_TIMEOUT_MS = 180_000L

    private val callMutex = Mutex()

    data class Result(
        val body: String,
        val sessionId: String? = null
    )

    fun handle(body: String): Result {
        val request = runCatching { JSONObject(body) }.getOrNull()
            ?: return Result(errorResponse(null, -32700, "Parse error").toString())
        val method = request.optString("method", "")
        val id = if (request.has("id")) request.opt("id") else null
        if (id == null) {
            // JSON-RPC notification（例如 notifications/initialized）不需要响应体
            return Result("")
        }
        val params = request.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> {
                val requested = params.optString("protocolVersion")
                val protocol = if (requested in SUPPORTED_PROTOCOL_VERSIONS) requested else PROTOCOL_VERSION
                val result = JSONObject()
                    .put("protocolVersion", protocol)
                    .put(
                        "capabilities",
                        JSONObject().put(
                            "tools",
                            JSONObject().put("listChanged", false)
                        )
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "shimmer-reader")
                            .put("version", BuildConfig.VERSION_NAME)
                    )
                Result(successResponse(id, result).toString(), UUID.randomUUID().toString())
            }

            "ping" -> Result(successResponse(id, JSONObject()).toString())

            "tools/list" -> {
                val tools = runCatching { loadTools() }.getOrElse {
                    return Result(errorResponse(id, -32603, it.message ?: "Failed to load tools").toString())
                }
                val list = JSONArray()
                tools.forEach { tool ->
                    val fn = tool.definition.optJSONObject("function") ?: tool.definition
                    val name = fn.optString("name").ifBlank { tool.name }
                    val inputSchema = fn.optJSONObject("parameters")
                        ?: JSONObject().put("type", "object").put("properties", JSONObject())
                    list.put(
                        JSONObject()
                            .put("name", name)
                            .put("description", fn.optString("description"))
                            .put("inputSchema", inputSchema)
                    )
                }
                Result(
                    successResponse(
                        id,
                        JSONObject().put("tools", list)
                    ).toString()
                )
            }

            "tools/call" -> Result(runBlocking { callTool(id, params).toString() })

            "resources/list" -> Result(
                successResponse(id, JSONObject().put("resources", JSONArray())).toString()
            )

            "prompts/list" -> Result(
                successResponse(id, JSONObject().put("prompts", JSONArray())).toString()
            )

            else -> Result(errorResponse(id, -32601, "Method not found: $method").toString())
        }
    }

    private suspend fun callTool(id: Any?, params: JSONObject): JSONObject {
        val name = params.optString("name")
        if (name.isBlank()) {
            return errorResponse(id, -32602, "Missing tool name")
        }
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val tool = runCatching { loadTools() }.getOrNull()?.firstOrNull { it.name == name }
            ?: return toolResult(id, false, "Unknown or disabled tool: $name")
        val output = callMutex.withLock {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(TOOL_TIMEOUT_MS) {
                        tool.execute(args)
                    } ?: "工具执行超时（${TOOL_TIMEOUT_MS / 1000} 秒）"
                }
            }.getOrElse { error ->
                error.message ?: error.javaClass.simpleName
            }
        }
        val isError = runCatching {
            val parsed = JSONObject(output)
            parsed.optBoolean("ok", true).not() || parsed.optBoolean("isSuccess", true).not()
        }.getOrDefault(false)
        return toolResult(id, isError, output)
    }

    private fun loadTools() = runBlocking(Dispatchers.IO) {
        AiToolRegistry.resolveAvailableTools(includeMcp = false)
    }

    private fun toolResult(id: Any?, isError: Boolean, text: String): JSONObject {
        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", text)
        )
        return successResponse(
            id,
            JSONObject()
                .put("content", content)
                .put("isError", isError)
        )
    }

    private fun successResponse(id: Any?, result: JSONObject): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("result", result)
    }

    private fun errorResponse(id: Any?, code: Int, message: String): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
    }
}
