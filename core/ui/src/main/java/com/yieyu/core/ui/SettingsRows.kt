package com.yieyu.core.ui

import android.util.Log

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

// 设置行组件：各 feature 设置子页共用，住 core:ui（架构第三批共享归位）

/** 空标题段不渲染：标题空白时整段标题行不出，不留一截空距 */
fun settingsSectionTitleVisible(text: String): Boolean = text.isNotBlank()

@Composable
fun SettingsSectionTitle(text: String) {
    val tokens = LocalYieYuTokens.current
    settingsSectionTitleVisible(text).takeUnless { it }?.let { _ -> return }
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        color = tokens.onBackground,
        modifier = Modifier.padding(top = YieYuLayout.spaceSm),
    )
}

@Composable
fun SettingsNote(text: String) {
    val tokens = LocalYieYuTokens.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = tokens.onBackgroundVariant,
    )
}

@Composable
fun SettingsInfoRow(label: String, value: String) {
    val tokens = LocalYieYuTokens.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackground,
        )
    }
}

@Composable
fun SettingsToggleRow(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
            hint.takeIf { it.isNotEmpty() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
            }
        }
        CapsuleSwitch(checked = checked, onCheckedChange = onChange, contentDescription = title)
    }
}

/** 未接入条目：如实标注 + 原因，不做假开关 */
@Composable
fun SettingsUnavailableRow(title: String, reason: String) {
    val tokens = LocalYieYuTokens.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackground,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "未接入",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.accent,
            )
        }
        Text(
            text = reason,
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
    }
}


@Composable
fun SettingsTechField(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
    ),
    /** 密码字段：默认遮蔽，尾部眼睛切换可见 */
    isPassword: Boolean = false,
) {
    val tokens = LocalYieYuTokens.current
    // 故意不用 rememberSaveable：显隐状态不许跨页面/进程恢复，每次进入都回到默认打码，
    // 避免密钥明文残留在截图/录屏里。以 label 为键隔离各密码框，互不串状态。
    var passwordVisible by remember(label) { mutableStateOf(false) }
    Column {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            placeholder = {
                Text(
                    placeholder,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                color = tokens.onBackground,
            ),
            keyboardOptions = keyboardOptions,
            visualTransformation = PasswordVisualTransformation()
                .takeIf { isPassword && !passwordVisible }
                ?: VisualTransformation.None,
            trailingIcon = {
                isPassword.takeIf { it }?.let {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        imageVector = Icons.Filled.VisibilityOff
                            .takeIf { passwordVisible }
                            ?: Icons.Filled.Visibility,
                            contentDescription = "隐藏密钥".takeIf { passwordVisible } ?: "显示密钥",
                        tint = tokens.onBackgroundVariant,
                    )
                }
                }
            },
            shape = YieYuShapes.card,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = tokens.glassTint.copy(alpha = 0.28f),
                unfocusedContainerColor = tokens.glassTint.copy(alpha = 0.18f),
                focusedBorderColor = tokens.accent,
                unfocusedBorderColor = tokens.glassBorder,
                cursorColor = tokens.accent,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 字节数人话格式：B / KB / MB / GB，保留一位小数 */
fun formatSettingsBytes(bytes: Long): String {
    (bytes < 1024L).takeIf { it }?.let { _ -> return "$bytes B" }
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = "B"
    units.takeWhile { value >= 1024.0 }.forEach { next ->
        value /= 1024.0
        unit = next
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, unit)
}

/**
 * 设置页错误文案唯一收口：Toast/就近消息只给人话（发生了什么 + 下一步），
 * 技术原文（异常消息/类名/堆栈）只进 logcat 供排查，绝不拼给用户看。
 * runCatching 护住 Log：单测环境没有 logcat，不能让记日志把错误处理本身打崩。
 */
fun settingsErrorMessage(
    humanMessage: String,
    error: Throwable? = null,
    detail: String? = null,
): String {
    runCatching {
        Log.w(
            "YieyuSettings",
            listOfNotNull(humanMessage, detail?.takeIf { it.isNotBlank() })
                .joinToString(" | "),
            error,
        )
    }
    return humanMessage
}
