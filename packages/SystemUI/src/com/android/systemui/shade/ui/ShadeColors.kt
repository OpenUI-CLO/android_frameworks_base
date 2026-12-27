/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.shade.ui

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import com.android.internal.graphics.ColorUtils
import com.android.systemui.res.R

object ShadeColors {
    @JvmStatic
    fun Resources.shadePanel(blurSupported: Boolean): Int {
        return if (blurSupported) {
            shadePanelStandard()
        } else {
            shadePanelFallback()
        }
    }

    @JvmStatic
    fun Resources.notificationScrim(blurSupported: Boolean): Int {
        return if (blurSupported) {
            notificationScrimStandard()
        } else {
            notificationScrimFallback()
        }
    }

    @JvmStatic
    private fun Resources.isNightMode(): Boolean {
        return (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    @JvmStatic
    private fun Resources.shadePanelStandard(): Int {
        return if (isNightMode()) {
            ColorUtils.setAlphaComponent(
                getColor(R.color.shade_panel_base, null),
                (0.48f * 255).toInt(),
            )
        } else {
            // A white layer below keeps the panel light over a dark app
            val layerAbove = ColorUtils.setAlphaComponent(
                getColor(R.color.shade_panel_base, null),
                (0.28f * 255).toInt(),
            )
            val layerBelow = ColorUtils.setAlphaComponent(Color.WHITE, (0.24f * 255).toInt())
            ColorUtils.compositeColors(layerAbove, layerBelow)
        }
    }

    @JvmStatic
    private fun Resources.shadePanelFallback(): Int {
        return getColor(R.color.shade_panel_fallback, null)
    }

    @JvmStatic
    private fun Resources.notificationScrimStandard(): Int {
        val alpha = if (isNightMode()) 0.44f else 0.46f
        return ColorUtils.setAlphaComponent(
            getColor(R.color.notification_scrim_base, null),
            (alpha * 255).toInt(),
        )
    }

    @JvmStatic
    private fun Resources.notificationScrimFallback(): Int {
        return getColor(R.color.notification_scrim_fallback, null)
    }
}
