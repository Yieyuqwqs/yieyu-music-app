package com.yieyu.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens

/**
 * 桌面歌词设置（独立 composable，供设置页整合时直接嵌入一个分组）。
 *
 * 开关、悬浮窗权限引导、字号/颜色/背景透明度、锁定模式都在这里；
 * 样式改动经 [DesktopLyricStore] 即时同步到悬浮窗，不用重启。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopLyricSettingsSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { DesktopLyricStore.init(context) }
    val settings by DesktopLyricStore.settings.collectAsStateWithLifecycle()
    val running by DesktopLyricStore.running.collectAsStateWithLifecycle()

    // 从系统悬浮窗设置页回来时刷新权限状态（ON_RESUME）
    var hasPermission by remember {
        mutableStateOf(DesktopLyricPermission.canDrawOverlays(context))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = DesktopLyricPermission.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 期望开着但 Service 没在跑（进程被杀/权限刚授予）：有权限就自动恢复
    LaunchedEffect(settings.enabled, running, hasPermission) {
        if (settings.enabled && !running && hasPermission) {
            DesktopLyricController.start(context)
        }
    }

    val tokens = LocalYieYuTokens.current
    // 透明底直接叠自定义背景
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
            Text(
                text = "在其他应用上层显示当前行与下一行，逐字高亮；歌词区域始终触摸穿透，只有歌词上方的小把手可拖动/锁定",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("开启桌面歌词", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = when {
                            settings.enabled && running -> "悬浮窗运行中，通知栏也可锁定/解锁/关闭"
                            settings.enabled && !hasPermission ->
                                "已开启但缺悬浮窗权限，授权后自动显示"
                            settings.enabled -> "已开启，正在启动悬浮窗…"
                            else -> "需要「显示在其他应用上层」权限"
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onBackgroundVariant,
                    )
                }
                CapsuleSwitch(
                    checked = settings.enabled,
                    onCheckedChange = { on ->
                        if (on) {
                            DesktopLyricStore.update(context) {
                                it.copy(enabled = true)
                            }
                            hasPermission =
                                DesktopLyricPermission.canDrawOverlays(context)
                            if (hasPermission) {
                                DesktopLyricController.start(context)
                            }
                        } else {
                            DesktopLyricController.stop(context)
                        }
                    },
                )
            }

            if (settings.enabled && !hasPermission) {
                Text(
                    text = "还没授予悬浮窗权限：去系统设置里允许「显示在其他应用上层」，回来即自动显示",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = { DesktopLyricPermission.openOverlaySettings(context) }) {
                    Text("去系统设置授权")
                }
            }

            // 控件恒显：桌面歌词关着时整组置灰禁用，不藏起来（先调好再开也行）
            Text("版式", style = MaterialTheme.typography.bodyMedium)
            CapsuleSegmented(
                enabled = settings.enabled,
                options = DesktopLyricStyle.entries.map { it.label },
                selectedIndex = settings.style.ordinal,
                onSelect = { index ->
                    DesktopLyricStore.update(context) {
                        it.copy(style = DesktopLyricStyle.entries[index])
                    }
                },
            )
            Text(
                text = when (settings.style) {
                    DesktopLyricStyle.DOUBLE -> "当前行 + 下一行，半透明底"
                    DesktopLyricStyle.SINGLE -> "只显示当前行，悬浮窗更矮"
                    DesktopLyricStyle.MINIMAL ->
                        "无底色、只靠文字阴影；下面的背景不透明度不参与"
                    DesktopLyricStyle.CARD -> "大圆角卡片 + 描边 + 更大内边距"
                },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
            Text("对齐", style = MaterialTheme.typography.bodyMedium)
            CapsuleSegmented(
                enabled = settings.enabled,
                options = DesktopLyricAlign.entries.map { it.label },
                selectedIndex = settings.align.ordinal,
                onSelect = { index ->
                    DesktopLyricStore.update(context) {
                        it.copy(align = DesktopLyricAlign.entries[index])
                    }
                },
            )
            Text("第二行", style = MaterialTheme.typography.bodyMedium)
            CapsuleSegmented(
                enabled = settings.enabled &&
                    settings.style != DesktopLyricStyle.SINGLE,
                options = DesktopLyricSecondLine.entries.map { it.label },
                selectedIndex = settings.secondLine.ordinal,
                onSelect = { index ->
                    DesktopLyricStore.update(context) {
                        it.copy(
                            secondLine = DesktopLyricSecondLine.entries[index],
                        )
                    }
                },
            )
            Text(
                text = "译文/罗马音优先：当前行有对应文本时第二行显示它，没有则显示下一行；" +
                    "歌词显示总开关关掉译文/罗马音时同样回退下一行",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
            DesktopLyricSlider(
                enabled = settings.enabled,
                label = "字号",
                valueText = "${settings.fontSizeSp.toInt()} sp",
                value = settings.fontSizeSp,
                range = DesktopLyricSettings.MIN_FONT_SIZE_SP..
                    DesktopLyricSettings.MAX_FONT_SIZE_SP,
                onChange = { value ->
                    DesktopLyricStore.update(context) {
                        it.copy(fontSizeSp = value)
                    }
                },
            )
            DesktopLyricSlider(
                enabled = settings.enabled,
                label = "背景不透明度",
                valueText = "${(settings.backgroundAlpha * 100).toInt()}%",
                value = settings.backgroundAlpha,
                range = 0f..DesktopLyricSettings.MAX_BG_ALPHA,
                onChange = { value ->
                    DesktopLyricStore.update(context) {
                        it.copy(backgroundAlpha = value)
                    }
                },
            )

            Text("高亮颜色（已唱部分）", style = MaterialTheme.typography.bodyMedium)
            DesktopLyricColorRow(
                enabled = settings.enabled,
                selectedArgb = settings.highlightArgb,
                onPick = { argb ->
                    DesktopLyricStore.update(context) {
                        it.copy(highlightArgb = argb)
                    }
                },
            )
            Text("文字颜色（未唱/下一行）", style = MaterialTheme.typography.bodyMedium)
            DesktopLyricColorRow(
                enabled = settings.enabled,
                selectedArgb = settings.textArgb,
                onPick = { argb ->
                    DesktopLyricStore.update(context) { it.copy(textArgb = argb) }
                },
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("锁定模式", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "锁定后把手隐藏、全穿透不挡操作；从通知栏「解锁」或这里解锁，解锁后把手回来可拖动",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onBackgroundVariant,
                    )
                }
                CapsuleSwitch(
                    enabled = settings.enabled,
                    checked = settings.locked,
                    onCheckedChange = { locked ->
                        DesktopLyricStore.update(context) {
                            it.copy(locked = locked)
                        }
                    },
                )
            }
            Spacer(Modifier.height(2.dp))
            TextButton(
                enabled = settings.enabled,
                onClick = {
                    DesktopLyricStore.update(context) {
                        it.copy(
                            windowCenterOffsetX =
                                DesktopLyricSettings.UNSET_POSITION,
                            windowY = -1,
                        )
                    }
                },
            ) { Text("重置悬浮窗位置") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopLyricColorRow(selectedArgb: Int, onPick: (Int) -> Unit, enabled: Boolean = true) {
    val tokens = LocalYieYuTokens.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DesktopLyricSettings.COLOR_SWATCHES.forEach { argb ->
            val selected = selectedArgb == argb
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .alpha(if (enabled) 1f else 0.4f)
                    .clickable(enabled = enabled) { onPick(argb) }
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(Color(argb))
                    .border(
                        width = if (selected) 3.dp else 1.dp,
                        color = if (selected) {
                            tokens.onBackground
                        } else {
                            tokens.glassBorder
                        },
                        shape = CircleShape,
                    ),
            )
        }
    }
}

@Composable
private fun DesktopLyricSlider(
    enabled: Boolean = true,
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Column(Modifier.alpha(if (enabled) 1f else 0.45f)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                text = valueText,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
            )
        }
        CapsuleSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            enabled = enabled,
        )
    }
}
