package com.yieyu.feature.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.yieyu.core.domain.repository.MusicPlatform

/** 平台切换弹层：竖排列表，当前项用主色标记 */
@Composable
internal fun PlatformDialog(
    state: SearchUiState,
    onIntent: (SearchIntent) -> Unit,
) {
    Dialog(onDismissRequest = { onIntent(SearchIntent.DismissPlatformDialog) }) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color.White.copy(alpha = 0.96f),
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(vertical = 8.dp)) {
                MusicPlatform.entries.forEachIndexed { index, platform ->
                    val selected = platform == state.platform
                    Text(
                        text = platform.label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onIntent(SearchIntent.PlatformChanged(platform))
                                onIntent(SearchIntent.ApplyPlatform)
                            }
                            .padding(horizontal = 28.dp, vertical = 14.dp),
                    )
                    if (index != MusicPlatform.entries.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                            modifier = Modifier.padding(horizontal = 20.dp),
                        )
                    }
                }
            }
        }
    }
}
