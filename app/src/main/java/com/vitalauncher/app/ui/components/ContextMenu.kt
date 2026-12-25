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
    Column(
        modifier = modifier
            .width(180.dp)
            .background(VitaColors.ContextMenuBg, RoundedCornerShape(10.dp))
            // Outside the clip, so the cursor can be seen closing in.
            .then(focus.cursor())
            .clip(RoundedCornerShape(10.dp)),
    ) {
        if (showCreateFolder) focus.MenuRow(0, text = "Create Folder", onClick = onCreateFolder)
        if (showAppActions) {
            if (showCreateFolder) MenuDivider()
            focus.MenuRow(firstAppAction, text = "Customize Icon", onClick = onCustomizeIcon)
            MenuDivider()
            focus.MenuRow(firstAppAction + 1, text = informationLabel, onClick = onInformation)
        }
    }
}

/** Register at the launcher root so results still arrive if the edit screen is recreated. */
@Composable
internal fun rememberIconPicker(viewModel: LauncherViewModel): (String) -> Unit {
    var menuKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    val onResult: (Uri?) -> Unit = { uri ->
        val key = pendingKey
        pendingKey = null
        if (key != null && uri != null) viewModel.setCustomIcon(key, uri)
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), onResult)
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), onResult)

    menuKey?.let { key ->
        fun pick(launch: () -> Unit) {
            SoundManager.playItemTap()
            menuKey = null
            viewModel.dismissContextMenu()
            pendingKey = key
            try {
                launch()
            } catch (_: ActivityNotFoundException) {
                pendingKey = null
                viewModel.showPickerUnavailable()
            }
        }

        Dialog(onDismissRequest = {
            // Outside taps bypass both the activity and the dialog content.
            viewModel.onTouchInteraction()
            menuKey = null
        }) {
            // Dialog has its own window, so its input bypasses MainActivity.
            val canRestore = key in viewModel.customIcons
            val focus = rememberMenuFocus(if (canRestore) 3 else 2)
            Column(
                Modifier.width(180.dp)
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
                        if (event.action == KeyEvent.ACTION_DOWN) menuKey = null
                        true
                    }
                    .background(VitaColors.ContextMenuBg, RoundedCornerShape(10.dp))
                    // Outside the clip, so the cursor can be seen closing in.
                    .then(focus.cursor())
                    .clip(RoundedCornerShape(10.dp)),
            ) {
                focus.MenuRow(0, "Files") { pick { files.launch(arrayOf("image/*")) } }
                MenuDivider()
                focus.MenuRow(1, "Gallery") {
                    pick { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                }
                if (canRestore) {
                    MenuDivider()
                    focus.MenuRow(2, "Restore Default") {
                        SoundManager.playItemTap()
                        menuKey = null
                        viewModel.dismissContextMenu()
                        viewModel.setCustomIcon(key, null)
                    }
                }
            }
        }
    }
    return remember { { key: String -> menuKey = key } }
}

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
