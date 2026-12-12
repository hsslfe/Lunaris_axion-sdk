/*
 * Copyright (C) 2026 AxionOS
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.axion.blur

import com.android.internal.graphics.drawable.AxBlurCustomization

internal fun AxBlurCustomization.State.resolveRim(requested: AxBlurRim): AxBlurRim =
    when {
        windowBlurDisabled && !effectsWithoutBlur -> requested
        rim.enabled -> AxBlurRimSettings.resolve(rim)
        else -> requested
    }

private object AxBlurRimSettings {
    private var config: AxBlurCustomization.Rim? = null
    private var style = AxBlurRim.None

    @Synchronized
    fun resolve(value: AxBlurCustomization.Rim): AxBlurRim {
        if (config !== value) {
            style =
                AxBlurRim(
                    enabled = value.enabled,
                    color = value.color,
                    strength = value.strength,
                    topAlpha = value.topAlpha,
                    bottomAlpha = value.bottomAlpha,
                    sideAlpha = value.sideAlpha,
                    edgeWidthDp = value.edgeWidthDp,
                    glowDepthDp = value.glowDepthDp,
                    glowAlpha = value.glowAlpha,
                    cornerWidthScale = value.cornerWidthScale,
                    cornerAlphaScale = value.cornerAlphaScale,
                    cornerTaperPower = value.cornerTaperPower,
                    style = value.style,
                    lightAngleDeg = value.lightAngleDeg,
                    lightIntensity = value.lightIntensity,
                    oppositeLightIntensity = value.oppositeLightIntensity,
                    lightAngleRange = value.lightAngleRange,
                    glassEdgeWidthDp = value.glassEdgeWidthDp,
                    glassEdgePower = value.glassEdgePower,
                    liquidRefraction = value.liquidRefraction,
                    liquidBevelWidthDp = value.liquidBevelWidthDp,
                    liquidChroma = value.liquidChroma,
                )
            config = value
        }
        return style
    }
}
