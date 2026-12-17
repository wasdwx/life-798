package com.water.widget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceDetailParserTest {
    @Test
    fun parsesOfficialNameAndLocationFromHomeEndpoint() {
        val json = JSONObject(
            """
            {
              "code": 0,
              "data": {
                "device": {
                  "id": "DEV123456789012",
                  "name": "一教 &amp; 二楼饮水机",
                  "ep": { "name": "示例大学" },
                  "addr": { "detail": "第一教学楼二楼" }
                }
              }
            }
            """.trimIndent()
        )

        val info = DeviceDetailParser.parse(json, "DEV123456789012")
        assertEquals(
            DeviceLookupInfo(
                id = "DEV123456789012",
                name = "一教 & 二楼饮水机",
                location = "示例大学 · 第一教学楼二楼"
            ),
            info
        )

        val account = Account("13800000000")
        account.rememberDevice(info!!.id, info.name)
        account.selectDevice(info.id)
        assertEquals("一教 & 二楼饮水机", account.deviceDisplayName(info.id))
    }

    @Test
    fun deduplicatesLocationAndFallsBackToInputId() {
        val json = JSONObject(
            """
            {
              "code": 0,
              "data": {
                "device": {
                  "name": "宿舍楼饮水机",
                  "ep": { "name": "示例大学" },
                  "addr": { "detail": "示例大学" }
                }
              }
            }
            """.trimIndent()
        )

        val info = DeviceDetailParser.parse(json, "RAW_DID_01")
        assertEquals(DeviceLookupInfo("RAW_DID_01", "宿舍楼饮水机", "示例大学"), info)
    }

    @Test
    fun returnsNullAndFormatsErrorWhenLookupFails() {
        val expired = JSONObject("""{"code":-99,"msg":"登录状态已过期"}""")
        assertNull(DeviceDetailParser.parse(expired, "D1"))
        assertEquals("登录已过期，请重新登录", DeviceDetailParser.errorMessage(expired, null))

        val missing = JSONObject("""{"code":-1,"msg":"设备不存在"}""")
        assertNull(DeviceDetailParser.parse(missing, "D1"))
        assertEquals("设备不存在", DeviceDetailParser.errorMessage(missing, null))

        assertNull(DeviceDetailParser.parse(null, "D1"))
        assertEquals("timeout", DeviceDetailParser.errorMessage(null, "timeout"))
    }
}
