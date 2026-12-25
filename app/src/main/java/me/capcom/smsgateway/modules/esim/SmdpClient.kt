package me.capcom.smsgateway.modules.esim

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** ES9+ traffic is direct HTTPS to the carrier, with DNS results confined to public addresses. */
internal class SmdpClient(context: Context) {
    private val gson = Gson()
    private val client = buildClient(context)

    fun post(host: String, endpoint: String, body: Map<String, String>, allowEmpty: Boolean = false): JsonObject {
        try {
            val req = Request.Builder().url("https://${ActivationCode.host(host)}/gsma/rsp2/es9plus/$endpoint")
                .header("User-Agent", "gsma-rsp-lpad")
                .header("X-Admin-Protocol", "gsma/rsp/v2.2.0")
                .post(gson.toJson(body).toRequestBody("application/json".toMediaType())).build()
            return client.newCall(req).execute().use { response ->
                check(response.isSuccessful) { "运营商服务器返回 HTTP ${response.code}" }
                val source = requireNotNull(response.body).source()
                check(!source.request(MAX_RESPONSE + 1)) { "运营商响应过大" }
                val data = source.readUtf8()
                if (data.isBlank() && allowEmpty) return@use JsonObject()
                val json = JsonParser.parseString(data).asJsonObject
                val status = json.getAsJsonObject("header")?.getAsJsonObject("functionExecutionStatus")
                val code = status?.get("status")?.asString
                check((allowEmpty && code == null) || code == "Executed-Success" || code == "Executed-WithWarning") {
                    "运营商未接受请求，请检查激活码、确认码或是否已使用"
                }
                json
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: javax.net.ssl.SSLException) {
            error("无法验证运营商服务器的 HTTPS 证书")
        } catch (_: Exception) {
            error("无法完成与运营商服务器的通信")
        }
    }

    companion object {
        private const val MAX_RESPONSE = 6L * 1024 * 1024

        private fun trustManager(store: KeyStore?): X509TrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()

        private fun buildClient(context: Context): OkHttpClient {
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
            val ca = context.assets.open("esim-ci-production.crt").use {
                CertificateFactory.getInstance("X.509").generateCertificates(it)
            }
            require(ca.isNotEmpty())
            ca.forEachIndexed { index, cert -> store.setCertificateEntry("carrier-$index", cert) }
            val device = trustManager(null)
            val carrier = trustManager(store)
            val combined = object : X509TrustManager {
                override fun getAcceptedIssuers() = device.acceptedIssuers + carrier.acceptedIssuers
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                    device.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try { device.checkServerTrusted(chain, authType) }
                    catch (_: java.security.cert.CertificateException) { carrier.checkServerTrusted(chain, authType) }
                }
            }
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(combined), null) }
            return OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, combined)
                .proxy(Proxy.NO_PROXY).dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = Dns.SYSTEM.lookup(hostname).filter(::publicAddress)
                        if (addresses.isEmpty()) throw UnknownHostException("Carrier endpoint must be public")
                        return addresses
                    }
                })
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(12, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()
        }

        private fun publicAddress(ip: InetAddress): Boolean {
            if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
                ip.isSiteLocalAddress || ip.isMulticastAddress) return false
            val bytes = ip.address.map { it.toInt() and 255 }
            return when (ip) {
                is Inet4Address -> bytes[0] in 1..223 && bytes[0] != 127 && bytes[0] != 0 &&
                    !(bytes[0] == 100 && bytes[1] in 64..127) &&
                    !(bytes[0] == 198 && bytes[1] in 18..19)
                is Inet6Address -> (bytes[0] and 0xE0) == 0x20
                else -> false
            }
        }
    }
}

