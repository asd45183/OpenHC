package io.github.gcbond.openhc.wifi

import android.content.Context
import android.util.Log
import io.github.gcbond.openhc.platform.wifi.DirectGroupEvents
import io.github.gcbond.openhc.platform.wifi.LocalHotspotHandle
import io.github.gcbond.openhc.platform.wifi.SupplicantP2pGroupInfo
import io.github.gcbond.openhc.platform.wifi.SupplicantP2pGroupOwner
import io.github.gcbond.openhc.platform.wifi.SupplicantP2pStart
import io.github.gcbond.openhc.platform.wifi.SupplicantP2pSwitch
import org.json.JSONObject
import java.io.File

/**
 * 底层直连的开关：经车机本机 ADB、以 root 跑 [SupplicantP2pMain]。
 *
 * 组名和口令不放在 ADB 输出里，helper 把它们写进应用私有目录里的 `supplicant-p2p.json`（别的应用进不去），
 * 这里读完就删；ADB 输出只有结果状态。首次使用可能要在车机上允许 OpenHC 调试，和「自动打开车机热点」共用同一把 ADB 钥匙。
 */
internal class AdbSupplicantP2pSwitch(private val context: Context) : SupplicantP2pSwitch {
    private val app = context.applicationContext ?: context
    private val jsonFile = File(app.noBackupFilesDir, "supplicant-p2p.json")

    override fun start(frequencyMhz: Int?): SupplicantP2pStart {
        val parent = jsonFile.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        jsonFile.delete()
        val token = "start:${frequencyMhz ?: 0}:${jsonFile.absolutePath}"
        val result = run(token, ask = true)
        val parsed = read()
        jsonFile.delete()
        if (result == AdbSwitchResult.DONE) {
            val group = (parsed as? Parsed.Group)?.info
            if (group != null) {
                Log.i(TAG, "底层直连组建好：$group")
                return SupplicantP2pStart.Ready(group)
            }
            val why = (parsed as? Parsed.Error)?.message?.takeIf { it.isNotBlank() }
            return SupplicantP2pStart.Failed(why ?: "底层 P2P helper 没返回组信息", fatal = true)
        }
        val message = (parsed as? Parsed.Error)?.message?.takeIf { it.isNotBlank() } ?: explain(result)
        return SupplicantP2pStart.Failed(message, fatal = fatal(result))
    }

    override fun stop(interfaceName: String) {
        val token = "stop:$interfaceName"
        val result = run(token, ask = false)
        Log.i(TAG, "拆底层直连组 $interfaceName：$result")
        jsonFile.delete()
    }

    private fun run(token: String, ask: Boolean): AdbSwitchResult {
        val helper = AdbHelper(MAIN_CLASS, HEADER, setOf(token), root = true)
        return LocalAdbRunner(app, helper, TAG).run(token, ask)
    }

    private fun read(): Parsed {
        if (!jsonFile.isFile) return Parsed.None
        return try {
            val json = JSONObject(jsonFile.readText())
            val error = json.optString("error", "")
            if (!json.optBoolean("ok", false)) return Parsed.Error(error)
            val iface = json.optString("iface", "")
            val ssid = json.optString("ssid", "")
            val passphrase = json.optString("passphrase", "").ifEmpty { json.optString("psk", "") }
            val owner = json.optString("goDevAddr", "").takeIf { it.isNotBlank() }
            val freq = json.optInt("freq", 0)
            val localIp = json.optString("localIp", "")
            if (iface.isEmpty() || ssid.isEmpty() || passphrase.isEmpty() || freq <= 0 || localIp.isEmpty()) {
                return Parsed.Error(error.ifBlank { "helper 返回的组信息不完整" })
            }
            Parsed.Group(SupplicantP2pGroupInfo(iface, ssid, passphrase, owner, freq, localIp))
        } catch (e: Exception) {
            Parsed.Error("读底层直连组结果失败：${e.javaClass.simpleName}${e.message?.let { "：$it" } ?: ""}")
        }
    }

    private fun fatal(result: AdbSwitchResult): Boolean = when (result) {
        AdbSwitchResult.ADB_OFF, AdbSwitchResult.NOT_APPROVED, AdbSwitchResult.TLS_ONLY,
        AdbSwitchResult.UNSUPPORTED, AdbSwitchResult.DENIED -> true

        else -> false
    }

    private fun explain(result: AdbSwitchResult): String = when (result) {
        AdbSwitchResult.ADB_OFF -> "车机的网络 ADB 没打开（127.0.0.1:5555 连不上）"
        AdbSwitchResult.NOT_APPROVED -> "车机没有授权 OpenHC 调试，请先在车机上允许"
        AdbSwitchResult.TLS_ONLY -> "这台车机只支持加密的无线调试，底层直连用不了"
        AdbSwitchResult.UNSUPPORTED -> "这台车机的系统里没有可用的 wpa_supplicant P2P 控制口"
        AdbSwitchResult.DENIED -> "车机拒绝了 root/helper 调用"
        AdbSwitchResult.FAILED -> "底层 P2P helper 执行失败（超时或输出不对）"
        AdbSwitchResult.DONE -> "完成"
        AdbSwitchResult.READY -> "检查通过"
        AdbSwitchResult.ALREADY_ON -> "本来就在"
    }

    private sealed interface Parsed {
        object None : Parsed
        class Error(val message: String) : Parsed
        class Group(val info: SupplicantP2pGroupInfo) : Parsed
    }

    private companion object {
        const val TAG = "SupplicantP2p"
        const val MAIN_CLASS = "io.github.gcbond.openhc.wifi.SupplicantP2pMain"
        const val HEADER = "OPENHC_P2P_GROUP"
    }
}

/** 底层直连的总入口：应用侧 ADB 开关 + 平台层的组主。只在框架没有 WiFi 直连服务时用。 */
internal fun createSupplicantP2pGroupOwner(
    context: Context,
    events: DirectGroupEvents,
    log: (String) -> Unit,
): LocalHotspotHandle = SupplicantP2pGroupOwner(context, events, AdbSupplicantP2pSwitch(context), log)
