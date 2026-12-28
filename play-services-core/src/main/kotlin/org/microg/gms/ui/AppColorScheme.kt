/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/389
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import com.google.android.material.color.MaterialColors
import com.google.android.material.R as MaterialR
import androidx.appcompat.R as AppCompatR

/**
 * The app's View theme palette as a Compose [ColorScheme]: the same colors the XML screens use,
 * so Compose screens follow dynamic color (API 31+) and the static md_theme palette below it.
 * Each role falls back to the Compose baseline when the context's theme does not define it.
 */
fun Context.appColorScheme(darkTheme: Boolean): ColorScheme {
    val base = if (darkTheme) darkColorScheme() else lightColorScheme()
    fun color(attr: Int, fallback: Color) = Color(MaterialColors.getColor(this, attr, fallback.toArgb()))
    return base.copy(
        primary = color(AppCompatR.attr.colorPrimary, base.primary),
        onPrimary = color(MaterialR.attr.colorOnPrimary, base.onPrimary),
        primaryContainer = color(MaterialR.attr.colorPrimaryContainer, base.primaryContainer),
        onPrimaryContainer = color(MaterialR.attr.colorOnPrimaryContainer, base.onPrimaryContainer),
        inversePrimary = color(MaterialR.attr.colorPrimaryInverse, base.inversePrimary),
        secondary = color(MaterialR.attr.colorSecondary, base.secondary),
        onSecondary = color(MaterialR.attr.colorOnSecondary, base.onSecondary),
        secondaryContainer = color(MaterialR.attr.colorSecondaryContainer, base.secondaryContainer),
        onSecondaryContainer = color(MaterialR.attr.colorOnSecondaryContainer, base.onSecondaryContainer),
        tertiary = color(MaterialR.attr.colorTertiary, base.tertiary),
        onTertiary = color(MaterialR.attr.colorOnTertiary, base.onTertiary),
        tertiaryContainer = color(MaterialR.attr.colorTertiaryContainer, base.tertiaryContainer),
        onTertiaryContainer = color(MaterialR.attr.colorOnTertiaryContainer, base.onTertiaryContainer),
        background = color(android.R.attr.colorBackground, base.background),
        onBackground = color(MaterialR.attr.colorOnBackground, base.onBackground),
        surface = color(MaterialR.attr.colorSurface, base.surface),
        onSurface = color(MaterialR.attr.colorOnSurface, base.onSurface),
        surfaceVariant = color(MaterialR.attr.colorSurfaceVariant, base.surfaceVariant),
        onSurfaceVariant = color(MaterialR.attr.colorOnSurfaceVariant, base.onSurfaceVariant),
        surfaceTint = color(AppCompatR.attr.colorPrimary, base.surfaceTint),
        inverseSurface = color(MaterialR.attr.colorSurfaceInverse, base.inverseSurface),
        inverseOnSurface = color(MaterialR.attr.colorOnSurfaceInverse, base.inverseOnSurface),
        error = color(AppCompatR.attr.colorError, base.error),
        onError = color(MaterialR.attr.colorOnError, base.onError),
        errorContainer = color(MaterialR.attr.colorErrorContainer, base.errorContainer),
        onErrorContainer = color(MaterialR.attr.colorOnErrorContainer, base.onErrorContainer),
        outline = color(MaterialR.attr.colorOutline, base.outline),
        outlineVariant = color(MaterialR.attr.colorOutlineVariant, base.outlineVariant),
        surfaceBright = color(MaterialR.attr.colorSurfaceBright, base.surfaceBright),
        surfaceDim = color(MaterialR.attr.colorSurfaceDim, base.surfaceDim),
        surfaceContainer = color(MaterialR.attr.colorSurfaceContainer, base.surfaceContainer),
        surfaceContainerHigh = color(MaterialR.attr.colorSurfaceContainerHigh, base.surfaceContainerHigh),
        surfaceContainerHighest = color(MaterialR.attr.colorSurfaceContainerHighest, base.surfaceContainerHighest),
        surfaceContainerLow = color(MaterialR.attr.colorSurfaceContainerLow, base.surfaceContainerLow),
        surfaceContainerLowest = color(MaterialR.attr.colorSurfaceContainerLowest, base.surfaceContainerLowest),
    )
}

/** [MaterialTheme] with [appColorScheme], for Compose screens hosted in the app's activities. */
@Composable
fun AppMaterialTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colorScheme = remember(context, darkTheme) { context.appColorScheme(darkTheme) }
    MaterialTheme(colorScheme = colorScheme, content = content)
}
