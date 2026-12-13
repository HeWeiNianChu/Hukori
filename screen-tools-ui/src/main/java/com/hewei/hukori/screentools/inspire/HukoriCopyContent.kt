package com.hewei.hukori.screentools.inspire

import android.animation.ValueAnimator
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.updatePadding
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.databinding.HukoriToolsActivityInspireContentBinding
import com.hewei.hukori.screentools.inspire.ui.*
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import com.hewei.hukori.screentools.search.QuickSearchEnginePager
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.ui.HukoriToolPalette
import com.hewei.hukori.screentools.utils.HukoriPanelBlur
import com.hewei.hukori.screentools.utils.HukoriToolGlass
import kotlinx.coroutines.*
import org.json.JSONObject

/** GestureEVO content page and editing semantics, without an Activity or shared data holder. */
class HukoriCopyContent(private val host: HukoriCopyHost, image: ManagedBitmap?) : ContextWrapper(host.context), AutoCloseable {
    private val uiJob = SupervisorJob(host.scope.coroutineContext[Job])
    private val scope = CoroutineScope(host.scope.coroutineContext + uiJob)
    private val icons = com.hewei.hukori.screentools.search.HukoriToolIcons(host.worker, scope)
    private val binding = HukoriToolsActivityInspireContentBinding.inflate(LayoutInflater.from(this))
    private val inspireContentView = binding.participleView
    private val glass = HukoriToolGlass()
    private val blur = HukoriPanelBlur(host.windows, binding.root) { if (!closed) applyGlassStyle() }
    private var blurProgress = 0f
    private lateinit var tokenContentController: TokenContentController
    private val contentLoader = InspireContentLoader(this, host.worker, host.data) { host.preferences }
    private var screenshotBitmapHandle = image?.acquire()
    private var contentLoadJob: Job? = null
    private var actionJob: Job? = null
    private var animator: ValueAnimator? = null
    private var editSheet: AutoCloseable? = null
    private var closed = false
    private var cleaned = false
    private var strongCopyHandled = false
    private var revision = 0L
    val view: View get() = binding.root
    val isRetired: Boolean get() = closed && cleaned && uiJob.isCompleted
    fun whenJobsFinished(block: () -> Unit) { uiJob.invokeOnCompletion { block() } }
    private data class SelectedEditRange(val startIndex: Int, val endIndex: Int, val selectedText: String, val isWholeContent: Boolean)
    private data class SplitContentsResult(val contents: MutableList<String>, val selectedIndexes: Set<Int>, val changedContents: List<String>)

