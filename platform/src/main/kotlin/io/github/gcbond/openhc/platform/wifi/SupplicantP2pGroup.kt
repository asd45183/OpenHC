package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread

/** wpa_supplicant 建好的直连组信息，经 app 里的 ADB 小程序从 P2P-GROUP-STARTED 读回来。toString 不含组名和口令。 */
class SupplicantP2pGroupInfo(
    val interfaceName: String,
    val networkName: String,
    val passphrase: String,
    /** 事件里的 go_dev_addr；组主地址优先用组网卡的硬件地址，拿不到时才用它。 */
    val ownerAddress: String?,
    val frequencyMhz: Int,
    val localIp: String,
) {
    override fun toString() =
        "SupplicantP2pGroupInfo($localIp，$frequencyMhz MHz，网卡 $interfaceName，网络名与密码不显示)"
}

/** 底层建组的结果。 */
sealed interface SupplicantP2pStart {
    class Ready(val group: SupplicantP2pGroupInfo) : SupplicantP2pStart

    /** [fatal] 为真表示 ADB/root/控制口这类问题，换频率也一样，不用再试。 */
    class Failed(val message: String, val fatal: Boolean = false) : SupplicantP2pStart
}

/** 应用侧实现的底层 P2P 开关（经车机本机 ADB、root 跑 wpa_supplicant）。方法阻塞。 */
interface SupplicantP2pSwitch {
    /** [frequencyMhz] 为 null 时交给 wpa_supplicant 自己选频。 */
    fun start(frequencyMhz: Int?): SupplicantP2pStart

    fun stop(interfaceName: String)
}

/**
 * 框架没有 WiFi Direct 服务时的直连组主：用自己的 wpa_supplicant P2P 实例建 autonomous GO，
 * 仍产出原有的 [DirectGroup]（组名、口令、组主 MAC、频率、组网卡地址），后面的握手和连接串逻辑不变。
 *
 * - 不改 /system、/vendor，也不开热点；只在运行时建临时组，断开/失败/进程重来时拆掉。
 * - 先按 [DirectGroupRules.plan] 依次试频点；app 侧 ADB/root 出问题（[SupplicantP2pStart.Failed.fatal]）就立即停，不再白试。
 * - 组建好后每 [WATCH_MS] 看一次组网卡上的地址还在不在，没了按组丢了报。
 */
