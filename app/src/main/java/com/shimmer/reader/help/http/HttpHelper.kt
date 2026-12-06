package com.shimmer.reader.help.http

import com.shimmer.reader.constant.AppConst
import com.shimmer.reader.help.CacheManager
import com.shimmer.reader.help.config.AppConfig
import com.shimmer.reader.help.glide.progress.ProgressManager.LISTENER
import com.shimmer.reader.help.glide.progress.ProgressResponseBody
import com.shimmer.reader.help.http.CookieManager.cookieJarHeader
import com.shimmer.reader.help.http.dns.AppDns
import com.shimmer.reader.help.http.dns.DnsScope
import com.shimmer.reader.help.http.dns.withDnsScope
import com.shimmer.reader.help.http.dns.withoutCronet
import com.shimmer.reader.model.ReadManga
import com.shimmer.reader.utils.NetworkUtils
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private data class ProxyClientKey(val proxy: String, val scope: DnsScope)
private val proxyClientCache = object : LinkedHashMap<ProxyClientKey, OkHttpClient>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ProxyClientKey, OkHttpClient>?): Boolean = size > 32
}
private val scopedClients = ConcurrentHashMap<DnsScope, OkHttpClient>()
private val secureScopedClients = ConcurrentHashMap<DnsScope, OkHttpClient>()

val okHttpClient: OkHttpClient get() = getHttpClient(DnsScope.OTHER)
val readingHttpClient: OkHttpClient get() = getHttpClient(DnsScope.READING)
val imageHttpClient: OkHttpClient get() = getHttpClient(DnsScope.IMAGE)
val mediaHttpClient: OkHttpClient get() = getHttpClient(DnsScope.MEDIA)
val syncHttpClient: OkHttpClient get() = getHttpClient(DnsScope.SYNC)
val importHttpClient: OkHttpClient get() = getHttpClient(DnsScope.IMPORT)

/**
 * 严格校验服务端证书的客户端。AI 请求带着用户的 API Key，更新请求要下载并安装 APK，
 * 这两条通道不能跟着书源一起放开证书校验，否则公共 Wi-Fi 上可以被中间人直接拿走。
 */
val secureHttpClient: OkHttpClient get() = getSecureHttpClient(DnsScope.OTHER)

/** AI 请求一律走严格校验，默认服务商都是正规 CA 证书。 */
val aiHttpClient: OkHttpClient get() = getSecureHttpClient(DnsScope.AI)

fun getHttpClient(scope: DnsScope): OkHttpClient = scopedClients.getOrPut(scope) {
    baseHttpClient.newBuilder().withDnsScope(scope).build()
}

fun getSecureHttpClient(scope: DnsScope): OkHttpClient = secureScopedClients.getOrPut(scope) {
    secureBaseHttpClient.newBuilder().withDnsScope(scope).build()
}

val cookieJar by lazy {
    object : CookieJar {

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return emptyList()
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            //临时保存 书源启用cookie选项再添加到数据库
            val cookieBuilder = StringBuilder()
            cookies.forEachIndexed { index, cookie ->
                if (index > 0) cookieBuilder.append(";")
                cookieBuilder.append(cookie.name).append('=').append(cookie.value)
            }
            val domain = NetworkUtils.getSubDomain(url.toString())
            CacheManager.putMemory("${domain}_cookieJar", cookieBuilder.toString())
        }

    }
}

private val baseHttpClient: OkHttpClient by lazy { buildBaseHttpClient(insecureTls = true) }

private val secureBaseHttpClient: OkHttpClient by lazy { buildBaseHttpClient(insecureTls = false) }

