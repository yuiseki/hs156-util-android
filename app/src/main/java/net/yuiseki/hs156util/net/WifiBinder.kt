package net.yuiseki.hs156util.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket

private const val TAG = "HS156"

/**
 * Wi-Fi ネットワークの監視と、プロセスの通信をその Wi-Fi に bind する役割。
 *
 * ドローン AP (HolystoneFPV-*) はインターネットを持たないため、現代の Android は
 * 既定ではこの Wi-Fi にソケットを流さずモバイル回線へ逃がす。これは Linux 版の
 * policy routing に相当する問題で、解決には取得した [Network] にプロセスを bind する。
 *
 * Wi-Fi への接続自体は人間が手動で行う前提。本クラスは接続済みの Wi-Fi を観測するだけ。
 */
class WifiBinder(context: Context) {
    private val appContext = context.applicationContext
    private val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var wifiNetwork: Network? = null

    @Volatile
    private var callbackSsid: String? = null

    /** ドローン Wi-Fi が切断されたときに呼ばれる (撮影中の復帰用)。 */
    @Volatile
    var onWifiLost: (() -> Unit)? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiNetwork = network
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiNetwork = network
            (caps.transportInfo as? WifiInfo)?.let { callbackSsid = sanitize(it.ssid) }
        }

        override fun onLost(network: Network) {
            if (network == wifiNetwork) {
                wifiNetwork = null
                callbackSsid = null
                Log.w(TAG, "onLost: Wi-Fi 切断を検知")
                onWifiLost?.invoke()
            }
        }
    }

    /** インターネット要件を付けずに Wi-Fi トランスポートのみを監視する (ドローン AP がマッチするように)。 */
    fun startMonitoring() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    fun stopMonitoring() {
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    /**
     * 現在接続中の Wi-Fi SSID を返す。NetworkCallback 由来 (Android 12+ 推奨経路) を優先し、
     * 取れなければ WifiManager にフォールバックする。位置情報権限と位置情報 ON が必要。
     */
    @Suppress("DEPRECATION")
    fun currentSsid(): String? {
        callbackSsid?.let { return it }
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return sanitize(wifi.connectionInfo?.ssid)
    }

    /** プロセス全体の通信を Wi-Fi ネットワークに bind する。成功すれば true。 */
    fun bindProcessToWifi(): Boolean {
        val net = wifiNetwork
        if (net == null) {
            Log.w(TAG, "bindProcessToWifi: wifiNetwork=null (まだ Wi-Fi を補足していない)")
            return false
        }
        val ok = cm.bindProcessToNetwork(net)
        Log.i(TAG, "bindProcessToWifi: network=$net ok=$ok")
        return ok
    }

    /** bind を解除する (他ネットワークへ戻す)。 */
    fun unbind() {
        runCatching { cm.bindProcessToNetwork(null) }
    }

    /** ドローンの指定ポートへ TCP 接続できるかで疎通を確認する。 */
    fun probe(host: String, port: Int, timeoutMs: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeoutMs)
            Log.i(TAG, "probe: $host:$port 接続 OK")
            true
        }
    }.getOrElse { e ->
        Log.w(TAG, "probe: $host:$port 失敗: ${e.message}")
        false
    }

    private fun sanitize(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        if (raw == WifiManager.UNKNOWN_SSID || raw == "<unknown ssid>") return null
        // WifiManager は前後に二重引用符を付けて返すことがある
        return raw.trim('"').takeIf { it.isNotEmpty() }
    }

    companion object {
        const val SSID_PREFIX = "HolystoneFPV-"
        fun isDroneSsid(ssid: String?): Boolean = ssid?.startsWith(SSID_PREFIX) == true
    }
}
