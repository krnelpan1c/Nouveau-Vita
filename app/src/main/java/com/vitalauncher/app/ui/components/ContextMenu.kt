package com.vitalauncher.app.ui.components

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
    showAppActions: Boolean,
    informationLabel: String = "Information",
    onCreateFolder: () -> Unit,
    onCustomizeIcon: () -> Unit,
    onInformation: () -> Unit,
) {
    Column(
        modifier = modifier
            .width(180.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(VitaColors.ContextMenuBg),
    ) {
        MenuRow(text = "Create Folder", onClick = onCreateFolder)
        if (showAppActions) {
            MenuDivider()
            MenuRow(text = "Customize Icon", onClick = onCustomizeIcon)
            MenuDivider()
            MenuRow(text = informationLabel, onClick = onInformation)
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
            pendingKey = key
            try {
                launch()
            } catch (_: ActivityNotFoundException) {
                pendingKey = null
                viewModel.showPickerUnavailable()
            }
        }

        Dialog(onDismissRequest = { menuKey = null }) {
            Column(
                Modifier.width(180.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(VitaColors.ContextMenuBg),
            ) {
                MenuRow("Files") { pick { files.launch(arrayOf("image/*")) } }
                MenuDivider()
                MenuRow("Gallery") {
                    pick { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                }
                if (key in viewModel.customIcons) {
                    MenuDivider()
                    MenuRow("Restore Default") {
                        SoundManager.playItemTap()
                        menuKey = null
                        viewModel.setCustomIcon(key, null)
                    }
                }
            }
        }
    }
    return remember { { key: String -> menuKey = key } }
}

@Composable
private fun MenuRow(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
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
