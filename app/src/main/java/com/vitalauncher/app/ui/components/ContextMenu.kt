package com.vitalauncher.app.ui.components

import android.content.ActivityNotFoundException
import android.net.Uri
import android.view.KeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vitalauncher.app.LauncherViewModel
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.ui.theme.VitaColors

@Composable
fun BubbleContextMenu(
    modifier: Modifier = Modifier,
    active: Boolean = true,
    showCreateFolder: Boolean,
    showAppActions: Boolean,
    informationLabel: String = "Information",
    onCreateFolder: () -> Unit,
    onCustomizeIcon: () -> Unit,
    onInformation: () -> Unit,
) {
    val firstAppAction = if (showCreateFolder) 1 else 0
    val focus = rememberMenuFocus(firstAppAction + if (showAppActions) 2 else 0, active)
    Column(modifier = modifier.menuPanel(focus)) {
        if (showCreateFolder) focus.MenuRow(0, text = "Create Folder", onClick = onCreateFolder)
        if (showAppActions) {
            if (showCreateFolder) MenuDivider()
            focus.MenuRow(firstAppAction, text = "Customize Icon", onClick = onCustomizeIcon)
            MenuDivider()
            focus.MenuRow(firstAppAction + 1, text = informationLabel, onClick = onInformation)
        }
    }
}

/** The menus for picking a bubble's icon, opened by calling the result with its key, and a card's
 * image, opened by [LauncherViewModel.cardMenuKey]. Register at the launcher root so results still
 * arrive if the screen that asked is recreated. */
@Composable
internal fun rememberImageMenus(viewModel: LauncherViewModel): (String) -> Unit {
    var iconKey by rememberSaveable { mutableStateOf<String?>(null) }
    var cardKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingIsCard by rememberSaveable { mutableStateOf(false) }
    val onResult: (Uri?) -> Unit = { uri ->
        val key = pendingKey
        pendingKey = null
        if (key != null && uri != null) {
            if (pendingIsCard) viewModel.setCardImage(key, uri) else viewModel.setCustomIcon(key, uri)
        }
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), onResult)
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), onResult)

    fun sources(key: String, isCard: Boolean): List<Pair<String, () -> Unit>> {
        fun pick(launch: () -> Unit) {
            pendingKey = key
            pendingIsCard = isCard
            try {
                launch()
            } catch (_: ActivityNotFoundException) {
                pendingKey = null
                viewModel.showPickerUnavailable()
            }
        }
        return listOf(
            "Files" to { pick { files.launch(arrayOf("image/*")) } },
            "Gallery" to {
                pick { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            },
        )
    }

    iconKey?.let { key ->
        val restore = "Restore Default" to { viewModel.setCustomIcon(key, null) }
        MenuDialog(
            viewModel,
            rows = sources(key, isCard = false) + if (key in viewModel.customIcons) listOf(restore) else emptyList(),
            onSelect = viewModel::dismissContextMenu,
            onClose = { iconKey = null },
        )
    }
    viewModel.cardMenuKey?.let { key ->
        val remove = "Remove Image" to { viewModel.setCardImage(key, null) }
        MenuDialog(
            viewModel,
            rows = listOf("Card Image" to { cardKey = key }) +
                if (key in viewModel.cardImages) listOf(remove) else emptyList(),
            onClose = viewModel::closeCardMenu,
        )
    }
    cardKey?.let { key ->
        MenuDialog(viewModel, rows = sources(key, isCard = true), onClose = { cardKey = null })
    }
    return remember { { key: String -> iconKey = key } }
}

/** A menu in the middle of the screen, which closes once one of its [rows] is chosen. [onSelect]
 * runs before the chosen row's own action. */
@Composable
private fun MenuDialog(
    viewModel: LauncherViewModel,
    rows: List<Pair<String, () -> Unit>>,
    onSelect: () -> Unit = {},
    onClose: () -> Unit,
) {
    Dialog(onDismissRequest = {
        // Outside taps bypass both the activity and the dialog content.
        viewModel.onTouchInteraction()
        onClose()
    }) {
        // Dialog has its own window, so its input bypasses MainActivity.
        val focus = rememberMenuFocus(rows.size)
        Column(
            Modifier
                .pointerInput(viewModel) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        viewModel.onTouchInteraction()
                    }
                }
                .onPreviewKeyEvent {
                    val event = it.nativeKeyEvent
                    if (event.isNavigationPress()) viewModel.onButtonInteraction()
                    if (event.keyCode != KeyEvent.KEYCODE_BUTTON_B &&
                        event.keyCode != KeyEvent.KEYCODE_ESCAPE
                    ) return@onPreviewKeyEvent false
                    if (event.action == KeyEvent.ACTION_DOWN) onClose()
                    true
                }
                .menuPanel(focus),
        ) {
            rows.forEachIndexed { index, (text, action) ->
                if (index > 0) MenuDivider()
                focus.MenuRow(index, text) {
                    SoundManager.playItemTap()
                    onClose()
                    onSelect()
                    action()
                }
            }
        }
    }
}

@Composable
private fun Modifier.menuPanel(focus: MenuFocus): Modifier = this
    .width(180.dp)
    .background(VitaColors.ContextMenuBg, RoundedCornerShape(10.dp))
    // Outside the clip, so the cursor can be seen closing in.
    .then(focus.cursor())
    .clip(RoundedCornerShape(10.dp))

@Composable
private fun MenuFocus.MenuRow(index: Int, text: String, onClick: () -> Unit) {
    // Only show press feedback here. The menu draws its own keyboard focus highlight.
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Text(
        text = text,
        color = Color.White,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        modifier = measureRow(index)
            .fillMaxWidth()
            .then(item(index, onClick = onClick))
            .background(if (pressed) Color.White.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null) {
                select(index)
                onClick()
            }
            .padding(horizontal = 18.dp, vertical = 14.dp),
    )
}

@Composable
private fun MenuDivider() {
    Box(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .width(156.dp)
            .height(1.dp)
            .background(Color.White.copy(alpha = 0.15f)),
    )
}
