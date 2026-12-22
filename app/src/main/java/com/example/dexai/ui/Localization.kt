package com.example.dexai.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext

/**
 * Provides locale-overridden [Resources] for instant EN / Georgian switching
 * WITHOUT replacing [LocalContext] (keeping the real ComponentActivity intact
 * for ActivityResultContracts, CustomTabs, Settings intents, and Material 3).
 */
val LocalLocalizedResources = compositionLocalOf<Resources?> { null }

@Composable
@ReadOnlyComposable
fun tr(@StringRes id: Int): String {
    val res = LocalLocalizedResources.current ?: LocalContext.current.resources
    return runCatching { res.getString(id) }.getOrElse { "" }
}

@Composable
@ReadOnlyComposable
fun tr(@StringRes id: Int, vararg formatArgs: Any): String {
    val res = LocalLocalizedResources.current ?: LocalContext.current.resources
    return runCatching { res.getString(id, *formatArgs) }.getOrElse { "" }
}
