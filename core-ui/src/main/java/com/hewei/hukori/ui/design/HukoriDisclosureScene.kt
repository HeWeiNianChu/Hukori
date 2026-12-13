package com.hewei.hukori.ui.design

/** Choose by purpose, never by measured height, text length or the current font scale. */
enum class HukoriDisclosureScene(internal val motion: HukoriMotionScene) {
    /** Short read-only help uses native CapturedAnimatedVisibility defaults. */
    InlineHelp(HukoriMotionScene.Field),
    DependentField(HukoriMotionScene.Field),
    FormSection(HukoriMotionScene.Section),
    CommandDescription(HukoriMotionScene.Section),
    CatalogGroup(HukoriMotionScene.Section),
    /** Automatically visible validation; never hidden behind a help toggle. */
    ValidationMessage(HukoriMotionScene.Field),
}
