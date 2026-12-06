/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.nearby.exposurenotification.ui

import android.view.View
import androidx.annotation.AttrRes
import androidx.databinding.BindingAdapter
import androidx.preference.PreferenceGroup
import org.microg.gms.nearby.core.R
import org.microg.gms.ui.resolveColor

@BindingAdapter("app:backgroundColorAttr")
fun View.setBackgroundColorAttribute(@AttrRes resId: Int) = context.resolveColor(resId)?.let { setBackgroundColor(it) }

/**
 * Gives the visible preferences of this group the grouped card shapes of the settings (top,
 * middle, bottom, or single when alone), [secondary] for app lists. With [hideWhenEmpty] the
 * group is hidden while none of them is visible, so it leaves no gap.
 *
 * Call it right after changing which preferences are visible (or adding / removing them): the
 * list rebuilds on such a change and then uses the new layouts.
 */
fun PreferenceGroup.applyCardShapes(secondary: Boolean = false, hideWhenEmpty: Boolean = false) {
    val visible = (0 until preferenceCount).map { getPreference(it) }.filter { it.isVisible }
    visible.forEachIndexed { index, preference ->
        preference.layoutResource = when {
            visible.size == 1 -> if (secondary) R.layout.preference_material_secondary_single else R.layout.preference_material_single
            index == 0 -> if (secondary) R.layout.preference_material_secondary_top else R.layout.preference_material_top
            index == visible.size - 1 -> if (secondary) R.layout.preference_material_secondary_bottom else R.layout.preference_material_bottom
            else -> if (secondary) R.layout.preference_material_secondary_middle else R.layout.preference_material_middle
        }
    }
    if (hideWhenEmpty) isVisible = visible.isNotEmpty()
}
