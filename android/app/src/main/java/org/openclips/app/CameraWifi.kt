package org.openclips.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import org.openclips.app.proto.WifiCreds
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Joins the camera's WPA2 SoftAP for this app only (WifiNetworkSpecifier). Android shows a one-tap
 * "Connect to Clips…?" prompt; the phone's normal Wi-Fi comes back when [leave] releases the request.
 */
class CameraWifi(ctx: Context) {
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var network: Network? = null

    fun join(creds: WifiCreds, timeoutMs: Long = 90_000): Boolean {
        val spec = WifiNetworkSpecifier.Builder().setSsid(creds.ssid).setWpa2Passphrase(creds.passphrase).build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val got = CountDownLatch(1)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { network = n; got.countDown() }
            override fun onUnavailable() { got.countDown() }
            override fun onLost(n: Network) { if (n == network) network = null }
        }
        callback = cb
        cm.requestNetwork(req, cb)
        got.await(timeoutMs, TimeUnit.MILLISECONDS)
        return network != null
    }

    /** POST a raw protobuf body over the camera network. */
    fun post(baseUrl: String, path: String, body: ByteArray, timeoutMs: Int = 30_000): ByteArray {
        val n = network ?: throw IOException("not on the camera's Wi-Fi")
        val c = n.openConnection(URL(baseUrl.trimEnd('/') + path)) as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code != 200) {
                val err = c.errorStream?.use { String(it.readBytes()) }?.trim().orEmpty()
                throw IOException("HTTP $code on $path: $err")
            }
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    fun leave() {
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        callback = null; network = null
    }
}
