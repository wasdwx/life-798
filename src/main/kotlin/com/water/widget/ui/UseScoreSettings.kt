package com.water.widget.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ToggleOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.water.widget.AccountStore
import com.water.widget.IlifeApi
import com.water.widget.UseScorePreference
import com.water.widget.UseScoreSync

/**
 * 服务端账号偏好「使用积分」开关。
 *
 * 对应官方 App 的自动积分抵扣开关（POST /acc/upt {useScore:0|1}）。
 * 切换后写入服务端并从 master 读回确认，读回不符时以服务端实际值为准。
 */
@Composable
internal fun UseScoreSettingsRow(accountIdentity: String, hasAppToken: Boolean) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val revision by UseScorePreference.revision.collectAsState()
    val account = remember(context, accountIdentity, hasAppToken, revision) {
        AccountStore.getCurrent(context)
    }
    val accountKey = remember(account, revision) {
        UseScorePreference.accountKey(account)
    }
    val stored = remember(context, accountKey, revision) {
        if (accountKey.isBlank()) UseScorePreference.Status(UseScorePreference.DEFAULT_ENABLED, false)
        else UseScorePreference.read(context, accountKey)
    }
    var syncing by remember(accountKey) { mutableStateOf(false) }

    val canToggle = hasAppToken && accountKey.isNotBlank() && !syncing

    fun toggle(desired: Boolean) {
        if (!canToggle) return
        val currentAccount = AccountStore.getCurrent(context)
        val token = currentAccount?.appToken.orEmpty()
        val key = UseScorePreference.accountKey(currentAccount)
        if (token.isBlank() || key.isBlank()) {
            Toast.makeText(context, "请先登录账号", Toast.LENGTH_SHORT).show()
            return
        }
        syncing = true
        IlifeApi.setUseScore(token, desired) { writeJson, _ ->
            if (!UseScoreSync.evaluateWrite(writeJson)) {
                mainHandler.post {
                    syncing = false
                    UseScorePreference.markEnabled(context, key, desired, false)
                    Toast.makeText(context, "同步失败，下次出水前会自动重试", Toast.LENGTH_SHORT).show()
                }
                return@setUseScore
            }
            IlifeApi.readUseScore(token) { readJson, _ ->
                mainHandler.post {
                    syncing = false
                    val after = UseScoreSync.evaluateRead(readJson)
                    val ok = after != null && after == if (desired) 1 else 0
                    val finalState = if (ok) desired else (after == 1)
                    UseScorePreference.markEnabled(context, key, finalState, ok)
                    val message = when {
                        ok && desired -> "已开启，结算时优先抵扣积分"
                        ok -> "已关闭积分抵扣"
                        else -> "服务端未生效，已按服务端状态恢复"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val subtitle = when {
        !hasAppToken || accountKey.isBlank() -> "请先登录账号"
        syncing -> "正在同步到服务端…"
        stored.confirmed -> if (stored.enabled) "已开启 · 结算时优先抵扣积分" else "已关闭 · 不使用积分抵扣"
        else -> if (stored.enabled) "默认开启 · 尚未确认服务端状态" else "已关闭 · 尚未确认服务端状态"
    }

    Surface(
        onClick = { toggle(!stored.enabled) },
        enabled = canToggle,
        shape = WaterShapeTokens.card,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(13.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.ToggleOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            Column(Modifier.weight(1f).padding(start = 13.dp, end = 8.dp)) {
                Text("使用积分抵扣", fontWeight = FontWeight.SemiBold)
                Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            Switch(
                checked = stored.enabled,
                onCheckedChange = { toggle(it) },
                enabled = canToggle
            )
        }
    }
}
