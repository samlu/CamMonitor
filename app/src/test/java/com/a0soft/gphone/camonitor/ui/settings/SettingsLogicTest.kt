package com.a0soft.gphone.camonitor.ui.settings

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import com.a0soft.gphone.camonitor.AppScreen
import com.a0soft.gphone.camonitor.MainActivity
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.ui.common.LocaleHelper
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsLogicTest {

    @Test
    fun testLanguageLabelResIdMappings() {
        assertEquals(R.string.language_system_default, languageLabelResId(LocaleHelper.LANGUAGE_FOLLOW_SYSTEM))
        assertEquals(R.string.language_english, languageLabelResId(LocaleHelper.LANGUAGE_EN))
        assertEquals(R.string.language_english, languageLabelResId("en-US"))
        assertEquals(R.string.language_simplified_chinese, languageLabelResId(LocaleHelper.LANGUAGE_ZH_CN))
        assertEquals(R.string.language_simplified_chinese, languageLabelResId("zh-Hans"))
        assertEquals(R.string.language_simplified_chinese, languageLabelResId("zh-Hans-CN"))
        assertEquals(R.string.language_simplified_chinese, languageLabelResId("zh-SG"))
        assertEquals(R.string.language_simplified_chinese, languageLabelResId("zh"))
        assertEquals(R.string.language_traditional_chinese, languageLabelResId(LocaleHelper.LANGUAGE_ZH_TW))
        assertEquals(R.string.language_traditional_chinese, languageLabelResId("zh-Hant"))
        assertEquals(R.string.language_traditional_chinese, languageLabelResId("zh-Hant-TW"))
        assertEquals(R.string.language_traditional_chinese, languageLabelResId("zh-HK"))
        assertEquals(R.string.language_japanese, languageLabelResId(LocaleHelper.LANGUAGE_JA))
        assertEquals(R.string.language_japanese, languageLabelResId("ja-JP"))
        assertEquals(R.string.language_system_default, languageLabelResId("fr-FR"))
    }

    @Test
    fun testSettingsGroupItemShapeCorners() {
        assertEquals(RoundedCornerShape(20.dp), settingsGroupItemShape(index = 0, count = 1))
        assertEquals(
            RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 4.dp, bottomEnd = 4.dp),
            settingsGroupItemShape(index = 0, count = 2)
        )
        assertEquals(
            RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 20.dp, bottomEnd = 20.dp),
            settingsGroupItemShape(index = 1, count = 2)
        )
        assertEquals(RoundedCornerShape(4.dp), settingsGroupItemShape(index = 1, count = 3))
    }

    @Test
    fun testSaveAndRestoreSafeBackStackPreservesSettingsAndDropsTransientScreens() {
        assertEquals(listOf(AppScreen.HOME), MainActivity.restoreSafeBackStack(emptyList()))

        val settingsKeys = MainActivity.saveSafeBackStack(listOf(AppScreen.HOME, AppScreen.SETTINGS))
        assertEquals(listOf("home", "settings"), settingsKeys)
        assertEquals(
            listOf(AppScreen.HOME, AppScreen.SETTINGS),
            MainActivity.restoreSafeBackStack(settingsKeys)
        )

        val logsKeys = MainActivity.saveSafeBackStack(listOf(AppScreen.HOME, AppScreen.SETTINGS, AppScreen.LOGS))
        assertEquals(
            listOf(AppScreen.HOME, AppScreen.SETTINGS, AppScreen.LOGS),
            MainActivity.restoreSafeBackStack(logsKeys)
        )

        assertEquals(
            listOf(AppScreen.HOME, AppScreen.SETTINGS),
            MainActivity.restoreSafeBackStack(listOf("settings"))
        )

        val transientKeys = MainActivity.saveSafeBackStack(
            listOf(AppScreen.HOME, AppScreen.CAMERA_MODE, AppScreen.VIEWER_MODE, AppScreen.CAMERA_PAIRING)
        )
        assertEquals(listOf("home"), transientKeys)
        assertEquals(
            listOf(AppScreen.HOME),
            MainActivity.restoreSafeBackStack(listOf("home", "camera_mode", "unknown"))
        )
    }
}