    private var started = false
    fun start() {
        check(!started && !closed); started = true
        inspireContentView.message = host::error
        inspireContentView.bindRuntime(scope, host::previewLink)
        tokenContentController = TokenContentController(this, scope, inspireContentView, contentLoader)
        inspireContentView.onTokenContentRequested = { mode ->
            if (mode == InspireTokenContentMode.OCR && inspireContentView.ocrRunning) host.error(getString(R.string.hukori_tools_inspire_recognizing))
            else tokenContentController.requestMode(mode)
        }
        inspireContentView.onRotateImageRequested = ::rotateScreenshot
        inspireContentView.setBigBangStatusListener(BigBangActionWrapper(
            onBigBangSendToEVO = { externalText("search", it) },
            onBigBangCopy = ::copyText,
            onBigBangShare = { externalText("shareText") },
            onBigBangURL = { externalText("link") },
            onBigBangURLLongClick = { externalText("link", true) },
            onBigBangPin = { pinText() },
            onBigBangTranslation = { externalText("translate") },
            onBigBangEdit = { _, _, _ -> showSelectedTextEditor() },
            onBigBangContentLongPress = { index, _ ->
                try { splitSegmentedSelectionOrItemToCharacters(index) } catch (error: Throwable) { host.error(error.message ?: "拆字失败") }
            },
            onParticipleURLClick = { externalText("link", all = true) },
            onParticipleURLLongClick = { externalText("link", true, all = true) },
            onParticipleReselectClick = host::reselect,
            onParticipleSaveImageClick = { saveImage(it) },
            onParticipleOpenImageClick = { openImage(it) },
            onParticipleEditRawTextClick = ::showSelectedTextEditor,
            onParticipleShareButtonClick = { shareImage(it) },
            onParticiplePinImageClick = { pinImage(true) },
            onParticiplePinImageLongPress = { pinImage(false) },
            onParticipleScanQR = ::scanQr,
        ))
        binding.root.setOnClickListener { finishByUser() }
        val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(view) { child, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            child.updatePadding(padding[0]+safe.left, padding[1]+safe.top, padding[2]+safe.right, padding[3]+safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
        binding.enginePager.setIconLoader(icons::bind, icons::release)
        refreshPreferences()
        loadContent()
        view.doOnPreDraw {
            if (!closed) animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 300L; interpolator = PathInterpolator(.05f,.7f,.1f,1f)
                addUpdateListener {
                    val progress = it.animatedValue as Float
                    blurProgress = progress
                    blur.progress(if (host.glassBlurEnabled) progress else 0f)
                    view.alpha = progress
                    view.translationY = (1-progress)*resources.getDimensionPixelSize(R.dimen.hukori_tools_slide_offset)
                }
                start()
            }
        }
    }

    fun refreshPreferences() {
        if (closed) return
        val prefs = host.preferences
        val engines = SearchEngine.toModelList(prefs.optString("search_engines", "[]"))
            ?: throw IllegalArgumentException("搜索引擎配置无效")
        require(engines.size <= 128)
        binding.enginePager.configure(QuickSearchEnginePager.Config(
            prefs.optInt("search_engine_row_count",1).coerceIn(1,5),
            prefs.optInt("search_engine_column_count",5).coerceIn(2,8),
            prefs.optBoolean("search_engine_show_label",true),
            prefs.optBoolean("search_engine_show_image_badge",true), false))
        binding.enginePager.setCallbacks({ launchEngine(it,false) }, { launchEngine(it,true) }, {})
        binding.enginePager.submitList(engines.filter { it.showInSearchEngineList })
        binding.bottomEngineCard.visibility = if (prefs.optBoolean("key_inspire_show_engine",false)) View.VISIBLE else View.GONE
        if (engines.isEmpty()) binding.bottomEngineCard.setOnClickListener { host.settings("engines") }
        else binding.bottomEngineCard.setOnClickListener(null)
        applyGlassStyle()
    }

    private fun applyGlassStyle() {
        val wantsGlass = host.glassBlurEnabled
        if (wantsGlass) blur.prepare()
        val background = wantsGlass && blur.available
        val cardGlass = wantsGlass && blur.available
        val region = glass.usesCardRegionBlur(background, cardGlass)
        binding.root.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        binding.root.forceHasOverlappingRendering(!region)
        val color = HukoriToolPalette(host.context).surfaceContainerColor
        listOf(inspireContentView, binding.bottomEngineCard).forEach { card ->
            glass.applyCardStyle(card, color, cardGlass, backgroundBlurEnabled = background, blurRegion = region)
            card.strokeWidth = 0
        }
        inspireContentView.applySelectedItemsBackgroundGlassStyle(cardGlass)
        blur.progress(if (wantsGlass) blurProgress else 0f)
    }

    private fun loadContent(displayMode: InspireDisplayMode? = null) {
        contentLoadJob?.cancel(); tokenContentController.reset()
        val stamp = ++revision
        val plan = contentLoader.buildLoadPlan(screenshotBitmapHandle).let { if (displayMode == null) it else it.copy(initialDisplayMode=displayMode) }
        inspireContentView.setInitialTokenMode(plan.initialTokenMode)
        inspireContentView.setRequestableTokenModes(plan.requestableTokenModes)
        screenshotBitmapHandle?.let { inspireContentView.setScreenShot(it) }
        inspireContentView.setDisplayMode(plan.initialDisplayMode)
        if (!plan.initialTokenMode.isOCR) tokenContentController.requestMode(plan.initialTokenMode)
        val held = screenshotBitmapHandle?.acquire() ?: return
        inspireContentView.ocrRunning = true
        contentLoadJob = scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                val result = contentLoader.buildOcrResult(held)
                if (!closed && revision==stamp) tokenContentController.applyOcrResult(result,plan)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) {
                if (!closed && revision==stamp) {
                    host.error(error.message ?: getString(R.string.hukori_tools_screen_ocr_failed))
                    inspireContentView.setRequestableTokenModes(plan.requestableTokenModes - InspireTokenContentMode.OCR)
                    if (inspireContentView.getCurrentMode().isOCR && plan.hasAccessibilityContent)
                        tokenContentController.requestMode(InspireTokenContentMode.ACCESSIBILITY)
                }
            } finally { held.close(); if (revision==stamp) inspireContentView.ocrRunning=false }
        }
    }

    private fun action(block: suspend () -> Unit) {
        if (closed || actionJob?.isActive == true) return
        actionJob = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed) host.error(error.message ?: "工具操作失败") }
        }
    }
    private fun text(all: Boolean=false): String = if (all) inspireContentView.getCurrentContent()?.joinToString("").orEmpty()
        else inspireContentView.getSelectedTextNotEmpty()
    private fun copyText(keepOpen: Boolean) {
        val value=text()
        action {
            val result=host.worker.call("copyText", JSONObject().put("text",value)).put("operation","copyText")
            strongCopyHandled=true
            if (keepOpen) inspireContentView.clearSelectedText() else host.finished(result)
        }
    }
    private fun externalText(kind: String, force: Boolean=false, all: Boolean=false) {
        val value=text(all)
        action {
            if (host.launch(kind,value,forceChooser=force))
                host.finished(JSONObject().put("operation",kind).put("text",value).put("launchAccepted",true))
        }
    }
    private fun finishByUser() = action {
        if (!strongCopyHandled && host.preferences.optBoolean("key_inspire_strong_copy",false) && text().isNotEmpty()) {
            val result=host.worker.call("copyText",JSONObject().put("text",text()))
            strongCopyHandled=true; host.finished(result.put("operation","strongCopy"))
        } else host.finished(JSONObject().put("operation","close"))
    }
    private fun withImage(block: suspend (ManagedBitmap) -> Unit) {
        if (closed || actionJob?.isActive == true) return
        val held=inspireContentView.acquireImageHandle() ?: return
        actionJob=scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try { block(held) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed) host.error(error.message ?: "图片操作失败") }
            finally { held.close() }
        }
    }
    private suspend fun autoPin(image: ManagedBitmap) {
        if (host.preferences.optBoolean("key_pin_pool_save_screen_content_images",false))
            host.worker.sendImage("addImagePin",image,JSONObject().put("category","screen_content"))
    }
    private fun saveImage(temporary: Boolean) = withImage { image ->
        val result=host.worker.sendImage("saveImage",image,JSONObject().put("deleteAfterMinutes",if(temporary) 5 else 0))
        autoPin(image); host.finished(result.put("operation","saveImage"))
    }
    private fun openImage(copy: Boolean) = withImage { image ->
        when {
            copy -> { val result=host.worker.sendImage("copyImage",image); autoPin(image); host.finished(result.put("operation","copyImage")) }
            host.preferences.optString("key_image_app").isEmpty() -> host.editImage(image)
            else -> {
                val result=host.worker.sendImage("exportImage",image)
                if(host.launch("openImage",image=result)) host.finished(result.put("operation","openImage").put("launchAccepted",true))
            }
        }
    }
    private fun shareImage(force: Boolean) = withImage { image ->
        val result=host.worker.sendImage("exportImage",image)
        if(host.launch("shareImage",image=result,forceChooser=force)) host.finished(result.put("operation","shareImage").put("launchAccepted",true))
    }
    private fun pinImage(onScreen: Boolean) = withImage { image ->
        val pin=host.worker.sendImage("addImagePin",image)
        host.finished(host.pin(pin,onScreen).put("operation",if(onScreen) "pinImage" else "pinPool"))
    }
    private fun pinText() {
        val value=text()
        action {
            val pin=host.worker.call("addTextPin",JSONObject().put("text",value))
            host.pin(pin,true); inspireContentView.clearSelectedText()
        }
    }
    private fun scanQr() = withImage { image ->
        val result=host.worker.sendImage("barcode",image)
        if (!result.getBoolean("found")) host.error("没有识别到二维码或条码")
        else result.getJSONArray("tokens").let { values -> tokenContentController.setCustomContent(List(values.length()){values.getString(it)}) }
    }
    private fun launchEngine(engine: SearchEngine, force: Boolean) {
        val query=text()
        action {
            val image=if(engine.supportsImageShare()) inspireContentView.acquireImageHandle() else null
            val result=try { image?.let { host.worker.sendImage("exportImage",it) } } finally { image?.close() }
            if(host.launch("engine",query,result,force,engine)) host.finished(JSONObject().put("operation","search").put("text",query).put("launchAccepted",true))
        }
    }
    private fun rotateScreenshot(degrees: Int) = withImage { current ->
        contentLoadJob?.cancel()
        tokenContentController.cancel()
        val stamp = ++revision
        val rotated=host.worker.rotate(current,degrees)
        try {
            currentCoroutineContext().ensureActive()
            if (!closed && revision == stamp) {
                val old=screenshotBitmapHandle
                screenshotBitmapHandle=rotated.acquire()
                inspireContentView.setScreenShot(rotated)
                old?.close()
                host.data.allowedTextBoxes=null
                tokenContentController.clearOcrData()
                inspireContentView.clearSelectedText()
                loadContent(inspireContentView.getCurrentDisplayMode())
            }
        } finally { rotated.close() }
    }
    private fun showSelectedTextEditor() {
        if (closed || actionJob?.isActive==true) return
        val mode=inspireContentView.getCurrentMode()
        val contents=inspireContentView.getCurrentContent().orEmpty()
        val selection=getSelectedEditRange(contents)
        if(selection==null) { host.error(getString(R.string.hukori_tools_inspire_edit_selected_text_contiguous_only)); return }
        val stamp=revision
        editSheet?.close()
        editSheet=showInspireEditBottomSheet(this,host.overlays,
            getString(R.string.hukori_tools_inspire_edit_selected_text_title),getString(R.string.hukori_tools_inspire_edit_selected_text_hint),
            getString(if(selection.isWholeContent) R.string.hukori_tools_inspire_edit_scope_all else R.string.hukori_tools_inspire_edit_scope_selected),
            selection.selectedText) { edited ->
            if(!closed && revision==stamp) action { tokenContentController.applyEditedText(mode,buildEditedText(contents,selection,edited)) }
        }
    }
    private fun getSelectedEditRange(contents: List<String>): SelectedEditRange? {
        val selectedIndexes = inspireContentView.getSelectedContentIndexes()
        if (selectedIndexes.isEmpty()) {
            return SelectedEditRange(
                startIndex = 0,
                endIndex = contents.lastIndex,
                selectedText = contents.joinToString(""),
                isWholeContent = true,
            )
        }

        val startIndex: Int = selectedIndexes.min()
        val endIndex: Int = selectedIndexes.max()
        val selectedIndexSet = selectedIndexes.toHashSet()
        for (index in startIndex..endIndex) {
            if (selectedIndexSet.contains(index)) continue
            val content = contents.getOrNull(index) ?: return null
            if (!isHiddenContentToken(content)) {
                return null
            }
        }

        val selectedText = contents.subList(startIndex, endIndex + 1).joinToString("")
        return SelectedEditRange(startIndex, endIndex, selectedText, isWholeContent = false)
    }

    private fun buildEditedText(
        contents: List<String>,
        selectionRange: SelectedEditRange,
        editedSelectionText: String,
    ): String {
        return buildString {
            append(contents.take(selectionRange.startIndex).joinToString(""))
            append(editedSelectionText)
            append(contents.drop(selectionRange.endIndex + 1).joinToString(""))
        }
    }

    private fun isHiddenContentToken(content: String): Boolean {
        return content == BigBangView.ENTER_SYMBOL || content.contains(BigBangView.ENTER)
    }

    private fun splitSegmentedSelectionOrItemToCharacters(targetContentIndex: Int) {
        val selectedIndexes = inspireContentView.getSelectedContentIndexes()
        val selectedIndexSet = if (selectedIndexes.isNotEmpty()) {
            selectedIndexes.toSet()
        } else {
            setOf(targetContentIndex)
        }
        val currentMode = inspireContentView.getCurrentMode()
        val splitResult = splitContentsIntoCharacters(
            contents = tokenContentController.getContentsForMode(currentMode),
            targetIndex = targetContentIndex,
            selectedIndexes = selectedIndexSet,
        )
        tokenContentController.replaceModeContent(
            mode = currentMode,
            contents = splitResult.contents,
            selectedIndexes = splitResult.selectedIndexes,
            preserveScroll = true,
            changedIndex = targetContentIndex,
            changedContents = splitResult.changedContents,
        )
    }

    private fun splitContentsIntoCharacters(
        contents: List<String>,
        targetIndex: Int,
        selectedIndexes: Set<Int>,
    ): SplitContentsResult {
        val updatedContents = mutableListOf<String>()
        val updatedSelectedIndexes = mutableSetOf<Int>()
        val changedContents = mutableListOf<String>()
        contents.forEachIndexed { index, content ->
            if (index != targetIndex || isHiddenContentToken(content) || content.length <= 1) {
                if (selectedIndexes.contains(index)) {
                    updatedSelectedIndexes.add(updatedContents.size)
                }
                updatedContents.add(content)
            } else {
                HukoriTextCharacters.split(content).forEach { char ->
                    if (selectedIndexes.contains(index)) {
                        updatedSelectedIndexes.add(updatedContents.size)
                    }
                    val charContent = char.toString()
                    updatedContents.add(charContent)
                    changedContents.add(charContent)
                }
            }
        }
        return SplitContentsResult(
            contents = updatedContents,
            selectedIndexes = updatedSelectedIndexes,
            changedContents = changedContents.ifEmpty { listOfNotNull(contents.getOrNull(targetIndex)) },
        )
    }


    override fun close() {
        closed=true; revision++; uiJob.cancel()
        val cleanup=HukoriCleanup()
        cleanup.attempt { icons.close() }
        cleanup.attempt { blur.close() }
        cleanup.attempt { glass.close() }
        cleanup.attempt { if (::tokenContentController.isInitialized) tokenContentController.close() }
        cleanup.attempt { editSheet?.close(); editSheet=null }
        cleanup.attempt { animator?.removeAllListeners(); animator?.cancel(); animator=null }
        cleanup.attempt { inspireContentView.close() }
        cleanup.attempt { screenshotBitmapHandle?.close(); screenshotBitmapHandle=null }
        cleanup.attempt { ViewCompat.setOnApplyWindowInsetsListener(view,null) }
        cleanup.finish()
        cleaned=true
    }
}
