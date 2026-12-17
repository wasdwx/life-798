package com.water.widget.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskLogFormatterTest {
    @Test
    fun hidesInternalSchedulingDetails() {
        assertNull(
            TaskLogFormatter.format(
                "共 2 个账号，分为 1 个安全通道并发执行；共享账号标识、uid 或 Token 的账号将串行执行。"
            )
        )
        assertNull(TaskLogFormatter.format("[测试账号] 每日签到: 未签到，优先执行"))
    }

    @Test
    fun convertsAccountHeaderToReadableProgress() {
        assertEquals(
            "正在处理：测试账号",
            TaskLogFormatter.format(
                "---------- [测试账号] 通道 1/2，账号 1/2 ----------"
            )
        )
    }

    @Test
    fun keepsMissionResultsAndFinalSummaries() {
        assertNull(TaskLogFormatter.format("[1/8] [APP] 浏览任务 +10分"))
        // 日志按账号分卡片展示后，账号前缀保留在行内。
        assertEquals(
            "[测试账号] [APP] 浏览任务 +10分",
            TaskLogFormatter.format("[测试账号] [APP] 浏览任务：成功 +10分")
        )
        assertEquals("✅ 已提交 +10分", TaskLogFormatter.format("✅ 已提交 +10分"))
        assertEquals(
            "[测试账号] 完成 · 获得 80 分",
            TaskLogFormatter.format("[测试账号] 本账号预计获得 80 分")
        )
        assertEquals(
            "全部完成 · 本次获得 80 分",
            TaskLogFormatter.format("===== 全部完成，本次预计获得 80 分 =====")
        )
        assertEquals(
            "全部完成 · 本次获得 80 分",
            TaskLogFormatter.format("===== 全部完成，本次获得 80 分 =====")
        )
        assertEquals(
            "任务结束 · 部分未完成 · 本次获得 30 分",
            TaskLogFormatter.format("===== 任务结束，部分未完成，本次获得 30 分 =====")
        )
    }

    @Test
    fun keepsEachAccountLineSeparate() {
        val first = TaskLogFormatter.append(emptyList(), "[账号甲] 签到成功 +5分")
        val second = TaskLogFormatter.append(first, "[账号乙] 签到成功 +5分")

        // 不再跨账号合并：每个账号单独一行，由界面按账号分组展示。
        assertEquals(
            listOf("[账号甲] 签到成功 +5分", "[账号乙] 签到成功 +5分"),
            second
        )
    }

    @Test
    fun aggregatesMissionRoundsWithinOneAccount() {
        var logs = emptyList<String>()
        logs = TaskLogFormatter.append(logs, "[账号甲] [APP] 浏览任务 (1/2)：成功 +10分")
        logs = TaskLogFormatter.append(logs, "[账号甲] [APP] 浏览任务 (2/2)：成功 +10分")
        logs = TaskLogFormatter.append(logs, "[账号乙] [APP] 浏览任务 (1/2)：成功 +10分")
        logs = TaskLogFormatter.append(logs, "[账号乙] [支付宝] 浏览任务：成功 +10分")

        assertEquals(
            listOf(
                "[账号甲] [APP] 浏览任务 +20分（10分 × 2）",
                "[账号乙] [APP] 浏览任务 +10分",
                "[账号乙] [支付宝] 浏览任务 +10分"
            ),
            logs
        )
    }

    @Test
    fun recheckMessagesStayUnderTheirAccount() {
        val messages = listOf(
            "复查发现仍有 2 次任务未完成，继续第 2 轮执行",
            "复查确认今日任务已全部完成"
        )
        val logs = messages.fold(emptyList<String>()) { lines, message ->
            TaskLogFormatter.append(lines, "  [测试账号] $message")
        }
        assertEquals(
            listOf(TaskLogGroup("测试账号", messages.asReversed())),
            TaskLogFormatter.groupByAccount(logs)
        )
    }
}
