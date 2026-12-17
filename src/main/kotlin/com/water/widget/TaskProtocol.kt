package com.water.widget

import org.json.JSONObject

/** Request identity is explicit; a token's text cannot identify its platform. */
object TaskProtocol {
    @JvmStatic fun appType(platform: TaskPlatform) = if (platform == TaskPlatform.APP) "1,1" else "1,5"
    @JvmStatic fun version(platform: TaskPlatform) =
        if (platform == TaskPlatform.APP) OfficialProtocol.APP else OfficialProtocol.MINI_TASK
    /** 统一使用官方 App 通道；支付宝小程序登录已移除。 */
    @Suppress("UNUSED_PARAMETER")
    fun preferredPlatform(account: Account) = TaskPlatform.APP
    /** 读取积分/流水统一使用官方 App 通道。 */
    @Suppress("UNUSED_PARAMETER")
    fun preferredReadPlatform(account: Account) = TaskPlatform.APP
    fun token(account: Account, platform: TaskPlatform): String =
        (if (platform == TaskPlatform.APP) account.appToken else account.token).orEmpty()

    @JvmStatic
    fun missionBody(adId: String, score: Int, platform: TaskPlatform): JSONObject =
        JSONObject().put("adId", adId).put("type", 101).apply {
            if (platform == TaskPlatform.APP) {
                require(score > 0) { "任务积分配置无效" }
                put("addScore", score)
                put("addScoreType", 4)
            }
        }

    @JvmStatic
    fun signInBody(adId: String, weekDay: Int, baseScore: Int, platform: TaskPlatform): JSONObject {
        require(weekDay in 1..7 && baseScore >= 0)
        return JSONObject().put("adId", adId).apply {
            put(if (platform == TaskPlatform.APP) "weekday" else "weekDay", weekDay)
            if (platform == TaskPlatform.APP) {
                put("addScore", baseScore)
                put("addScoreType", 1)
            }
        }
    }

    /** 服务端明确返回版本不兼容（如激励视频切至广告平台 SSV 回调后固定报「版本过低」）。 */
    fun isVersionBlockedFailure(json: JSONObject?): Boolean {
        if (json == null || json.optInt("code", -999) == 0) return false
        val msg = json.optString("msg", "")
        return msg.contains("版本过低") || msg.contains("更新APP") || msg.contains("升级最新版")
    }

    /** 同一个任务在当前批次里继续尝试剩余轮次也必然失败（版本拦截 / 已达上限 / 已完成）。 */
    fun shouldSkipRemainingRounds(json: JSONObject?): Boolean {
        if (isVersionBlockedFailure(json)) return true
        if (json == null || json.optInt("code", -999) == 0) return false
        val msg = json.optString("msg", "")
        return msg.contains("上限") || msg.contains("已完成")
    }

    fun failure(json: JSONObject?, error: String?, token: String): String {
        val code = json?.optInt("code", -999)
        val message = when {
            code == -99 -> "登录已过期，请重新完成该平台登录（code=-99）"
            json != null -> "code=$code " + json.optString("msg", "服务端未说明原因")
            else -> error ?: "网络响应为空"
        }
        return if (token.isBlank()) message else message.replace(token, "[Token]")
    }
}
