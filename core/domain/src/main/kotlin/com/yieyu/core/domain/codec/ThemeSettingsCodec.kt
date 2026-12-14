package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.AccentMode
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.LyricScrollAlignRule
import com.yieyu.core.domain.model.LyricTextAlign
import com.yieyu.core.domain.model.MiniLyricSettings
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.TextMode
import com.yieyu.core.domain.model.ThemeSettings

/** 主题偏好的序列化：一行一个 `key=value`。不引 JSON 库进 domain；
 * 格式刻意简单且容错——读到不认识的 key 跳过（新版本加字段旧版本能读），值坏掉的字段回退起始参数，整份不因为一行坏数据全丢。 */
object ThemeSettingsCodec {

    fun encode(settings: ThemeSettings): String {
        val s = settings.normalized()
        return buildString {
            appendLine("schemaVersion=${s.schemaVersion}")
            s.backgroundImagePath?.let { appendLine("backgroundImagePath=$it") }
            s.backgroundVideoPath?.let { appendLine("backgroundVideoPath=$it") }
            s.backgroundVideoPosterPath?.let {
                appendLine("backgroundVideoPosterPath=$it")
            }
            appendLine("blurRadiusDp=${s.blurRadiusDp}")
            appendLine("scrimAlpha=${s.scrimAlpha}")
            appendLine("glassAlpha=${s.glassAlpha}")
            appendLine("glassBlurRadiusDp=${s.glassBlurRadiusDp}")
            appendLine("accentArgb=${s.accentArgb}")
            appendLine("accentMode=${s.accentMode.name}")
            appendLine("manualAccentArgb=${s.manualAccentArgb}")
            s.backgroundAccentArgb?.let { appendLine("backgroundAccentArgb=$it") }
            appendLine("darkText=${s.darkText}")
            appendLine("textMode=${s.textMode.name}")
            appendLine("appFont=${s.appFont.name}")
            s.backgroundLuminance?.let { appendLine("backgroundLuminance=$it") }
            s.backgroundLuminanceLow?.let { appendLine("backgroundLuminanceLow=$it") }
            s.backgroundLuminanceHigh?.let { appendLine("backgroundLuminanceHigh=$it") }
            appendLine("lyricAnimationEnabled=${s.lyricAnimationEnabled}")
            appendLine("lyricAnimationIntensity=${s.lyricAnimationIntensity}")
            appendLine("lyricDepthBlurEnabled=${s.lyricDepthBlurEnabled}")
            appendLine("lyricDepthBlurMaxDp=${s.lyricDepthBlurMaxDp}")
            appendLine("lyricDepthBlurFalloff=${s.lyricDepthBlurFalloff}")
            appendLine("lyricFontFamily=${s.lyricFontFamily.name}")
            appendLine("lyricFontSizeSp=${s.lyricFontSizeSp}")
            appendLine("lyricLineSpacing=${s.lyricLineSpacing}")
            appendLine("coverStyle=${s.coverStyle.name}")
            appendLine("spectrumStyle=${s.spectrumStyle.name}")
            appendLine("beatPulseEnabled=${s.beatPulseEnabled}")
            appendLine("backgroundFocusX=${s.backgroundFocusX}")
            appendLine("backgroundFocusY=${s.backgroundFocusY}")
            appendLine("backgroundZoom=${s.backgroundZoom}")
            appendLine("backgroundDriftEnabled=${s.backgroundDriftEnabled}")
            appendLine("miniPlayerLyricEnabled=${s.miniPlayerLyricEnabled}")
            appendLine("lyricTranslationEnabled=${s.lyricTranslationEnabled}")
            appendLine("lyricRomaEnabled=${s.lyricRomaEnabled}")
            appendLine("lyricPinyinEnabled=${s.lyricPinyinEnabled}")
            appendLine("lyricDuetEnabled=${s.lyricDuetEnabled}")
            appendLine(
                "playerVideoWallpaperEnabled=${s.playerVideoWallpaperEnabled}",
            )
            appendLine("lyricOriginalEnabled=${s.lyricOriginalEnabled}")
            appendLine(
                "lyricLineOrder=" +
                    s.lyricLineOrder.joinToString(",") { it.name },
            )
            appendLine(
                "lyricDoubleTapToggleEnabled=${s.lyricDoubleTapToggleEnabled}",
            )
            appendLine("lyricFuriganaMode=${s.lyricFuriganaMode.name}")
            appendLine("lyricBackingMarkerEnabled=${s.lyricBackingMarkerEnabled}")
            appendLine("lyricCenterBasis=${s.lyricCenterBasis.name}")
            appendLine("lyricCenterReference=${s.lyricCenterReference.name}")
            appendLine("lyricCenterOffsetPercent=${s.lyricCenterOffsetPercent}")
            appendLine("lyricWordFeatherEnabled=${s.lyricWordFeatherEnabled}")
            appendLine(
                "lyricWordFeatherWidthPercent=${s.lyricWordFeatherWidthPercent}",
            )
            appendLine("lyricWordWaveEnabled=${s.lyricWordWaveEnabled}")
            appendLine("lyricStaggerScrollEnabled=${s.lyricStaggerScrollEnabled}")
            appendLine("lyricScrollDurationMs=${s.lyricScrollDurationMs}")
            appendLine("lyricStaggerDelayMs=${s.lyricStaggerDelayMs}")
            appendLine("lyricBlurDistanceLines=${s.lyricBlurDistanceLines}")
            appendLine("lyricBrowseClearEnabled=${s.lyricBrowseClearEnabled}")
            // 逐字两色可空：null 不写行，旧版本读新数据也只是少两行不认识的 key
            s.lyricSungColorArgb?.let { appendLine("lyricSungColorArgb=$it") }
            s.lyricUnsungColorArgb?.let { appendLine("lyricUnsungColorArgb=$it") }
            appendLine("lyricTextAlign=${s.lyricTextAlign.name}")
            appendLine("lyricScrollAlignRule=${s.lyricScrollAlignRule.name}")
            appendLine("lyricLineSpacingDp=${s.lyricLineSpacingDp}")
            appendLine(
                "lyricCurrentLineHighlightEnabled=" +
                    s.lyricCurrentLineHighlightEnabled,
            )
            appendLine("lyricGlobalOffsetMs=${s.lyricGlobalOffsetMs}")
            appendLine("miniLyric=${s.miniLyric.encode()}")
            appendLine("dynamicWallpaperEnabled=${s.dynamicWallpaperEnabled}")
            appendLine(
                "dynamicWallpaperPowerSaveEnabled=" +
                    s.dynamicWallpaperPowerSaveEnabled,
            )
            appendLine(
                "dynamicWallpaperJankDegradeEnabled=" +
                    s.dynamicWallpaperJankDegradeEnabled,
            )
        }.trimEnd()
    }

