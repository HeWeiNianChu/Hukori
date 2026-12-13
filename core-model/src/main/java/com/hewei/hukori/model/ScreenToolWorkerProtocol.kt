package com.hewei.hukori.model

/** Internal application-worker wire; no pixels or application objects in JSON. */
object ScreenToolWorkerProtocol {
    const val VERSION = 1
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_SCENE_BYTES = 32 * 1024 * 1024
    const val MAX_NODE_BYTES = 16 * 1024 * 1024
    const val MAX_SESSIONS = 4
    const val MAX_REQUESTS_PER_SESSION = 8
    const val MAX_TEXT_UNITS = 65_536
    fun windowTitle(sessionId: String): String = "Hukori/screen-tools/$sessionId"
    val modelOperations = setOf("ocr", "ocrBoxes", "ocrLine", "ocrWarm", "segment", "barcode")
    val operations = modelOperations + setOf("allocateImage", "allocateScene", "preferences", "setPreference", "engineSettings", "linkSettings", "pins", "pin", "addTextPin", "addImagePin", "pinTop", "pinReminder", "deletePin", "clearPins", "importImage", "exportImage", "loadImage", "rotateImage", "discardImage", "saveImage", "barcode", "copyText", "copyImage", "applications", "appIcon", "editIcon", "engineIcon", "persistIcon", "routeLink", "linkPreview", "linkHit", "notificationState", "notifyImage")
    fun validateId(value: String) = require(value.length in 1..128 && value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "-_" }) { "无效屏幕工具会话标识" }
    fun validatePayload(value: String) {
        require(value.length <= MAX_PAYLOAD_BYTES && value.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) { "屏幕工具请求超过预算" }
        DictionaryValues.checkJsonDepth(value,12)
    }
}
