package com.water.widget

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.water.widget.ui.WaterTheme
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.ScanCustomCode
import io.github.g00fy2.quickie.config.BarcodeFormat
import io.github.g00fy2.quickie.config.ScannerConfig

class DeviceAddActivity : ComponentActivity() {
    private var deviceId by mutableStateOf("")
    private var lookupTargetId by mutableStateOf("")
    private var lookupInfo by mutableStateOf<DeviceLookupInfo?>(null)
    private var lookupHint by mutableStateOf<String?>(null)
    private var lookingUp by mutableStateOf(false)
    private var saving by mutableStateOf(false)
    private var lookupGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UI.applySystemBarAppearance(this, ThemeSettings.isDark(this))
        setContent {
            WaterTheme(mode = ThemeSettings.mode(this)) {
                DeviceAddScreen(
                    deviceId = deviceId,
                    lookupInfo = lookupInfo,
                    lookupHint = lookupHint,
                    lookingUp = lookingUp,
                    saving = saving,
                    onDeviceIdChange = ::onDeviceIdChanged,
                    onScanned = ::onDeviceScanned,
                    onLookup = { lookupDevice(deviceId, userInitiated = true) },
                    onSave = { saveDevice(deviceId) },
                    onBack = { if (!saving) finish() }
                )
            }
        }
    }

    private fun onDeviceIdChanged(value: String) {
        deviceId = value
        val normalized = DeviceIdParser.normalize(value)
        if (normalized != lookupTargetId) {
            lookupGeneration += 1
            lookingUp = false
            lookupTargetId = ""
            lookupInfo = null
            lookupHint = null
        }
    }

    private fun onDeviceScanned(normalized: String) {
        deviceId = normalized
        lookupDevice(normalized, userInitiated = false)
    }

    private fun lookupDevice(rawInput: String, userInitiated: Boolean) {
        if (saving) return
        val normalized = DeviceIdParser.normalize(rawInput)
        if (normalized.isBlank()) {
            if (userInitiated) toast("请输入有效的设备编号")
            return
        }
        val account = AccountStore.getCurrent(this)
        if (account == null || !account.hasAppToken()) {
            lookupInfo = null
            lookupHint = "未登录账号，保存后仅记录在本地"
            return
        }
        val generation = ++lookupGeneration
        lookupTargetId = normalized
        lookupInfo = null
        lookupHint = null
        lookingUp = true
        IlifeApi.deviceDetailWithToken(account.appToken, normalized) { json, err ->
            runOnUiThread {
                if (isDestroyed || isFinishing || generation != lookupGeneration) return@runOnUiThread
                lookingUp = false
                val parsed = DeviceDetailParser.parse(json, normalized)
                if (parsed != null) {
                    lookupInfo = parsed
                    lookupHint = null
                } else {
                    lookupInfo = null
                    lookupHint = "未能读取设备名称：${DeviceDetailParser.errorMessage(json, err)}"
                }
            }
        }
    }

    private fun saveDevice(rawInput: String) {
        if (saving) return
        val account = AccountStore.getCurrent(this)
        if (account == null) {
            toast("请先登录账户后再添加设备")
            return
        }
        val normalized = DeviceIdParser.normalize(rawInput)
        if (normalized.isBlank()) {
            toast("请输入有效的设备编号")
            return
        }
        if (!account.hasAppToken()) {
            persistLocally(account.phone, normalized, "")
            toast("设备已仅保存到本地（请先登录账号以同步云端）")
            setResult(RESULT_OK)
            finish()
            return
        }

        saving = true
        val accountPhone = account.phone
        val cachedInfo = lookupInfo?.takeIf { lookupTargetId == normalized }
        if (cachedInfo != null) {
            syncFavoriteAndFinish(account, accountPhone, cachedInfo.id, cachedInfo.name)
            return
        }

        IlifeApi.deviceDetailWithToken(account.appToken, normalized) { json, _ ->
            val parsed = DeviceDetailParser.parse(json, normalized)
            val finalId = parsed?.id ?: normalized
            val finalName = parsed?.name.orEmpty()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (parsed != null) {
                    lookupTargetId = normalized
                    lookupInfo = parsed
                    lookupHint = null
                }
                syncFavoriteAndFinish(account, accountPhone, finalId, finalName)
            }
        }
    }

    private fun syncFavoriteAndFinish(
        account: Account,
        accountPhone: String,
        deviceId: String,
        deviceName: String
    ) {
        IlifeApi.addFavoriteDevice(account, deviceId) { _, favoErr ->
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                saving = false
                persistLocally(accountPhone, deviceId, deviceName)
                val message = when {
                    favoErr == null && deviceName.isNotBlank() -> "已保存并同步到云端：$deviceName"
                    favoErr == null -> "设备已保存并同步到云端"
                    deviceName.isNotBlank() -> "已保存 $deviceName（云端同步失败：${formatSyncError(favoErr)}）"
                    else -> "设备已保存到本地（云端同步失败：${formatSyncError(favoErr)}）"
                }
                toast(message)
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun persistLocally(accountPhone: String, deviceId: String, deviceName: String) {
        var applied = false
        AccountStore.update(this, accountPhone) { target ->
            target.rememberDevice(deviceId, deviceName)
            target.selectDevice(deviceId)
            applied = true
        }
        if (!applied) {
            val current = AccountStore.getCurrent(this) ?: return
            current.rememberDevice(deviceId, deviceName)
            current.selectDevice(deviceId)
            AccountStore.updateCurrent(this, current)
        }
    }

    private fun formatSyncError(err: String): String =
        if (err == "TOKEN_EXPIRED") "登录已过期，请重新登录" else err

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

private fun scannerConfig(): ScannerConfig = ScannerConfig.build {
    // 仅启用 QR Code，减少无关格式分析，提升低对比度设备屏幕的识别速度。
    setBarcodeFormats(listOf(BarcodeFormat.QR_CODE))
    setOverlayStringRes(R.string.scan_device_qr_hint)
    setOverlayDrawableRes(R.drawable.ic_scan_device)
    setHapticSuccessFeedback(true)
    setShowTorchToggle(true)
    setShowCloseButton(true)
    setKeepScreenOn(true)
    setColors(
        buttonTint = AndroidColor.WHITE,
        buttonBackground = AndroidColor.rgb(23, 83, 104),
        frameHighlighted = AndroidColor.rgb(255, 195, 106),
        frame = AndroidColor.rgb(118, 216, 255),
        topIcon = AndroidColor.WHITE,
        topText = AndroidColor.WHITE
    )
}

@Composable
private fun DeviceAddScreen(
    deviceId: String,
    lookupInfo: DeviceLookupInfo?,
    lookupHint: String?,
    lookingUp: Boolean,
    saving: Boolean,
    onDeviceIdChange: (String) -> Unit,
    onScanned: (String) -> Unit,
    onLookup: () -> Unit,
    onSave: () -> Unit,
    onBack: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scanner = rememberLauncherForActivityResult(ScanCustomCode()) { result ->
        when (result) {
            is QRResult.QRSuccess -> {
                val rawValue = result.content.rawValue.orEmpty()
                val normalized = DeviceIdParser.normalize(rawValue)
                if (normalized.isNotBlank()) {
                    onScanned(normalized)
                } else {
                    Toast.makeText(context, "二维码中未找到有效设备编号", Toast.LENGTH_LONG).show()
                }
            }

            is QRResult.QRError -> Toast.makeText(
                context,
                "扫码失败：${result.exception.localizedMessage ?: "请调整距离和屏幕亮度后重试"}",
                Toast.LENGTH_LONG
            ).show()

            QRResult.QRMissingPermission -> Toast.makeText(
                context,
                "需要相机权限才能扫码，可改为手动输入设备编号",
                Toast.LENGTH_LONG
            ).show()

            QRResult.QRUserCanceled -> Unit
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            scanner.launch(scannerConfig())
        } else {
            Toast.makeText(context, "需要相机权限才能扫码，可改为手动输入设备编号", Toast.LENGTH_LONG).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        DeviceAddHero()

        DeviceAddCard {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("设备编号", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                OutlinedTextField(
                    value = deviceId,
                    onValueChange = onDeviceIdChange,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("设备编号 / 二维码内容") },
                    supportingText = { Text("保存时会自动读取设备名称并同步收藏到官方云端") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                    )
                )

                if (lookingUp || lookupInfo != null || !lookupHint.isNullOrBlank()) {
                    DeviceLookupPreview(
                        lookingUp = lookingUp,
                        info = lookupInfo,
                        hint = lookupHint
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                scanner.launch(scannerConfig())
                            } else {
                                cameraPermission.launch(Manifest.permission.CAMERA)
                            }
                        },
                        enabled = !saving,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("扫码添加", modifier = Modifier.padding(start = 6.dp))
                    }
                    OutlinedButton(
                        onClick = onLookup,
                        enabled = !saving && !lookingUp && deviceId.isNotBlank(),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("查询名称", modifier = Modifier.padding(start = 6.dp))
                    }
                }
            }
        }

        Button(
            onClick = onSave,
            enabled = !saving && deviceId.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) {
            if (saving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(Modifier.width(8.dp))
                Text("正在保存并同步云端…")
            } else {
                Text("保存并同步到云端")
            }
        }
        OutlinedButton(
            onClick = onBack,
            enabled = !saving,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text("取消")
        }
    }
}

