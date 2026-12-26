package com.vitalauncher.app.ui.components

import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vitalauncher.app.LauncherViewModel
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.ArtworkKind
import com.vitalauncher.app.ui.theme.VitaColors

private val MENU_WIDTH = 180.dp
private const val API_KEY_PAGE = "https://www.steamgriddb.com/profile/preferences/api"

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
    var artworkKey by rememberSaveable { mutableStateOf<String?>(null) }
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
        MenuDialog(
            viewModel,
            rows = sources(key, isCard = true) + ("SteamGridDB" to { artworkKey = key }),
            onClose = { cardKey = null },
        )
    }
    artworkKey?.let { key ->
        MenuDialog(
            viewModel,
            rows = listOf(
                "Hero Image" to { viewModel.findCardArtwork(key, ArtworkKind.HERO) },
                "Header Image" to { viewModel.findCardArtwork(key, ArtworkKind.HEADER) },
                "API Key" to viewModel::editArtworkApiKey,
            ),
            onClose = { artworkKey = null },
        )
    }
    val waiting = viewModel.artworkNeedingKey
    if (viewModel.editingArtworkApiKey || waiting != null) {
        ApiKeyDialog(
            viewModel,
            // It would have been tried already if there was one.
            message = if (waiting != null && viewModel.artworkApiKey.isNotEmpty()) {
                "SteamGridDB didn't accept this API key. Check it, or get a new one."
            } else if (waiting != null) {
                "Steam has no official artwork for this. To search SteamGridDB instead, enter your free API key."
            } else {
                "Used to find community artwork when Steam has none."
            },
            onSave = { apiKey ->
                viewModel.saveArtworkApiKey(apiKey)
                if (waiting != null && apiKey.isNotBlank()) viewModel.findCardArtwork(waiting.first, waiting.second)
            },
            onClose = viewModel::closeArtworkApiKey,
        )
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
    MenuWindow(viewModel, rows.size, onClose = onClose) { focus ->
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

/** Asks for the user's SteamGridDB key. Saving it empty removes it. */
@Composable
private fun ApiKeyDialog(
    viewModel: LauncherViewModel,
    message: String,
    onSave: (String) -> Unit,
    onClose: () -> Unit,
) {
    var apiKey by rememberSaveable { mutableStateOf(viewModel.artworkApiKey) }
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun save() {
        SoundManager.playItemTap()
        onClose()
        onSave(apiKey)
    }
    MenuWindow(viewModel, rowCount = 3, width = 340.dp, onClose = onClose) { focus ->
        Text(
            text = message,
            color = Color.White.copy(alpha = 0.75f),
            fontSize = 13.sp,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 4.dp),
        )
        BasicTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            singleLine = true,
            textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
            cursorBrush = SolidColor(Color.White),
            keyboardOptions = KeyboardOptions(
                autoCorrect = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = focus.measureRow(0)
                .fillMaxWidth()
                .then(focus.item(0, onClick = { keyboard?.show() }))
                .padding(horizontal = 18.dp, vertical = 14.dp),
            decorationBox = { field ->
                Box {
                    if (apiKey.isEmpty()) Text("SteamGridDB API key", color = Color.White.copy(alpha = 0.45f), fontSize = 15.sp)
                    field()
                }
            },
        )
        MenuDivider()
        focus.MenuRow(1, "Save", onClick = ::save)
        MenuDivider()
        focus.MenuRow(2, "Get a Key") {
            SoundManager.playItemTap()
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(API_KEY_PAGE)))
            } catch (_: ActivityNotFoundException) {
                viewModel.showBrowserUnavailable()
            }
        }
    }
}

/** The window behind every menu in the middle of the screen. */
@Composable
private fun MenuWindow(
    viewModel: LauncherViewModel,
    rowCount: Int,
    width: Dp = MENU_WIDTH,
    onClose: () -> Unit,
    content: @Composable (MenuFocus) -> Unit,
) {
    Dialog(onDismissRequest = {
        // Outside taps bypass both the activity and the dialog content.
        viewModel.onTouchInteraction()
        onClose()
    }) {
        // Dialog has its own window, so its input bypasses MainActivity.
        val focus = rememberMenuFocus(rowCount)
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
                .menuPanel(focus, width),
        ) {
            content(focus)
        }
    }
}

@Composable
private fun Modifier.menuPanel(focus: MenuFocus, width: Dp = MENU_WIDTH): Modifier = this
    .width(width)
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
            .fillMaxWidth()
            .height(1.dp)
            .background(Color.White.copy(alpha = 0.15f)),
    )
}
