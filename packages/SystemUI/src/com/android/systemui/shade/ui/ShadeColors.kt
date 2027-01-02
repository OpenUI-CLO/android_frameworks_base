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
import com.android.internal.graphics.ColorUtils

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
        // Dark enough for white text over any content
        return if (isNightMode()) {
            ColorUtils.setAlphaComponent(0xFF080A10.toInt(), (0.60f * 255).toInt())
        } else {
            ColorUtils.setAlphaComponent(0xFF3A4458.toInt(), (0.75f * 255).toInt())
        }
    }

    @JvmStatic
    private fun Resources.shadePanelFallback(): Int {
        return if (isNightMode()) 0xFF0C0E14.toInt() else 0xFF3A4458.toInt()
    }

    // The whole shade is a single sheet: no second layer behind the notifications
    @JvmStatic
    private fun Resources.notificationScrimStandard(): Int {
        return ColorUtils.setAlphaComponent(shadePanelFallback(), 0)
    }

    @JvmStatic
    private fun Resources.notificationScrimFallback(): Int {
        return shadePanelFallback()
    }
}
