/*
 * Copyright (C) 2025-2026 AxionOS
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

package com.android.axion.blur

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.android.axion.blur.domain.interactor.AxBackdropBlurInteractor
import com.android.axion.blur.model.AxBackdropBlurSettingsSubscription
import com.android.axion.blur.ui.view.AxViewBackdropBlur
import com.android.axion.blur.ui.view.AxBlurRimPainter
import com.android.internal.graphics.drawable.AxBlurCustomization
import kotlin.math.roundToInt

open class AxBackdropBlurSourceLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val contentNode = RenderNode("AxBackdropBlurSource")
    private var hasRecordedContent = false
    private val recordedListeners = mutableSetOf<Runnable>()

    val backdropRenderNode: RenderNode?
        get() = contentNode.takeIf { hasRecordedContent && it.hasDisplayList() }

    fun addOnBackdropRecordedListener(listener: Runnable) {
        recordedListeners += listener
    }

    fun removeOnBackdropRecordedListener(listener: Runnable) {
        recordedListeners -= listener
    }

    override fun draw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated && width > 0 && height > 0) {
            contentNode.setPosition(0, 0, width, height)
            val recordingCanvas = contentNode.beginRecording(width, height)
            super.draw(recordingCanvas)
            contentNode.endRecording()
            hasRecordedContent = true
            canvas.drawRenderNode(contentNode)
            recordedListeners.forEach { it.run() }
        } else {
            hasRecordedContent = false
            super.draw(canvas)
        }
    }

    override fun onDetachedFromWindow() {
        contentNode.discardDisplayList()
        hasRecordedContent = false
        super.onDetachedFromWindow()
    }
}

class AxBackdropBlurSourceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AxBackdropBlurSourceLayout(context, attrs, defStyleAttr)

class AxBackdropBlurRenderer @JvmOverloads constructor(
    private val view: View,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) {
    private val blurNode = RenderNode("AxBackdropBlur")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val childRect = RectF()
    private val rimPainter by lazy { AxBlurRimPainter() }
    private val nativeBackdropBlur = AxViewBackdropBlur(view, observeSettings = false, applyGlobalCustomization = false).apply {
        setDrawRimWithBlur(false)
        setEnabled(true)
    }
    private val transformMatrix = Matrix()
    private val sourceBounds = RectF()
    private var blurEffect: AndroidRenderEffect? = null
    private var blurEffectRadius = -1f
    private var observedSource: AxBackdropBlurSourceLayout? = null
    private var observingPreDraw = false
    private var useSettingsBlurRadius = true
    private var useSettingsTint = true
    private var useSettingsFallback = true
    private var enabled = true
    private var preferSourceBlur = false
    private var requireSourceBlur = false
    private var forceSourceBlurUpdate = false
    private var sourceBlurUpdateSuppressed = false
    private var sourceBlurRecorded = false
    private var sourceBlurDirty = true
    private var recordedSourceState = SourceRecord()
    private val customization = AxBlurCustomization.getInstance(view.context)
    private var customizationState = customization.state
    private var systemBlurEnabled = true
    private var resolvedRadiusPx = 0f
    private var resolvedTintColor = AndroidColor.TRANSPARENT
    private var storedBlurRadiusPx = 0f
    private var storedBackdropTintColor = AndroidColor.TRANSPARENT
    private var storedFallbackColor = AndroidColor.TRANSPARENT
    private val blurInteractor = AxBackdropBlurInteractor(view.context)
    private var settingsObserver: AxBackdropBlurSettingsSubscription? = null
    private val sourceRecordedListener = Runnable {
        sourceBlurDirty = true
        view.postInvalidateOnAnimation()
    }
    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        if (invalidateOnPreDraw) view.postInvalidateOnAnimation()
        true
    }

    var blurRadiusPx: Float
        get() = resolvedRadiusPx
        set(value) {
            useSettingsBlurRadius = false
            updateBlurRadiusPx(value)
        }

    var cornerRadiusPx: Float = 0f
        set(value) {
            val coerced = if (value.isFinite()) value.coerceAtLeast(0f) else 0f
            if (field != coerced) {
                field = coerced
                view.invalidate()
            }
        }

    var rim: AxBlurRim = AxBlurRim.None
        set(value) {
            if (field == value) return
            field = value
            view.invalidate()
        }

    fun setRimEnabled(enabled: Boolean) {
        rim = rim.copy(enabled = enabled)
    }

    var backdropTintColor: Int
        get() = resolvedTintColor
        set(value) {
            useSettingsTint = false
            updateBackdropTintColor(value)
        }

    var fallbackColor: Int
        get() = storedFallbackColor
        set(value) {
            useSettingsFallback = false
            updateFallbackColor(value)
        }

    var sourceId: Int = View.NO_ID
        set(value) {
            if (field != value) {
                field = value
                sourceView = null
                resolveSource()
                updateSourceObserver()
                discardSourceBlur()
                view.invalidate()
            }
        }

    var sourceView: View? = null
        set(value) {
            if (field !== value) {
                removeSourceObserver()
                field = value
                updateSourceObserver()
                discardSourceBlur()
                view.invalidate()
            }
        }

    var invalidateOnPreDraw: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                updatePreDrawObserver()
            }
        }

    init {
        applyAttributes(attrs, defStyleAttr)
        applySystemBlurSettings()
    }

    fun onAttachedToWindow() {
        nativeBackdropBlur.onAttachedToWindow()
        val handler = view.handler
        if (handler != null && settingsObserver == null) {
            settingsObserver = blurInteractor.createSubscription(handler = handler) {
                applySystemBlurSettings()
            }.also { it.start() }
        }
        applySystemBlurSettings()
        resolveSource()
        updateSourceObserver()
        updatePreDrawObserver()
    }

    fun onDetachedFromWindow() {
        settingsObserver?.stop()
        settingsObserver = null
        removePreDrawObserver()
        removeSourceObserver()
        nativeBackdropBlur.onDetachedFromWindow()
        discardSourceBlur()
    }

    fun onVisibilityAggregated(isVisible: Boolean) {
        if (isVisible) {
            view.invalidate()
        } else {
            clear()
        }
    }

    fun draw(canvas: Canvas) {
        val drawn = drawBackdrop(canvas)
        val resolvedRim = customizationState.resolveRim(rim)
        if (drawn && resolvedRim.enabled) {
            rimPainter.draw(
                canvas, resolvedRim, view.resources.displayMetrics.density,
                0f, 0f, view.width.toFloat(), view.height.toFloat(), cornerRadiusPx,
            )
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        if (!enabled) clear()
        view.invalidate()
    }

    fun clear() {
        nativeBackdropBlur.clear()
        discardSourceBlur()
    }

    fun setPreferSourceBlur(prefer: Boolean) {
        if (preferSourceBlur == prefer) return
        preferSourceBlur = prefer
        view.invalidate()
    }

    fun setRequireSourceBlur(require: Boolean) {
        if (requireSourceBlur == require) return
        requireSourceBlur = require
        nativeBackdropBlur.setRequireSourceBlur(require)
        view.invalidate()
    }

    fun setForceSourceBlurUpdate(force: Boolean) {
        if (forceSourceBlurUpdate == force) return
        forceSourceBlurUpdate = force
        sourceBlurDirty = true
        nativeBackdropBlur.setForceSourceBlurUpdate(force)
        view.invalidate()
    }

    fun setSourceBlurUpdateSuppressed(suppressed: Boolean) {
        if (sourceBlurUpdateSuppressed == suppressed) return
        val wasSuppressed = sourceBlurUpdateSuppressed
        sourceBlurUpdateSuppressed = suppressed
        if (wasSuppressed && !suppressed) {
            sourceBlurDirty = true
        }
        nativeBackdropBlur.setSourceBlurUpdateSuppressed(suppressed)
        view.invalidate()
    }

    fun refreshSourceBlur() {
        discardSourceBlur()
        nativeBackdropBlur.refreshSourceBlur()
        view.invalidate()
    }

    fun setBlurRadiusDp(radius: Float) {
        blurRadiusPx = radius * view.resources.displayMetrics.density
    }

    private fun applyAttributes(attrs: AttributeSet?, defStyleAttr: Int) {
        val array = view.context.obtainStyledAttributes(
            attrs,
            R.styleable.AxBackdropBlurLayout,
            defStyleAttr,
            0,
        )
        try {
            if (array.hasValue(R.styleable.AxBackdropBlurLayout_axBackdropBlurRadius)) {
                blurRadiusPx = array.getDimension(
                    R.styleable.AxBackdropBlurLayout_axBackdropBlurRadius,
                    AxBackdropBlurInteractor.maxBlurRadiusPx(view.context),
                )
            }
            cornerRadiusPx = array.getDimension(
                R.styleable.AxBackdropBlurLayout_axBackdropBlurCornerRadius,
                0f,
            )
            val defaults = AxBlurRim.ColorOS
            val density = view.resources.displayMetrics.density
            rim = AxBlurRim(
                enabled = array.getBoolean(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimEnabled, false),
                color = array.getColor(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimColor, defaults.color),
                strength = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimStrength, defaults.strength),
                topAlpha = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimTopAlpha, defaults.topAlpha),
                bottomAlpha = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimBottomAlpha, defaults.bottomAlpha),
                sideAlpha = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimSideAlpha, defaults.sideAlpha),
                edgeWidthDp = array.getDimension(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimEdgeWidth, defaults.edgeWidthDp * density) / density,
                glowDepthDp = array.getDimension(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimGlowDepth, defaults.glowDepthDp * density) / density,
                glowAlpha = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimGlowAlpha, defaults.glowAlpha),
                cornerWidthScale = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimCornerWidthScale, defaults.cornerWidthScale),
                cornerAlphaScale = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimCornerAlphaScale, defaults.cornerAlphaScale),
                cornerTaperPower = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimCornerTaperPower, defaults.cornerTaperPower),
                style = array.getInt(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimStyle, defaults.style),
                lightAngleDeg = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLightAngle, defaults.lightAngleDeg),
                lightIntensity = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLightIntensity, defaults.lightIntensity),
                oppositeLightIntensity = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimOppositeIntensity, defaults.oppositeLightIntensity),
                lightAngleRange = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLightAngleRange, defaults.lightAngleRange),
                glassEdgeWidthDp = array.getDimension(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimGlassEdgeWidth, defaults.glassEdgeWidthDp * density) / density,
                glassEdgePower = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimGlassEdgePower, defaults.glassEdgePower),
                liquidRefraction = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLiquidRefraction, defaults.liquidRefraction),
                liquidBevelWidthDp = array.getDimension(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLiquidBevelWidth, defaults.liquidBevelWidthDp * density) / density,
                liquidChroma = array.getFloat(R.styleable.AxBackdropBlurLayout_axBackdropBlurRimLiquidChroma, defaults.liquidChroma),
            )
            if (array.hasValue(R.styleable.AxBackdropBlurLayout_axBackdropBlurTint)) {
                backdropTintColor = array.getColor(
                    R.styleable.AxBackdropBlurLayout_axBackdropBlurTint,
                    AxBlurColors.tint(view.context),
                )
            }
            if (array.hasValue(R.styleable.AxBackdropBlurLayout_axBackdropBlurFallbackColor)) {
                fallbackColor = array.getColor(
                    R.styleable.AxBackdropBlurLayout_axBackdropBlurFallbackColor,
                    AxBlurColors.fallback(view.context),
                )
            }
            sourceId = array.getResourceId(
                R.styleable.AxBackdropBlurLayout_axBackdropBlurSource,
                View.NO_ID,
            )
            invalidateOnPreDraw = array.getBoolean(
                R.styleable.AxBackdropBlurLayout_axBackdropBlurInvalidateOnPreDraw,
                false,
            )
        } finally {
            array.recycle()
        }
    }

    private fun applySystemBlurSettings() {
        val settings = blurInteractor.settings()
        customizationState = settings.customization
        systemBlurEnabled = settings.enabled
        val tint = AxBlurColors.tint(view.context)
        if (useSettingsBlurRadius) updateBlurRadiusPx(settings.blurRadiusPx)
        if (useSettingsTint) updateBackdropTintColor(tint)
        updateResolvedCustomization()
        if (useSettingsFallback) {
            updateFallbackColor(
                if (settings.enabled) tint else AxBlurColors.fallback(view.context),
            )
        }
        view.invalidate()
    }

    private fun updateBlurRadiusPx(value: Float) {
        val coerced = if (value.isFinite()) value.coerceAtLeast(0f) else 0f
        if (storedBlurRadiusPx != coerced) {
            storedBlurRadiusPx = coerced
            updateResolvedCustomization()
        }
    }

    private fun updateBackdropTintColor(value: Int) {
        if (storedBackdropTintColor != value) {
            storedBackdropTintColor = value
            updateResolvedCustomization()
        }
    }

    private fun updateResolvedCustomization() {
        val radius = if (useSettingsBlurRadius && !systemBlurEnabled) {
            0f
        } else {
            customizationState.resolveRadius(view.context, storedBlurRadiusPx)
        }
        val tint = customizationState.resolveTint(view.context, storedBackdropTintColor)
        if (resolvedRadiusPx != radius) {
            resolvedRadiusPx = radius
            blurEffect = null
            sourceBlurDirty = true
            view.invalidate()
        }
        if (resolvedTintColor != tint) {
            resolvedTintColor = tint
            view.invalidate()
        }
    }

    private fun updateFallbackColor(value: Int) {
        if (storedFallbackColor != value) {
            storedFallbackColor = value
            view.invalidate()
        }
    }

    private fun drawBackdrop(canvas: Canvas): Boolean {
        if (!enabled || !shouldDraw()) return false

        if (preferSourceBlur) {
            val drewCrossWindow = drawCrossWindowBlur(canvas)
            if (drewCrossWindow && shouldUseCrossWindowBlur()) {
                if (sourceBlurRecorded) discardSourceBlur()
                drawColor(canvas, backdropTintColor)
                return true
            }
            val drewSource = drawSourceBlur(canvas)
            if (drewSource) return true
            if (drewCrossWindow) {
                nativeBackdropBlur.clearCrossWindowBlur()
            }
            if (requireSourceBlur) return false
            drawColor(canvas, resolvedFallbackColor())
            return true
        }

        if (drawCrossWindowBlur(canvas)) {
            drawColor(canvas, backdropTintColor)
            return true
        }

        if (drawSourceBlur(canvas)) return true
        drawColor(canvas, resolvedFallbackColor())
        return true
    }

    private fun resolvedFallbackColor(): Int {
        return if (useSettingsBlurRadius && !systemBlurEnabled && !customizationState.effectsWithoutBlur) fallbackColor
            else customizationState.resolveTint(view.context, fallbackColor)
    }

    private fun drawSourceBlur(canvas: Canvas): Boolean {
        if (!canDrawNativeBlur(canvas)) return false
        val source = resolveDrawSource() ?: return false
        if (shouldRecordSource(source) && !recordSource(source)) return false
        if (!sourceBlurRecorded) return false
        blurNode.setRenderEffect(resolveBlurEffect())
        withClip(canvas) {
            canvas.drawRenderNode(blurNode)
            drawColorUnclipped(canvas, backdropTintColor)
        }
        return true
    }

    private fun shouldRecordSource(source: View): Boolean {
        if (sourceBlurUpdateSuppressed && sourceBlurRecorded) return false
        return forceSourceBlurUpdate ||
            sourceBlurDirty ||
            !sourceBlurRecorded ||
            recordedSourceState != sourceRecordFor(source) ||
            source.isDirty
    }

    private fun drawCrossWindowBlur(canvas: Canvas): Boolean {
        nativeBackdropBlur.setRim(customizationState.resolveRim(rim))
        nativeBackdropBlur.setBlurRadiusPx(blurRadiusPx)
        return nativeBackdropBlur.draw(
            canvas,
            0,
            0,
            view.width,
            view.height,
            cornerRadiusPx,
        )
    }

    private fun canDrawNativeBlur(canvas: Canvas): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            blurRadiusPx.roundToInt() > 0 &&
            canvas.isHardwareAccelerated &&
            view.width > 0 &&
            view.height > 0
    }

    private fun shouldDraw(): Boolean {
        return view.visibility == View.VISIBLE &&
            view.width > 0 &&
            view.height > 0
    }

    private fun resolveDrawSource(): View? {
        resolveSource()
        return sourceView ?: view.parent as? View
    }

    private fun recordSource(source: View): Boolean {
        val nextRecord = sourceRecordFor(source)
        if (source === view || source.width <= 0 || source.height <= 0) return false

        blurNode.setPosition(0, 0, view.width, view.height)
        val recordingCanvas = blurNode.beginRecording(view.width, view.height)
        val save = recordingCanvas.save()
        transformMatrix.reset()
        source.transformMatrixToGlobal(transformMatrix)
        view.transformMatrixToLocal(transformMatrix)
        recordingCanvas.concat(transformMatrix)
        val recorded = drawSource(recordingCanvas, source)
        recordingCanvas.restoreToCount(save)
        blurNode.endRecording()
        sourceBlurRecorded = recorded
        sourceBlurDirty = !recorded
        recordedSourceState = nextRecord
        if (!recorded) {
            blurNode.discardDisplayList()
        }
        return recorded
    }

    private fun shouldUseCrossWindowBlur(): Boolean {
        val root = view.rootView
        val rootArea = areaOf(root.width, root.height)
        return rootArea > 0 && areaOf(view.width, view.height) >= rootArea / 2
    }

    private fun areaOf(width: Int, height: Int): Long {
        if (width <= 0 || height <= 0) return 0L
        return width.toLong() * height.toLong()
    }

    private fun sourceGeometry(source: View): SourceGeometry {
        sourceBounds.set(0f, 0f, source.width.toFloat(), source.height.toFloat())
        transformMatrix.reset()
        source.transformMatrixToGlobal(transformMatrix)
        view.transformMatrixToLocal(transformMatrix)
        transformMatrix.mapRect(sourceBounds)
        return SourceGeometry(
            left = sourceBounds.left,
            top = sourceBounds.top,
            right = sourceBounds.right,
            bottom = sourceBounds.bottom,
        )
    }

    private fun sourceRecordFor(source: View): SourceRecord {
        return SourceRecord(
            viewWidth = view.width,
            viewHeight = view.height,
            sourceWidth = source.width,
            sourceHeight = source.height,
            sourceScrollX = source.scrollX,
            sourceScrollY = source.scrollY,
            sourceChildCount = sourceChildCount(source),
            geometry = sourceGeometry(source),
        )
    }

    private fun sourceChildCount(source: View): Int {
        return if (source is ViewGroup) source.childCount else -1
    }

    private fun discardSourceBlur() {
        blurNode.discardDisplayList()
        sourceBlurRecorded = false
        sourceBlurDirty = true
        recordedSourceState = SourceRecord()
    }

    private fun drawSource(canvas: Canvas, source: View): Boolean {
        val sourceNode = (source as? AxBackdropBlurSourceLayout)?.backdropRenderNode
        if (sourceNode != null) {
            canvas.drawRenderNode(sourceNode)
            return true
        }
        if (source is ViewGroup) {
            val targetBranch = findTargetBranch(source, view)
            if (targetBranch != null) {
                drawViewGroupWithoutTarget(canvas, source, targetBranch)
                return true
            }
        }
        source.draw(canvas)
        return true
    }

    private fun findTargetBranch(group: ViewGroup, target: View): View? {
        var current = target
        while (current.parent is View) {
            val parent = current.parent as View
            if (parent === group) return current
            current = parent
        }
        return null
    }

    private fun drawViewGroupWithoutTarget(canvas: Canvas, group: ViewGroup, targetBranch: View) {
        drawViewBackground(canvas, group)
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child !== targetBranch) {
                drawChild(canvas, group, child)
            }
        }
    }

    private fun drawViewBackground(canvas: Canvas, source: View) {
        val background = source.background ?: return
        val save = canvas.save()
        canvas.translate(source.scrollX.toFloat(), source.scrollY.toFloat())
        background.draw(canvas)
        canvas.restoreToCount(save)
    }

    private fun drawChild(canvas: Canvas, parent: ViewGroup, child: View) {
        if (child.visibility != View.VISIBLE || child.alpha <= 0f) return
        val left = (child.left - parent.scrollX).toFloat()
        val top = (child.top - parent.scrollY).toFloat()
        val matrix = child.matrix
        val save = if (child.alpha < 1f) {
            childRect.set(0f, 0f, child.width.toFloat(), child.height.toFloat())
            if (!matrix.isIdentity) {
                matrix.mapRect(childRect)
            }
            childRect.offset(left, top)
            canvas.saveLayerAlpha(
                childRect.left,
                childRect.top,
                childRect.right,
                childRect.bottom,
                (child.alpha * 255).roundToInt().coerceIn(0, 255),
            )
        } else {
            canvas.save()
        }
        canvas.translate(left, top)
        if (!matrix.isIdentity) {
            canvas.concat(matrix)
        }
        child.draw(canvas)
        canvas.restoreToCount(save)
    }

    private fun resolveBlurEffect(): AndroidRenderEffect? {
        if (blurRadiusPx <= 0f) return null
        val cached = blurEffect
        if (cached != null && blurEffectRadius == blurRadiusPx) {
            return cached
        }
        return AndroidRenderEffect.createBlurEffect(
            blurRadiusPx,
            blurRadiusPx,
            Shader.TileMode.CLAMP,
        ).also {
            blurEffect = it
            blurEffectRadius = blurRadiusPx
        }
    }

    private fun drawColor(canvas: Canvas, color: Int) {
        withClip(canvas) { drawColorUnclipped(canvas, color) }
    }

    private fun drawColorUnclipped(canvas: Canvas, color: Int) {
        if (AndroidColor.alpha(color) > 0) {
            paint.color = color
            canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), paint)
        }
    }

    private inline fun withClip(canvas: Canvas, block: () -> Unit) {
        val save = canvas.save()
        if (cornerRadiusPx > 0f) {
            rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
            path.rewind()
            path.addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            canvas.clipPath(path)
        }
        block()
        canvas.restoreToCount(save)
    }

    private fun resolveSource() {
        if (sourceView == null && sourceId != View.NO_ID) {
            sourceView = view.rootView?.findViewById(sourceId)
        }
    }

    private fun updatePreDrawObserver() {
        if (invalidateOnPreDraw && view.isAttachedToWindow) {
            addPreDrawObserver()
        } else {
            removePreDrawObserver()
        }
    }

    private fun updateSourceObserver() {
        if (!view.isAttachedToWindow) {
            removeSourceObserver()
            return
        }
        val source = sourceView as? AxBackdropBlurSourceLayout
        if (observedSource !== source) {
            removeSourceObserver()
            if (source != null) {
                source.addOnBackdropRecordedListener(sourceRecordedListener)
                observedSource = source
            }
        }
    }

    private fun removeSourceObserver() {
        observedSource?.removeOnBackdropRecordedListener(sourceRecordedListener)
        observedSource = null
    }

    private fun addPreDrawObserver() {
        if (!observingPreDraw) {
            view.viewTreeObserver.addOnPreDrawListener(preDrawListener)
            observingPreDraw = true
        }
    }

    private fun removePreDrawObserver() {
        if (observingPreDraw) {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
            }
            observingPreDraw = false
        }
    }

    private data class SourceRecord(
        val viewWidth: Int = -1,
        val viewHeight: Int = -1,
        val sourceWidth: Int = -1,
        val sourceHeight: Int = -1,
        val sourceScrollX: Int = Int.MIN_VALUE,
        val sourceScrollY: Int = Int.MIN_VALUE,
        val sourceChildCount: Int = -1,
        val geometry: SourceGeometry = SourceGeometry(),
    )

    private data class SourceGeometry(
        val left: Float = Float.NaN,
        val top: Float = Float.NaN,
        val right: Float = Float.NaN,
        val bottom: Float = Float.NaN,
    )
}

open class AxBackdropBlurLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val renderer = AxBackdropBlurRenderer(this, attrs, defStyleAttr)

    var blurRadiusPx: Float
        get() = renderer.blurRadiusPx
        set(value) {
            renderer.blurRadiusPx = value
        }

    var cornerRadiusPx: Float
        get() = renderer.cornerRadiusPx
        set(value) {
            renderer.cornerRadiusPx = value
        }

    var backdropTintColor: Int
        get() = renderer.backdropTintColor
        set(value) {
            renderer.backdropTintColor = value
        }

    var rim: AxBlurRim
        get() = renderer.rim
        set(value) {
            renderer.rim = value
        }

    fun setRimEnabled(enabled: Boolean) {
        renderer.setRimEnabled(enabled)
    }

    var fallbackColor: Int
        get() = renderer.fallbackColor
        set(value) {
            renderer.fallbackColor = value
        }

    var sourceId: Int
        get() = renderer.sourceId
        set(value) {
            renderer.sourceId = value
        }

    var sourceView: View?
        get() = renderer.sourceView
        set(value) {
            renderer.sourceView = value
        }

    var invalidateOnPreDraw: Boolean
        get() = renderer.invalidateOnPreDraw
        set(value) {
            renderer.invalidateOnPreDraw = value
        }

    init {
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        renderer.onDetachedFromWindow()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        renderer.onVisibilityAggregated(isVisible)
    }

    override fun onDraw(canvas: Canvas) {
        renderer.draw(canvas)
    }

    fun setBlurRadiusDp(radius: Float) {
        renderer.setBlurRadiusDp(radius)
    }

    fun setPreferSourceBlur(prefer: Boolean) {
        renderer.setPreferSourceBlur(prefer)
    }

    fun setRequireSourceBlur(require: Boolean) {
        renderer.setRequireSourceBlur(require)
    }

    fun setForceSourceBlurUpdate(force: Boolean) {
        renderer.setForceSourceBlurUpdate(force)
    }

    fun setSourceBlurUpdateSuppressed(suppressed: Boolean) {
        renderer.setSourceBlurUpdateSuppressed(suppressed)
    }

    fun refreshSourceBlur() {
        renderer.refreshSourceBlur()
    }
}

class AxBackdropBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AxBackdropBlurLayout(context, attrs, defStyleAttr)
