package com.vitalauncher.app.ui.components

import androidx.annotation.DrawableRes
import com.vitalauncher.app.R
import com.vitalauncher.app.model.ButtonGlyphs

val ButtonGlyphs.label: String
    get() = when (this) {
        ButtonGlyphs.PLAYSTATION -> "PlayStation"
        ButtonGlyphs.XBOX -> "Xbox"
    }

// Named by position on the pad, as the two styles share the same layout.

/** Android's Y button. */
@get:DrawableRes
val ButtonGlyphs.top: Int
    get() = if (this == ButtonGlyphs.XBOX) R.drawable.ic_button_y else R.drawable.ic_button_triangle

/** Android's B button. */
@get:DrawableRes
val ButtonGlyphs.right: Int
    get() = if (this == ButtonGlyphs.XBOX) R.drawable.ic_button_b else R.drawable.ic_button_circle

/** Android's A button. */
@get:DrawableRes
val ButtonGlyphs.bottom: Int
    get() = if (this == ButtonGlyphs.XBOX) R.drawable.ic_button_a else R.drawable.ic_button_cross

/** Android's X button. */
@get:DrawableRes
val ButtonGlyphs.left: Int
    get() = if (this == ButtonGlyphs.XBOX) R.drawable.ic_button_x else R.drawable.ic_button_square
