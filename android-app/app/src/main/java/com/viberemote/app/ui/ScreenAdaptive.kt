package com.viberemote.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp

enum class ScreenLayoutClass {
    COMPACT_PORTRAIT,
    COMPACT_LANDSCAPE,
    MINI_SPLIT,
    TABLET_PORTRAIT,
    TABLET_LANDSCAPE,
}

enum class AppWorkMode(val label: String) {
    TOUCHPAD("触控&转字"),
    WIRELESS_MIC("麦 / 音响"),
    DUAL_PANE("双栏同屏"),
}

data class AdaptiveScreenState(
    val layoutClass: ScreenLayoutClass,
    val widthDp: Int,
    val heightDp: Int,
    val isLandscape: Boolean,
    val isTablet: Boolean,
    val isMultiWindow: Boolean,
    val supportsDualPane: Boolean,
    val badgeLabel: String,
)

@Composable
fun rememberAdaptiveScreenState(
    maxWidth: Dp,
    maxHeight: Dp,
    isMultiWindow: Boolean,
): AdaptiveScreenState {
    val w = maxWidth.value.toInt()
    val h = maxHeight.value.toInt()
    return remember(w, h, isMultiWindow) {
        val isLandscape = w > h
        val smallest = minOf(w, h)
        val isTablet = smallest >= 600 || (w >= 760 && h >= 520)

        val layoutClass = when {
            (isMultiWindow && (w < 430 || h < 500)) || h < 420 -> ScreenLayoutClass.MINI_SPLIT
            w >= 760 && isLandscape && h >= 500 -> ScreenLayoutClass.TABLET_LANDSCAPE
            w >= 600 && !isLandscape -> ScreenLayoutClass.TABLET_PORTRAIT
            isLandscape -> ScreenLayoutClass.COMPACT_LANDSCAPE
            else -> ScreenLayoutClass.COMPACT_PORTRAIT
        }

        val supportsDualPane = layoutClass == ScreenLayoutClass.TABLET_LANDSCAPE
        val badgeLabel = when (layoutClass) {
            ScreenLayoutClass.TABLET_LANDSCAPE -> if (isMultiWindow) "平板分屏·双栏" else "平板横屏·双栏"
            ScreenLayoutClass.TABLET_PORTRAIT -> if (isMultiWindow) "平板分屏·竖栏" else "平板竖屏"
            ScreenLayoutClass.MINI_SPLIT -> "小窗紧凑"
            ScreenLayoutClass.COMPACT_LANDSCAPE -> if (isMultiWindow) "横屏分屏" else "横屏适配"
            ScreenLayoutClass.COMPACT_PORTRAIT -> if (isMultiWindow) "分屏竖屏" else "竖屏"
        }

        AdaptiveScreenState(
            layoutClass = layoutClass,
            widthDp = w,
            heightDp = h,
            isLandscape = isLandscape,
            isTablet = isTablet,
            isMultiWindow = isMultiWindow,
            supportsDualPane = supportsDualPane,
            badgeLabel = badgeLabel,
        )
    }
}
