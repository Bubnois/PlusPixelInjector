package eu.hxreborn.pixelinjector.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.hxreborn.pixelinjector.R
import eu.hxreborn.pixelinjector.ui.component.EditorSwitchTile
import eu.hxreborn.pixelinjector.ui.component.SheetHeader
import eu.hxreborn.pixelinjector.ui.util.verticalScrollbar

private val SheetGutter = 16.dp
private val SheetBottom = 20.dp
private val TileGap = 2.dp
private val HeaderGap = 8.dp
private const val SHEET_HEIGHT_FRACTION = 0.8f

@Composable
fun NotificationFooterSheet(
    hideClear: Boolean,
    hideHistory: Boolean,
    hideSettings: Boolean,
    hideSilent: Boolean,
    onHideClearChange: (Boolean) -> Unit,
    onHideHistoryChange: (Boolean) -> Unit,
    onHideSettingsChange: (Boolean) -> Unit,
    onHideSilentChange: (Boolean) -> Unit,
) {
    val scroll = rememberScrollState()
    Column(
        Modifier
            .fillMaxHeight(SHEET_HEIGHT_FRACTION)
            .padding(start = SheetGutter, end = SheetGutter, bottom = SheetBottom)
            .verticalScrollbar(scroll)
            .verticalScroll(scroll),
    ) {
        SheetHeader(stringResource(R.string.tweak_notification_footer))
        Spacer(Modifier.height(HeaderGap))
        Column(verticalArrangement = Arrangement.spacedBy(TileGap)) {
            EditorSwitchTile(
                stringResource(R.string.notification_footer_clear_all),
                hideClear,
                onHideClearChange,
            )
            EditorSwitchTile(
                stringResource(R.string.notification_footer_history),
                hideHistory,
                onHideHistoryChange,
            )
            EditorSwitchTile(
                stringResource(R.string.notification_footer_settings),
                hideSettings,
                onHideSettingsChange,
            )
            EditorSwitchTile(
                stringResource(R.string.notification_footer_silent),
                hideSilent,
                onHideSilentChange,
            )
        }
    }
}