    fun decode(raw: String?): ThemeSettings {
        if (raw.isNullOrBlank()) return ThemeSettings()
        var result = ThemeSettings()
        var sawManualAccent = false
        for (line in raw.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            result = when (key) {
                "schemaVersion" -> result.copy(
                    schemaVersion = value.toIntOrNull() ?: result.schemaVersion,
                )
                "backgroundImagePath" -> result.copy(
                    backgroundImagePath = value.takeIf { it.isNotEmpty() },
                )
                // 旧数据没有这两行：保持 null（视频壁纸默认关），不迁移不丢数据
                "backgroundVideoPath" -> result.copy(
                    backgroundVideoPath = value.takeIf { it.isNotEmpty() },
                )
                "backgroundVideoPosterPath" -> result.copy(
                    backgroundVideoPosterPath = value.takeIf { it.isNotEmpty() },
                )
                "blurRadiusDp" -> value.toFloatOrNull()
                    ?.let { result.copy(blurRadiusDp = it) } ?: result
                "scrimAlpha" -> value.toFloatOrNull()
                    ?.let { result.copy(scrimAlpha = it) } ?: result
                "glassAlpha" -> value.toFloatOrNull()
                    ?.let { result.copy(glassAlpha = it) } ?: result
                "glassBlurRadiusDp" -> value.toFloatOrNull()
                    ?.let { result.copy(glassBlurRadiusDp = it) } ?: result
                "accentArgb" -> value.toIntOrNull()
                    ?.let { result.copy(accentArgb = it) } ?: result
                "accentMode" -> result.copy(accentMode = AccentMode.fromName(value))
                "manualAccentArgb" -> value.toIntOrNull()
                    ?.let { sawManualAccent = true; result.copy(manualAccentArgb = it) }
                    ?: result
                "backgroundAccentArgb" -> value.toIntOrNull()
                    ?.let { result.copy(backgroundAccentArgb = it) } ?: result
                "darkText" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(darkText = it) } ?: result
                // 旧数据没有 textMode：保持默认「随背景图」，darkText 只作无采样回退
                "textMode" -> result.copy(textMode = TextMode.fromName(value))
                "appFont" -> result.copy(appFont = AppFont.fromName(value))
                "backgroundLuminance" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundLuminance = it) } ?: result
                "backgroundLuminanceLow" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundLuminanceLow = it) } ?: result
                "backgroundLuminanceHigh" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundLuminanceHigh = it) } ?: result
                "lyricAnimationEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricAnimationEnabled = it) } ?: result
                "lyricAnimationIntensity" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricAnimationIntensity = it) } ?: result
                "lyricDepthBlurEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricDepthBlurEnabled = it) } ?: result
                "lyricDepthBlurMaxDp" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricDepthBlurMaxDp = it) } ?: result
                "lyricDepthBlurFalloff" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricDepthBlurFalloff = it) } ?: result
                // 不认识的字体档位名回退默认，不整份丢弃
                "lyricFontFamily" -> result.copy(
                    lyricFontFamily = LyricFontFamily.fromName(value),
                )
                "lyricFontSizeSp" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricFontSizeSp = it) } ?: result
                "lyricLineSpacing" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricLineSpacing = it) } ?: result
                // 不认识的形态/样式名回退默认档，不整份丢弃
                "coverStyle" -> result.copy(coverStyle = CoverStyle.fromName(value))
                "spectrumStyle" -> result.copy(
                    spectrumStyle = SpectrumStyle.fromName(value),
                )
                "beatPulseEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(beatPulseEnabled = it) } ?: result
                "backgroundFocusX" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundFocusX = it) } ?: result
                "backgroundFocusY" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundFocusY = it) } ?: result
                "backgroundZoom" -> value.toFloatOrNull()
                    ?.let { result.copy(backgroundZoom = it) } ?: result
                "backgroundDriftEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(backgroundDriftEnabled = it) } ?: result
                // 旧数据没有这一行：保持默认开，不迁移不丢数据
                "miniPlayerLyricEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(miniPlayerLyricEnabled = it) } ?: result
                // 旧数据没有这四行：保持各自默认（译文/罗马音开，拼音/双色关）
                "lyricTranslationEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricTranslationEnabled = it) } ?: result
                "lyricRomaEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricRomaEnabled = it) } ?: result
                "lyricPinyinEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricPinyinEnabled = it) } ?: result
                "lyricDuetEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricDuetEnabled = it) } ?: result
                // 旧数据没有这一行：保持默认开，播放页透出视频壁纸
                "playerVideoWallpaperEnabled" -> value.toBooleanStrictOrNull()
                    ?.let {
                        result.copy(playerVideoWallpaperEnabled = it)
                    } ?: result
                // 旧数据没有歌词显示设置组（v10 及更早）：保持各自默认值；枚举名不认识回退默认档，顺序表未知种类丢弃、
                // 缺失由 normalized() 去重补齐，数值超界同样在 normalized() 钳制
                "lyricOriginalEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricOriginalEnabled = it) } ?: result
                "lyricLineOrder" -> result.copy(
                    lyricLineOrder = value.split(',')
                        .mapNotNull { name ->
                            LyricLineKind.entries
                                .firstOrNull { it.name == name.trim() }
                        },
                )
                "lyricDoubleTapToggleEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricDoubleTapToggleEnabled = it) }
                    ?: result
                "lyricFuriganaMode" -> result.copy(
                    lyricFuriganaMode = LyricFuriganaMode.fromName(value),
                )
                "lyricBackingMarkerEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricBackingMarkerEnabled = it) }
                    ?: result
                "lyricCenterBasis" -> result.copy(
                    lyricCenterBasis = LyricCenterBasis.fromName(value),
                )
                "lyricCenterReference" -> result.copy(
                    lyricCenterReference = LyricCenterReference.fromName(value),
                )
                "lyricCenterOffsetPercent" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricCenterOffsetPercent = it) }
                    ?: result
                "lyricWordFeatherEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricWordFeatherEnabled = it) } ?: result
                "lyricWordFeatherWidthPercent" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricWordFeatherWidthPercent = it) }
                    ?: result
                "lyricWordWaveEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricWordWaveEnabled = it) } ?: result
                "lyricStaggerScrollEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricStaggerScrollEnabled = it) }
                    ?: result
                "lyricScrollDurationMs" -> value.toIntOrNull()
                    ?.let { result.copy(lyricScrollDurationMs = it) } ?: result
                "lyricStaggerDelayMs" -> value.toIntOrNull()
                    ?.let { result.copy(lyricStaggerDelayMs = it) } ?: result
                "lyricBlurDistanceLines" -> value.toIntOrNull()
                    ?.let { result.copy(lyricBlurDistanceLines = it) } ?: result
                "lyricBrowseClearEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(lyricBrowseClearEnabled = it) } ?: result
                // 旧数据没有这两行：保持 null 跟随默认色，即旧行为
                "lyricSungColorArgb" -> value.toIntOrNull()
                    ?.let { result.copy(lyricSungColorArgb = it) } ?: result
                "lyricUnsungColorArgb" -> value.toIntOrNull()
                    ?.let { result.copy(lyricUnsungColorArgb = it) } ?: result
                "lyricTextAlign" -> result.copy(
                    lyricTextAlign = LyricTextAlign.fromName(value),
                )
                "lyricScrollAlignRule" -> result.copy(
                    lyricScrollAlignRule = LyricScrollAlignRule.fromName(value),
                )
                "lyricLineSpacingDp" -> value.toFloatOrNull()
                    ?.let { result.copy(lyricLineSpacingDp = it) } ?: result
                "lyricCurrentLineHighlightEnabled" ->
                    value.toBooleanStrictOrNull()
                        ?.let {
                            result.copy(lyricCurrentLineHighlightEnabled = it)
                        } ?: result
                "lyricGlobalOffsetMs" -> value.toIntOrNull()
                    ?.let { result.copy(lyricGlobalOffsetMs = it) } ?: result
                "miniLyric" -> result.copy(
                    miniLyric = MiniLyricSettings.decode(value),
                )
                "dynamicWallpaperEnabled" -> value.toBooleanStrictOrNull()
                    ?.let { result.copy(dynamicWallpaperEnabled = it) } ?: result
                "dynamicWallpaperPowerSaveEnabled" ->
                    value.toBooleanStrictOrNull()
                        ?.let {
                            result.copy(dynamicWallpaperPowerSaveEnabled = it)
                        } ?: result
                "dynamicWallpaperJankDegradeEnabled" ->
                    value.toBooleanStrictOrNull()
                        ?.let {
                            result.copy(dynamicWallpaperJankDegradeEnabled = it)
                        } ?: result
                else -> result
            }
        }
        // 旧数据没有手动色记录：当时的 accentArgb 就是用户选的色，回填之
        if (!sawManualAccent) {
            result = result.copy(manualAccentArgb = result.accentArgb)
        }
        // v13/v14 迁移：居中三项一次性回正到屏幕正中心。
        result = when {
            result.schemaVersion < 14 -> result.copy(
                lyricCenterReference = LyricCenterReference.APP_WINDOW,
                lyricCenterBasis = LyricCenterBasis.SCREEN,
                lyricCenterOffsetPercent = 0f,
            )
            else -> result
        }
        // normalized() 同时把 schemaVersion 升到当前版本并钳制数值
        return result.normalized()
    }
}
