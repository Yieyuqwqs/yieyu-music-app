package com.yieyu.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.customsource.di.CustomSourceEntryPoint
import com.yieyu.core.customsource.ui.CustomSourceSettingsPage
import dagger.hilt.android.EntryPointAccessors
import com.yieyu.core.ui.settingsErrorMessage


/** 自定义源小节的入口兜底：注入/类加载异常只降级这一小节并给重试，不拖垮整个解析页。 */
@Composable
internal fun CustomSourceSectionGuard() {
    var attempt by remember { mutableStateOf(0) }
    val context = LocalContext.current
    val error = remember(attempt) {
        try {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                CustomSourceEntryPoint::class.java,
            ).customSourceStore()
            null
        } catch (e: Exception) {
            settingsErrorMessage(
                "自定义音源暂时打不开，点重试再试；上面的夜雨解析与优先级不受影响。",
                e,
            )
        } catch (e: LinkageError) {
            settingsErrorMessage(
                "自定义音源暂时打不开，点重试再试；上面的夜雨解析与优先级不受影响。",
                e,
            )
        }
    }
    SettingRows(
        listOf(
            SettingRow.Note(
                id = "customsource.error.note",
                text = error.orEmpty(),
                visible = error != null,
            ),
            SettingRow.Action(
                id = "customsource.retry.action",
                action = SettingAction(label = "重试", onClick = { attempt++ }),
                visible = error != null,
            ),
            SettingRow.Custom(
                id = "customsource.page.custom",
                visible = error == null,
            ) { CustomSourceSettingsPage() },
        ),
    )
}
