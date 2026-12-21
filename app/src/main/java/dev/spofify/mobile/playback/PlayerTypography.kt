package dev.spofify.mobile.playback

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Inline lyrics keep the same line metrics in every availability state. */
internal val playerSupportingTextStyle = TextStyle(
    fontSize = 14.sp,
    lineHeight = 20.3.sp,
    fontWeight = FontWeight.Normal,
)
