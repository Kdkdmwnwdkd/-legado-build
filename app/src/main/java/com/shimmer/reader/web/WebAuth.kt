package com.shimmer.reader.web

import com.shimmer.reader.help.config.AppConfig
import com.shimmer.reader.utils.NetworkUtils
import java.net.URI
import java.security.MessageDigest

/**
 * Web 服务 / WebSocket / MCP 的访问控制。
 *
 * 以前 Web 服务只要打开，同一局域网里谁都能调用：看书架、改书源、甚至跑调试。
 * 这里统一收口成一个访问令牌（首次使用自动生成，存在不参与备份的私有 prefs 里）。
 *
 * 三种携带方式都认，覆盖不同使用场景：
 * - `X-Shimmer-Token` 头：脚本、MCP 客户端等非浏览器调用；
 * - Cookie：浏览器打开带令牌的链接后自动记住，前端不用改代码；
 * - query `token`：方便把带令牌的链接直接粘到浏览器里。
 */
object WebAuth {

    const val HEADER_TOKEN = "X-Shimmer-Token"
    const val LEGACY_HEADER_TOKEN = "X-Legado-Token"
    const val COOKIE_NAME = "shimmer_web_token"
    const val QUERY_TOKEN = "token"
    private const val COOKIE_MAX_AGE = 30L * 24 * 60 * 60

    fun token(): String = AppConfig.webServiceToken

    fun headerToken(headers: Map<String, String>): String? {
        val custom = headerValue(headers, HEADER_TOKEN) ?: headerValue(headers, LEGACY_HEADER_TOKEN)
        if (!custom.isNullOrBlank()) return custom.trim()
        val auth = headerValue(headers, "Authorization")?.trim() ?: return null
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun cookieToken(headers: Map<String, String>): String? {
        val cookie = headerValue(headers, "Cookie") ?: return null
        return cookie.split(';')
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("$COOKIE_NAME=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }
    }

    fun isAuthorized(headers: Map<String, String>, queryToken: String? = null): Boolean {
        val expected = token()
        if (expected.isEmpty()) return false
        val candidates = listOfNotNull(headerToken(headers), cookieToken(headers), queryToken)
        return candidates.any { matches(it, expected) }
    }

    fun setCookieHeader(): String =
        "$COOKIE_NAME=${token()}; Path=/; HttpOnly; SameSite=Strict; Max-Age=$COOKIE_MAX_AGE"

    /**
     * 浏览器请求带 Origin 时，只放行本机地址与局域网地址。
     *
     * 这样恶意网页即使知道局域网里的 IP，也没法在用户浏览器里读书架或改书源；
     * 同时顺手挡住 DNS rebinding —— 攻击者域名解析到本机 IP 时，Origin 仍是那个域名，
     * 不在白名单里。
     */
    fun isAllowedOrigin(headers: Map<String, String>): Boolean {
        val origin = headerValue(headers, "Origin")?.trim().orEmpty()
        if (origin.isEmpty()) return true
        if (origin.equals("null", ignoreCase = true)) return false
        val host = runCatching { URI(origin).host }.getOrNull() ?: return false
        return isAllowedHost(host)
    }

    fun isAllowedHost(host: String): Boolean {
        val normalized = hostOnly(host)
        if (normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1") return true
        val localIps = runCatching {
            NetworkUtils.getLocalIPAddress().mapNotNull { it.hostAddress?.lowercase() }
        }.getOrDefault(emptyList())
        return normalized in localIps
    }

    fun loginPage(invalid: Boolean): String = """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <title>阅读 Web 服务</title>
          <style>
            body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
                   background: #f5f5f5; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", sans-serif; }
            .card { width: min(420px, 88vw); background: #fff; border-radius: 12px; padding: 28px 24px;
                    box-shadow: 0 2px 12px rgba(0,0,0,.08); }
            h1 { margin: 0 0 8px; font-size: 20px; color: #222; }
            p { margin: 0 0 16px; font-size: 14px; line-height: 1.6; color: #666; }
            input { width: 100%; box-sizing: border-box; padding: 12px; font-size: 15px; border: 1px solid #ddd;
                    border-radius: 8px; outline: none; }
            input:focus { border-color: #4a7dff; }
            button { width: 100%; margin-top: 12px; padding: 12px; font-size: 15px; border: 0; border-radius: 8px;
                     background: #4a7dff; color: #fff; }
            .err { margin: 0 0 12px; color: #d33; font-size: 13px; }
          </style>
        </head>
        <body>
          <div class="card">
            <h1>阅读 Web 服务</h1>
            <p>
              这个服务已经开启访问令牌校验。请在 App 的「我的 → 其他设置」里点
              「复制 Web 访问地址」，把带令牌的链接直接打开，或者把链接里的令牌填在下面。
            </p>
            ${if (invalid) "<p class=\"err\">令牌不正确，请重新复制。</p>" else ""}
            <form method="get" action="/">
              <input type="password" name="token" placeholder="Web 访问令牌" autocomplete="off" required>
              <button type="submit">进入</button>
            </form>
          </div>
        </body>
        </html>
    """.trimIndent()

    private fun headerValue(headers: Map<String, String>, name: String): String? {
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun matches(actual: String, expected: String): Boolean {
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    private fun hostOnly(value: String): String {
        val v = value.trim().lowercase()
        if (v.startsWith("[")) return v.substringAfter('[').substringBefore(']')
        if (v.count { it == ':' } > 1) return v
        return v.substringBefore(':')
    }
}
