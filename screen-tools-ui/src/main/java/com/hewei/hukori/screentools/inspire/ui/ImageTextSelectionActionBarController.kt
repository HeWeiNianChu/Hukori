package com.hewei.hukori.screentools.inspire.ui

import android.graphics.RectF
import android.view.LayoutInflater
import android.view.View
import android.view.View.GONE
import android.view.View.INVISIBLE
import android.view.View.VISIBLE
import android.view.View.MeasureSpec
import com.hewei.hukori.screentools.databinding.HukoriToolsBigbangFunctionItemBinding
import com.hewei.hukori.screentools.databinding.HukoriToolsInspireContentViewBinding
import com.hewei.hukori.screentools.inspire.InspireDisplayMode
import com.hewei.hukori.screentools.utils.UrlDetector
import kotlin.math.min

internal class ImageTextSelectionActionBarController(
    private val binding: HukoriToolsInspireContentViewBinding,
    private val actionProvider: () -> BigBangActionWrapper?,
) {
    private val Number.dp2px: Float get() = toFloat() * binding.root.resources.displayMetrics.density

    private val actionBarBinding: HukoriToolsBigbangFunctionItemBinding? =
        binding.imageSelectionActionBarContainer?.let { container ->
            HukoriToolsBigbangFunctionItemBinding.inflate(
                LayoutInflater.from(container.context),
                container,
                true,
            )
        }

    init {
        actionBarBinding?.let { setupActions(it) }
    }

    fun update(
        displayMode: InspireDisplayMode,
        selectedText: String,
        selectionBounds: RectF?,
        isInteracting: Boolean = false,
    ) {
        val actionBar = actionBarBinding ?: return
        val showActionBar = displayMode.isImageTextSelection && selectedText.isNotBlank() && !isInteracting
        actionBar.openUrl.visibility = if (UrlDetector.hasUrl(selectedText)) VISIBLE else GONE
        if (!showActionBar) {
            setVisibility(GONE)
            return
        }
        setVisibility(INVISIBLE)
        position(selectionBounds) {
            setVisibility(VISIBLE)
            actionProvider()?.handleSelected()
        }
    }

    fun hide() {
        setVisibility(GONE)
    }

    private fun setupActions(actionBar: HukoriToolsBigbangFunctionItemBinding) = with(actionBar) {
        root.elevation = 4f
        root.visibility = GONE
        edit.visibility = GONE
        share.setOnClickListener { actionProvider()?.handleShare() }
        pin.setOnClickListener { actionProvider()?.handlePin() }
        transition.setOnClickListener { actionProvider()?.handleTranslation() }
        copySelected.setOnClickListener { actionProvider()?.handleCopy(false) }
        copySelected.setOnLongClickListener {
            actionProvider()?.handleCopy(true)
            true
        }
        openUrl.setOnClickListener { actionProvider()?.handleBigBangUrlClick() }
        openUrl.setOnLongClickListener {
            actionProvider()?.handleBigBangUrlLongClick()
            true
        }
        sendToEVO.setOnClickListener { actionProvider()?.handleSendToEVO(false) }
        sendToEVO.setOnLongClickListener {
            actionProvider()?.handleSendToEVO(true)
            true
        }
    }

    private fun setVisibility(visibility: Int) {
        binding.imageSelectionActionBarContainer?.visibility = visibility
        actionBarBinding?.root?.visibility = visibility
    }

    private fun position(selectionBounds: RectF?, onPositioned: () -> Unit) {
        val container = binding.imageSelectionActionBarContainer ?: return
        val previewContainer = binding.screenshotPreviewContainer ?: return
        val bounds = selectionBounds ?: return
        val positionActionBar = {
            val margin = 8.dp2px
            val maxActionBarWidth = (previewContainer.width - margin * 2).coerceAtLeast(0f).toInt()
            container.measure(
                MeasureSpec.makeMeasureSpec(maxActionBarWidth, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(previewContainer.height, MeasureSpec.AT_MOST),
            )
            val actionBarWidth = min(container.measuredWidth.toFloat(), maxActionBarWidth.toFloat())
            val actionBarHeight = container.measuredHeight.toFloat()
            val desiredX = bounds.centerX() - actionBarWidth / 2f
            val aboveY = bounds.top - actionBarHeight - margin
            val belowY = bounds.bottom + margin
            val desiredY = if (aboveY >= margin) aboveY else belowY
            val maxX = (previewContainer.width - actionBarWidth - margin).coerceAtLeast(margin)
            val maxY = (previewContainer.height - actionBarHeight - margin).coerceAtLeast(margin)
            container.x = desiredX.coerceIn(margin, maxX)
            container.y = desiredY.coerceIn(margin, maxY)
            onPositioned()
        }
        if (previewContainer.width > 0 && previewContainer.height > 0) {
            positionActionBar()
        } else {
            container.post { positionActionBar() }
        }
    }
}
