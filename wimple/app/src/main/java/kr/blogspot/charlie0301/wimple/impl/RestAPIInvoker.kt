package kr.blogspot.charlie0301.wimple.impl

import android.util.Log
import kr.blogspot.charlie0301.wimple.impl.util.Utils
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject
import java.util.Calendar
import java.util.HashMap
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

internal class RestAPIInvoker(private val wimple: IWimpleImpl) {

    private val xapiKey: String
        get() {
            val sb = StringBuilder()

            sb.append("app_id=")
            sb.append(wimple.appid)
            sb.append(",token=")
            sb.append(wimple.token)

            sb.append(",nounce=")
            sb.append(wimple.sequence!!.toString())
            sb.append(",timestamp=")
            sb.append(Calendar.getInstance().timeInMillis)

            sb.append(",signiture=")
            val signature = Utils.sha1(wimple.vo42iw5me4vxz + '|'.toString() + wimple.tokenSecret)
            sb.append(signature)
            return sb.toString()
        }

    internal enum class HTTPMethod {
        GET, POST, PUT, DELETE
    }

    /**
     * One request's answer. [json] is null when none could be read. [maybeDelivered] is true
     * when that happened after the request may have reached the server (the answer timed out
     * or broke off, or a 2xx body could not be read): a write may then have taken effect, and
     * the caller must not report it as refused.
     */
    class Reply(@JvmField val json: JSONObject?, @JvmField val maybeDelivered: Boolean)

    fun invokeRESTAPI(method: HTTPMethod, path: String, params: String): JSONObject? =
        call(method, path, params).json

    fun call(method: HTTPMethod, path: String, params: String): Reply {
        try {
            Log.d(LOG_TAG, "Invoke REST API, $method , Path=$path")
            val host = wimple.servicehost ?: ""
            val url = if (host.endsWith("/") && path.startsWith("/")) {
                host + path.substring(1)
            } else if (!host.endsWith("/") && !path.startsWith("/")) {
                "$host/$path"
            } else {
                host + path
            }

            val mediaType = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
            val requestBuilder = Request.Builder()
                .url(url)
                .header("X-API-KEY", xapiKey)

            when (method) {
                HTTPMethod.GET -> requestBuilder.get()
                HTTPMethod.POST -> requestBuilder.post(SentOnceBody(params, mediaType))
                HTTPMethod.PUT -> requestBuilder.put(SentOnceBody(params, mediaType))
                HTTPMethod.DELETE -> requestBuilder.delete(SentOnceBody("", null))
            }

            val request = requestBuilder.build()
            // A write is sent once (see SentOnceBody).
            val http = if (method == HTTPMethod.GET) client else writeClient
            http.newCall(request).execute().use { response ->
                val output = response.body?.string() ?: ""

                @Suppress("ConstantConditionIf")
                if (isNeedToPrintResult) {
                    Log.d(LOG_TAG, "result -------------------------------------------------")
                    Log.d(LOG_TAG, output)
                    Log.d(LOG_TAG, "result -------------------------------------------------")
                }

                if (response.code != 200 && response.code != 201) {
                    Log.w(LOG_TAG, "Failed : HTTP error code : ${response.code}")
                    // Whooing's own code (402 quota, 405 invalid token) may ride on an HTTP
                    // error status; hand that body back so the caller can act on it. The
                    // caller treats any code outside 2xx as a failure either way.
                    return Reply(runCatching { JSONObject(output) }.getOrNull()?.takeIf { it.has("code") }, false)
                }

                return try {
                    Reply(JSONObject(output), false)
                } catch (e: JSONException) {
                    // The server said yes but the body is unreadable: what it did is unknown.
                    Log.w(LOG_TAG, "unreadable answer for $method")
                    Reply(null, true)
                }
            }
        } catch (e: Exception) {
            Log.d(LOG_TAG, "REST Invocation is failed!!!")
            e.printStackTrace()
            return Reply(null, mayHaveReachedServer(e))
        }
    }

    fun invokeRESTAPIForMap(path: String, params: String): Map<String, String> {
        val list = HashMap<String, String>()
        val `object` = invokeRESTAPI(HTTPMethod.POST, path, params) ?: return list
        // An error body (see invokeRESTAPI) is a failure here: the auth callers read the map
        // as "the token fields" and treat an empty one as a failed exchange.
        val code = `object`.optString("code")
        if (code.isNotEmpty() && !code.startsWith("2")) return list

        try {
            val iterator = `object`.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                val value = `object`.getString(key)

                list[key] = value
                @Suppress("ConstantConditionIf")
                if (isNeedToPrintResult) {
                    Log.e(LOG_TAG, "key=$key, value=$value")
                }
            }
        } catch (e: JSONException) {
            return list
        }

        return list
    }

    companion object {
        private const val LOG_TAG = "RestAPIInvoker"
        private const val isNeedToPrintResult = false

        /** Looks the host up; a test names its own addresses. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var dns: Dns = Dns.SYSTEM

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .dns(object : Dns {
                    override fun lookup(hostname: String) = dns.lookup(hostname)
                })
                .build()
        }

        /**
         * For POST, PUT and DELETE: on a fresh connection each time, so a connection the
         * server dropped while idle can't break the request midway.
         */
        private val writeClient: OkHttpClient by lazy {
            client.newBuilder()
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build()
        }

        /** False only for failures that happen before anything is sent: no such host, no connection. */
        @JvmStatic
        internal fun mayHaveReachedServer(e: Throwable): Boolean = when (e) {
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> false
            is SocketTimeoutException -> e.message?.contains("connect", ignoreCase = true) != true
            is SSLHandshakeException -> false
            else -> true
        }
    }
}

/**
 * A write's body, which OkHttp may send only once. Resending it, unseen, when the connection
 * breaks could store the entry twice. While nothing has been sent it still goes on to the
 * host's next address: Whooing has several, and turning retries off altogether made a write
 * fail on one unreachable address where a read went through.
 */
private class SentOnceBody(content: String, private val type: MediaType?) : RequestBody() {
    private val bytes = content.toByteArray(Charsets.UTF_8)
    override fun contentType() = type
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}
