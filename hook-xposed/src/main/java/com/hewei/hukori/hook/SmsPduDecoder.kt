package com.hewei.hukori.hook

import android.telephony.SmsMessage
import com.hewei.hukori.runtime.SmsParts

/** Android decodes GSM/CDMA explicitly; concat validation keeps malformed/partial text out. */
internal class SmsPduDecoder(loader: ClassLoader) {
    private val wrapped = SmsMessage::class.java.getDeclaredField("mWrappedSmsMessage").apply { isAccessible = true }
    private val base = Class.forName("com.android.internal.telephony.SmsMessageBase", false, loader)
    private val headerMethod = base.getDeclaredMethod("getUserDataHeader").apply { isAccessible = true }
    private val headerType = Class.forName("com.android.internal.telephony.SmsHeader", false, loader)
    private val concatField = headerType.getDeclaredField("concatRef").apply { isAccessible = true }
    private val portsField = headerType.getDeclaredField("portAddrs").apply { isAccessible = true }
    private val concatType = Class.forName("com.android.internal.telephony.SmsHeader\$ConcatRef", false, loader)
    private val reference = concatType.getDeclaredField("refNumber").apply { isAccessible = true }
    private val count = concatType.getDeclaredField("msgCount").apply { isAccessible = true }
    private val sequence = concatType.getDeclaredField("seqNumber").apply { isAccessible = true }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private val eightBits = concatType.getDeclaredField("isEightBits").apply { isAccessible = true }
    fun decode(pdus: List<ByteArray>, format: String, legacyParts: Int? = null): SmsParts.Message {
        require(format in setOf("3gpp", "3gpp2")) { "sms_format_unknown" }
        val parts = pdus.map { pdu ->
            val message = SmsMessage.createFromPdu(pdu, format) ?: error("sms_pdu_decode_failed")
            val header = headerMethod.invoke(wrapped.get(message))
            val concat = header?.let(concatField::get)
            SmsParts.Part(message.originatingAddress, message.messageBody, message.timestampMillis.takeIf { it >= 0 },
                concat?.let { SmsParts.Concat(reference.getInt(it), count.getInt(it), sequence.getInt(it), eightBits.getBoolean(it)) },
                header?.let(portsField::get) != null)
        }
        return if (legacyParts == null) SmsParts.assemble(parts) else SmsParts.assembleLegacyRows(parts, legacyParts)
    }
}