@SuppressLint("MissingPermission")
class SupplicantP2pGroupOwner(
    context: Context,
    private val events: DirectGroupEvents,
    private val switch: SupplicantP2pSwitch,
    private val log: (String) -> Unit,
) : LocalHotspotHandle {
    private val app = context.applicationContext ?: context
    private val thread = HandlerThread("OpenHC-SupplicantP2p").also { it.start() }
    private val handler = Handler(thread.looper)

    /** 只在建组线程上读写。 */
    private var stopped = false

    /** 任意线程的 stop() 先置这个；建组调用阻塞在 ADB 上时，回来后据此收尾。 */
    @Volatile
    private var stopRequested = false

    private var plan: List<Int?> = emptyList()
    private var index = 0
    private var requested: Int? = null
    private var built: DirectGroup? = null
    private var lastFailure = ""
    private var cellular: ConnectivityManager.NetworkCallback? = null
    private val watch = Runnable { watchGroup() }

    override fun start() {
        handler.post { begin() }
    }

    override fun stop() {
        stopRequested = true
        handler.post { end() }
    }

    private fun begin() {
        if (stopped || stopRequested) return
        if (!wifiEnabled()) return fail("车机 WiFi 关着，建不了直连组；请先打开车机 WiFi")
        val station = stationFrequency()
        val fiveGhz = fiveGhzSupported()
        plan = DirectGroupRules.plan(station)
            .filter { it == null || !DirectGroupRules.isFiveGhz(it) || fiveGhz }
        if (plan.isEmpty()) plan = listOf(null)
        log(
            "开始建直连组（底层 wpa_supplicant）：车机 WiFi ${if (station > 0) "连在 $station MHz" else "没连"}，" +
                "依次试 ${plan.joinToString("、") { label(it) }}",
        )
        attempt(0)
    }

    private fun attempt(i: Int) {
        if (stopped || stopRequested) return
        if (i >= plan.size) {
            return fail(if (lastFailure.isNotEmpty()) "试过的频率都没建成直连组：$lastFailure" else "试过的频率都没建成直连组")
        }
        index = i
        requested = plan[i]
        log("按 ${label(requested)} 请求底层 P2P 组（wpa_supplicant）")
        val result = try {
            switch.start(requested)
        } catch (e: RuntimeException) {
            SupplicantP2pStart.Failed("底层 P2P helper 出错：${describe(e)}")
        }
        if (stopRequested) {
            if (result is SupplicantP2pStart.Ready) {
                runCatching { switch.stop(result.group.interfaceName) }
            }
            end()
            return
        }
        when (result) {
            is SupplicantP2pStart.Failed -> {
                lastFailure = result.message
                log("按 ${label(requested)} 没建成底层直连组：${result.message}")
                if (result.fatal) fail(result.message) else next()
            }

            is SupplicantP2pStart.Ready -> ready(result.group)
        }
    }

    private fun next() {
        if (stopped || stopRequested) return
        if (index + 1 >= plan.size) {
            return fail(if (lastFailure.isNotEmpty()) "试过的频率都没建成直连组：$lastFailure" else "试过的频率都没建成直连组")
        }
        handler.postDelayed({ attempt(index + 1) }, RETRY_GAP_MS)
    }

    private fun ready(info: SupplicantP2pGroupInfo) {
        if (stopped || stopRequested) {
            runCatching { switch.stop(info.interfaceName) }
            end()
            return
        }
        val iface = info.interfaceName
        val name = info.networkName
        val pass = info.passphrase
        if (iface.isEmpty() || name.isEmpty() || pass.isEmpty()) {
            runCatching { switch.stop(iface) }
            return fail("底层直连组没返回完整的组名、口令或网卡")
        }
        if (!LocalHotspotRules.isWifiChannelFrequency(info.frequencyMhz)) {
            runCatching { switch.stop(iface) }
            return fail("直连组建在 ${info.frequencyMhz} MHz，不是 2.4 / 5 GHz 的信道")
        }
        val observedIp = ipv4Of(iface)
        val ip = observedIp ?: info.localIp.takeIf { it.isNotBlank() }
        if (ip == null) {
            runCatching { switch.stop(iface) }
            return fail("底层直连组网卡上没有地址")
        }
        if (observedIp == null) log("读不到直连组网卡上的地址，按 helper 配的 ${info.localIp} 发连接串")

        val interfaceMac = InterfaceAddresses.hardwareAddress(iface)
        val linkLocal = InterfaceAddresses.linkLocalMac(iface)
        val (mac, source) = DirectGroupRules.pickOwnerMac(interfaceMac, info.ownerAddress, linkLocal)
        log(
            "组主 MAC 的来源：直连网卡 $iface 的硬件地址 ${MacText.mask(MacText.of(interfaceMac) ?: "读不到")}，" +
                "由它的 IPv6 链路本地地址反推 ${MacText.mask(linkLocal ?: "推不出")}，" +
                "组信息里的组主地址 ${MacText.mask(MacText.normalize(info.ownerAddress) ?: info.ownerAddress ?: "读不到")}；用 ${source.label}",
        )
        InterfaceAddresses.crossCheck(MacText.of(interfaceMac), linkLocal)?.let(log)
        if (source == DirectMacSource.PLACEHOLDER) log("读不到直连网卡的真实 MAC，连接串里的组主 MAC 用占位值")
        if (stopRequested) {
            runCatching { switch.stop(iface) }
            end()
            return
        }
        val group = DirectGroup(ip, name, mac, pass, info.frequencyMhz, iface, source, requested, frequencyReadBack = true)
        built = group
        holdCellular()
        log("直连组建好了：$group" + if (requested != null && requested != info.frequencyMhz) "；实际频率和申请的不一样" else "")
        if (!stopRequested) events.onReady(group)
        handler.postDelayed(watch, WATCH_MS)
    }

    private fun watchGroup() {
        if (stopped || stopRequested) return
        val group = built ?: return
        if (ipv4Of(group.interfaceName) != group.localIp) {
            lose("直连组没了（网卡 ${group.interfaceName} 上没有地址了）")
        } else {
            handler.postDelayed(watch, WATCH_MS)
        }
    }

    private fun fail(message: String) {
        if (stopped) return
        stopped = true
        handler.removeCallbacksAndMessages(null)
        releaseCellular()
        log("直连组没建成：$message")
        if (!stopRequested) events.onFailed(message)
        thread.quitSafely()
    }

    private fun lose(message: String) {
        if (stopped) return
        stopped = true
        handler.removeCallbacksAndMessages(null)
        releaseCellular()
        val group = built
        built = null
        log(message)
        if (group != null) runCatching { switch.stop(group.interfaceName) }
        if (!stopRequested) events.onLost(message)
        thread.quitSafely()
    }

    private fun end() {
        if (stopped) return
        stopped = true
        handler.removeCallbacksAndMessages(null)
        releaseCellular()
        val group = built
        built = null
        if (group != null) {
            log("拆掉直连组")
            runCatching { switch.stop(group.interfaceName) }
        }
        thread.quitSafely()
    }

    /**
     * 按住车机的蜂窝网络请求，直到组拆掉。没有蜂窝网络的车机上请求一直等着，不影响什么。
     * 要「改网络状态」权限（普通权限，清单里声明即可）。
     */
    private fun holdCellular() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {}
        try {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
            cellular = callback
            log("按住车机的蜂窝网络（免得 4G 退到后台后系统清掉直连上的连接）")
        } catch (e: SecurityException) {
            log("按不住车机的蜂窝网络（${describe(e)}）：有自带 4G 的车机上，直连可能在手机关热点约 30 秒后断开")
        } catch (e: RuntimeException) {
            log("按不住车机的蜂窝网络（${describe(e)}）")
        }
    }

    private fun releaseCellular() {
        val callback = cellular ?: return
        cellular = null
        try {
            (app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(callback)
        } catch (e: RuntimeException) {
            // 放不掉也无妨：进程退出时系统会清掉。
        }
    }

    private fun fiveGhzSupported(): Boolean = try {
        (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.is5GHzBandSupported == true
    } catch (e: RuntimeException) {
        false
    }

    private fun wifiEnabled(): Boolean = try {
        (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
    } catch (e: RuntimeException) {
        false
    }

    /** 车机作为终端正连着的 WiFi 的频率，没连为 0。 */
    @Suppress("DEPRECATION")
    private fun stationFrequency(): Int = try {
        val info = (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
        if (info == null || info.ipAddress == 0) 0 else info.frequency.coerceAtLeast(0)
    } catch (e: RuntimeException) {
        0
    }

    private fun ipv4Of(name: String): String? = InterfaceAddresses.ipv4Snapshot()[name]?.firstOrNull()

    private fun label(frequency: Int?): String = frequency?.let { "$it MHz" } ?: "由系统定"

    private fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")

    private companion object {
        /** 建好以后查组还在不在的间隔。 */
        const val WATCH_MS = 3_000L

        /** 两个频点之间的间隔。 */
        const val RETRY_GAP_MS = 300L
    }
}
