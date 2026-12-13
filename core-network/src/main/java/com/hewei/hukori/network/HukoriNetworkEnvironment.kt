package com.hewei.hukori.network

import com.hewei.hukori.model.*
import okhttp3.Dns
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.Proxy
import java.net.ProxySelector
import javax.net.SocketFactory

class HukoriNetworkException(val code: String, message: String) : java.io.IOException(message)

data class HukoriRouteBinding(
    val key: String, val sockets: SocketFactory = SocketFactory.getDefault(), val dns: Dns = Dns.SYSTEM,
    val proxy: Proxy? = null, val proxySelector: ProxySelector? = ProxySelector.getDefault(),
)
interface HukoriNetworkEnvironment {
    val identity: String
    val cacheDirectory: File
    fun route(profile: HukoriNetworkProfile): HukoriRouteBinding
    fun cleartextAllowed(host: String): Boolean
    /** The actual network identity must have permission to read this path / content URI. */
    fun openInput(location: String): InputStream
}
interface HukoriCookiePersistence {
    fun read(key: String): String?
    fun write(key: String, value: String)
}
internal fun networkError(error: Throwable): HukoriNetworkError = when(error) {
    is HukoriNetworkException -> HukoriNetworkError(error.code,error.message.orEmpty().take(512))
    is java.util.concurrent.CancellationException -> HukoriNetworkError("CANCELLED","请求已取消")
    is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> HukoriNetworkError("TIMEOUT","请求超过截止时间或读写超时")
    is javax.net.ssl.SSLException -> HukoriNetworkError("TLS","TLS 证书、主机名或握手验证失败")
    is java.net.UnknownHostException -> HukoriNetworkError("DNS","所选网络无法解析主机名")
    is IllegalArgumentException -> HukoriNetworkError("INVALID_REQUEST","请求参数或数据无效")
    is IllegalStateException -> HukoriNetworkError("STATE","当前状态不允许此操作")
    is SecurityException -> HukoriNetworkError("PERMISSION","所选身份或网络不允许此操作")
    else -> HukoriNetworkError("NETWORK","网络操作失败（${error.javaClass.simpleName.take(80)}）")
}
internal fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
internal fun InputStream.readBounded(maximum: Int): ByteArray = use { input ->
    val result=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
    while(true) { val n=input.read(buffer); if(n<0)break; if(n==0)continue; require(result.size()+n<=maximum) { "输入超过预算" }; result.write(buffer,0,n) }
    result.toByteArray()
}

internal fun downloadDigest(spec:HukoriDownloadSpec):String=digest(Wire.json.encodeToString(spec.copy(operation=HukoriDownloadOperation.CREATE,taskId="",mode=HukoriDownloadMode.WAIT,automaticRecovery=true,outputs=emptyList())).toByteArray())
