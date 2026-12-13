package com.hewei.hukori.runtime

import com.hewei.hukori.model.TelephonyTriggers

/** Complete system-assembled text SMS, validated before publishing any body. */
object SmsParts {
    data class Concat(val reference: Int, val count: Int, val sequence: Int, val eightBits: Boolean)
    data class Part(val sender: String?, val body: String?, val sentAt: Long?, val concat: Concat? = null, val dataPort: Boolean = false)
    data class Message(val sender: String?, val body: String, val sentAt: Long?, val count: Int)
    /** Legacy raw-table assembly overwrites an earlier row with the same segment index. */
    fun assembleLegacyRows(parts: List<Part>, expectedParts: Int): Message {
        require(expectedParts in 1..TelephonyTriggers.MAX_PARTS && parts.size in expectedParts..1024) { "sms_legacy_parts_budget" }
        if (expectedParts == 1) return assemble(parts)
        val selected = arrayOfNulls<Part>(expectedParts)
        parts.forEach { part ->
            val concat = requireNotNull(part.concat) { "sms_missing_concat_header" }
            require(concat.count == expectedParts && concat.sequence in 1..expectedParts) { "sms_concat_mismatch" }
            selected[concat.sequence - 1] = part
        }
        require(selected.none { it == null }) { "sms_not_complete_text" }
        return assemble(selected.map { requireNotNull(it) })
    }
    fun assemble(parts: List<Part>): Message {
        require(parts.size in 1..TelephonyTriggers.MAX_PARTS && parts.none { it.body == null || it.dataPort }) { "sms_not_complete_text" }
        val concat = parts.first().concat
        val ordered = if (concat == null) {
            require(parts.size == 1) { "sms_missing_concat_header" }; parts
        } else {
            require(concat.count == parts.size && parts.all { part -> part.concat?.let {
                it.reference == concat.reference && it.count == concat.count && it.eightBits == concat.eightBits && it.sequence in 1..parts.size
            } == true }) { "sms_concat_mismatch" }
            require(parts.map { it.concat!!.sequence }.toSet().size == parts.size) { "sms_duplicate_segment" }
            parts.sortedBy { it.concat!!.sequence }
        }
        val sender = ordered.first().sender
        require(ordered.all { it.sender == sender }) { "sms_sender_mismatch" }
        require(ordered.sumOf { it.body!!.length.toLong() } <= TelephonyTriggers.MAX_SMS_BYTES) { "sms_text_budget" }
        return Message(sender, buildString { ordered.forEach { append(it.body) } }, ordered.first().sentAt, parts.size)
    }
    fun copy(pdus: Array<*>): List<ByteArray> {
        require(pdus.size in 1..TelephonyTriggers.MAX_PARTS) { "sms_parts_budget" }
        var bytes = 0
        return pdus.map { value ->
            val part = value as? ByteArray ?: error("sms_missing_pdu")
            require(part.isNotEmpty() && part.size <= TelephonyTriggers.MAX_SMS_BYTES - bytes) { "sms_raw_budget" }
            bytes += part.size; part.copyOf()
        }
    }
}
