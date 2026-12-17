package com.water.widget

import org.json.JSONObject

/** 从 /ui/app/dev/home/1 响应中提取的设备展示信息。 */
data class DeviceLookupInfo(
    val id: String,
    val name: String,
    val location: String = ""
)

object DeviceDetailParser {
    fun parse(json: JSONObject?, fallbackId: String): DeviceLookupInfo? {
        if (json == null || json.optInt("code", -999) != 0) return null
        val device = json.optJSONObject("data")?.optJSONObject("device") ?: return null
        val id = clean(device.optString("id", "")).ifBlank { fallbackId.trim() }
        if (id.isBlank()) return null
        val name = clean(device.optString("name", ""))
        val epName = clean(device.optJSONObject("ep")?.optString("name", "").orEmpty())
        val addrDetail = clean(device.optJSONObject("addr")?.optString("detail", "").orEmpty())
        val location = when {
            epName.isBlank() -> addrDetail
            addrDetail.isBlank() -> epName
            addrDetail.contains(epName) -> addrDetail
            epName.contains(addrDetail) -> epName
            else -> "$epName · $addrDetail"
        }
        return DeviceLookupInfo(id = id, name = name, location = location)
    }

    fun errorMessage(json: JSONObject?, err: String?): String {
        if (json != null) {
            val code = json.optInt("code", -999)
            if (code == -99) return "登录已过期，请重新登录"
            if (code != 0) {
                val msg = clean(json.optString("msg", ""))
                return msg.ifBlank { "code=$code" }
            }
        }
        return err?.takeIf(String::isNotBlank) ?: "未查到设备信息"
    }

    private fun clean(raw: String): String =
        raw.replace("&amp;", "&")
            .replace("&#38;", "&")
            .replace("amp;", "")
            .trim()
}