@Composable
private fun DeviceLookupPreview(
    lookingUp: Boolean,
    info: DeviceLookupInfo?,
    hint: String?
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = when {
        info != null -> colors.secondaryContainer
        else -> colors.surfaceVariant
    }
    val contentColor = when {
        info != null -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = containerColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (lookingUp) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("正在查询设备名称…", color = contentColor, fontSize = 13.sp)
            } else if (info != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        info.name.ifBlank { "已找到设备（服务端未返回名称）" },
                        color = contentColor,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    if (info.location.isNotBlank()) {
                        Text(info.location, color = contentColor.copy(alpha = 0.8f), fontSize = 12.sp)
                    }
                }
            } else if (!hint.isNullOrBlank()) {
                Text(hint, color = contentColor, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun DeviceAddHero() {
    val colors = MaterialTheme.colorScheme
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = colors.primaryContainer),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.16f))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("添加设备", fontSize = 27.sp, fontWeight = FontWeight.Bold, color = colors.onPrimaryContainer)
            Text("扫码或输入编号后自动读取名称并同步到云端收藏", color = colors.onPrimaryContainer.copy(alpha = 0.78f), fontSize = 13.sp)
        }
    }
}

@Composable
private fun DeviceAddCard(content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.62f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp)) { content() }
    }
}