private fun buildBaseHttpClient(insecureTls: Boolean): OkHttpClient {
    val specs = arrayListOf(
        ConnectionSpec.MODERN_TLS,
        ConnectionSpec.COMPATIBLE_TLS,
        ConnectionSpec.CLEARTEXT
    )

    val builder = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        // 默认池只有 5 个空闲连接，多源并发搜索/换源时经常排队等连接。
        // 书源站点大多走同一个 CDN，放宽到 10 个空闲连接、保持 5 分钟。
        .connectionPool(ConnectionPool(10, 5L, TimeUnit.MINUTES))
        //.cookieJar(cookieJar = cookieJar)
        .retryOnConnectionFailure(true)
        .connectionSpecs(specs)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor(OkHttpExceptionInterceptor)
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            if (request.header(AppConst.UA_NAME) == null) {
                builder.addHeader(AppConst.UA_NAME, AppConfig.userAgent)
            } else if (request.header(AppConst.UA_NAME) == "null") {
                builder.removeHeader(AppConst.UA_NAME)
            }
            builder.addHeader("Keep-Alive", "300")
            builder.addHeader("Connection", "Keep-Alive")
            builder.addHeader("Cache-Control", "no-cache")
            chain.proceed(builder.build())
        }
        .addNetworkInterceptor { chain ->
            var request = chain.request()
            val enableCookieJar = request.header(cookieJarHeader) != null

            if (enableCookieJar) {
                val requestBuilder = request.newBuilder()
                requestBuilder.removeHeader(cookieJarHeader)
                request = CookieManager.loadRequest(requestBuilder.build())
            }

            val networkResponse = chain.proceed(request)

            if (enableCookieJar) {
                CookieManager.saveResponse(networkResponse)
            }
            networkResponse
        }
    if (insecureTls) {
        // 书源站点大量使用自签或过期证书，只能放行；敏感通道走 secureBaseHttpClient。
        builder.sslSocketFactory(SSLHelper.unsafeSSLSocketFactory, SSLHelper.unsafeTrustManager)
            .hostnameVerifier(SSLHelper.unsafeHostnameVerifier)
    }
    builder.dns(AppDns.resolver(DnsScope.OTHER))
    if (AppConfig.isCronet) {
        if (Cronet.loader?.install() == true) {
            Cronet.interceptor?.let {
                builder.addInterceptor(it)
            }
        }
    }
    builder.addInterceptor(DecompressInterceptor)
    return builder.build().apply {
        val okHttpName =
            OkHttpClient::class.java.name.removePrefix("okhttp3.").removeSuffix("Client")
        val executor = dispatcher.executorService as ThreadPoolExecutor
        val threadName = "$okHttpName Dispatcher"
        executor.threadFactory = ThreadFactory { runnable ->
            Thread(runnable, threadName).apply {
                isDaemon = false
                uncaughtExceptionHandler = OkhttpUncaughtExceptionHandler
            }
        }
    }
}

val okHttpClientManga by lazy {
    imageHttpClient.newBuilder().run {
        val interceptors = interceptors()
        interceptors.add(1) { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            val url = request.url.toString()
            response.newBuilder()
                .body(ProgressResponseBody(url, LISTENER, response.body))
                .build()
        }
        interceptors.add(1) { chain ->
            ReadManga.rateLimiter.withLimitBlocking {
                chain.proceed(chain.request())
            }
        }
        build()
    }
}

/**
 * 缓存代理okHttp
 */
@JvmOverloads
fun getProxyClient(proxy: String? = null, scope: DnsScope = DnsScope.OTHER): OkHttpClient {
    if (proxy.isNullOrBlank()) {
        return getHttpClient(scope)
    }
    val cacheKey = ProxyClientKey(proxy, scope)
    synchronized(proxyClientCache) {
        proxyClientCache[cacheKey]?.let { return it }
    }
    val r = Regex("(http|socks4|socks5)://(.*):(\\d{2,5})(@.*@.*)?")
    // 书源里写代理经常漏协议头（"127.0.0.1:1080"），以前直接 first() 会抛
    // NoSuchElementException，整条书源的所有请求只剩一句「List is empty」，
    // 根本看不出是代理写错了。这里补个默认协议头，真解析不了再给能看懂的提示。
    val normalized = if (proxy.contains("://")) proxy.trim() else "http://${proxy.trim()}"
    val group = r.find(normalized) ?: throw IllegalArgumentException(
        "代理地址格式不对，应为 http://主机:端口 或 socks5://主机:端口：$proxy"
    )
    var username = ""       //代理服务器验证用户名
    var password = ""       //代理服务器验证密码
    val type = if (group.groupValues[1] == "http") "http" else "socks"
    val host = group.groupValues[2]
    val port = group.groupValues[3].toInt()
    if (group.groupValues[4] != "") {
        username = group.groupValues[4].split("@")[1]
        password = group.groupValues[4].split("@")[2]
    }
    if (host != "") {
        val builder = getHttpClient(scope).newBuilder().withoutCronet()
        if (type == "http") {
            // Let OkHttp resolve the proxy host using this client's DNS. The
            // destination hostname still belongs to the proxy.
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port)))
        } else {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port)))
        }
        if (username != "" && password != "") {
            builder.proxyAuthenticator { _, response -> //设置代理服务器账号密码
                if (response.request.header("Proxy-Authorization") != null) return@proxyAuthenticator null
                val credential: String = Credentials.basic(username, password)
                response.request.newBuilder()
                    .header("Proxy-Authorization", credential)
                    .build()
            }
        }
        val proxyClient = builder.build()
        return synchronized(proxyClientCache) {
            proxyClientCache.getOrPut(cacheKey) { proxyClient }
        }
    }
    return getHttpClient(scope)
}
