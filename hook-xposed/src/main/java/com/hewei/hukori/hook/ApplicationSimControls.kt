package com.hewei.hukori.hook

import android.content.Context
import android.telephony.SubscriptionInfo
import android.telephony.TelephonyManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

/** Includes inactive subscriptions, but never infers a subscription ID from a slot number. */
internal class ApplicationSimControls(private val context: Context, private val access: SystemControlAccess, private val user: Int) : InteractionAction() {
    private var owned: SystemControlAccess.Service? = null
    private val subscription by lazy { access.service("isub", "com.android.internal.telephony.ISub").also { owned = it } }
    private val target by lazy { HukoriCallTarget(subscription.api, subscription.type) }
    private val all by lazy { target.optional("getAllSubInfoList", List::class.java, String::class.java, String::class.java)
        ?: target.required("getAllSubInfoList", List::class.java, String::class.java) }
    private val set by lazy { applicationSimMutation(target) }
    private val enabled by lazy { ApplicationMembers.method(SubscriptionInfo::class.java, "areUiccApplicationsEnabled", java.lang.Boolean.TYPE) }
    private val manager by lazy { requireNotNull(context.getSystemService(TelephonyManager::class.java)) { "电话服务未就绪" } }
    private val slotType by lazy { access.type("android.telephony.UiccSlotInfo") }
    private val slots by lazy { HukoriCallTarget(manager, TelephonyManager::class.java).required("getUiccSlotsInfo", java.lang.reflect.Array.newInstance(slotType, 0).javaClass) }
    private val present by lazy { ApplicationMembers.method(slotType, "getCardStateInfo", Integer.TYPE) }
    private val ports by lazy { try { ApplicationMembers.method(slotType, "getPorts", Collection::class.java) } catch(_: NoSuchMethodException) { null } }
    private val portIcc by lazy { ApplicationMembers.method(access.type("android.telephony.UiccPortInfo"), "getIccId", String::class.java) }
    private val cardId by lazy { ApplicationMembers.method(slotType, "getCardId", String::class.java) }
    private val euicc by lazy { ApplicationMembers.method(slotType, "getIsEuicc", java.lang.Boolean.TYPE) }
    private data class Card(val sub: Int, val icc: String, val physical: Int, val enabled: Boolean)
    override val valid get() = owned?.valid != false
    private fun normalized(value: String?) = value.orEmpty().trim().trimEnd('F', 'f').uppercase()
    private fun read(): List<Card> {
        val call = all
        val records = (if(call.type().parameterCount() == 2) call.invokeWithArguments(context.hukoriOpPackageName, null)
            else call.invokeWithArguments(context.hukoriOpPackageName)) as? List<*> ?: throw CapabilityUnavailable("订阅列表不可用")
        if(records.size > 512) throw CapabilityUnavailable("订阅记录超过预算")
        val physical = slots.invokeWithArguments() as? Array<*> ?: throw CapabilityUnavailable("物理卡槽状态不可用")
        if(physical.size > 16) throw CapabilityUnavailable("卡槽数量超过预算")
        val identities = LinkedHashMap<String, Int>()
        physical.forEachIndexed { index, slot -> if(slot != null && ApplicationMembers.call(present, slot) == 2) {
            val portCall = ports
            val physicalIcc = if(ApplicationMembers.call(euicc, slot) == false) normalized(ApplicationMembers.call(cardId, slot) as? String) else ""
            val ids = if(portCall != null) {
                val values = ApplicationMembers.call(portCall, slot) as? Collection<*> ?: throw CapabilityUnavailable("SIM 端口身份不可用")
                check(values.size <= 16)
                values.map { normalized(ApplicationMembers.call(portIcc, requireNotNull(it)) as? String) }
            } else emptyList()
            // Inactive ports expose no ICCID; a physical card's cardId remains its ICCID.
            (ids + physicalIcc).filter(String::isNotBlank).distinct().forEach { id ->
                if(identities.put(id, index) != null) throw CapabilityUnavailable("SIM 身份在多个端口重复，无法确定目标")
            }
        } }
        return records.mapNotNull {
            val info = it as? SubscriptionInfo ?: throw CapabilityUnavailable("订阅记录类型不匹配")
            val identity = normalized(info.iccId)
            val slot = identities[identity] ?: return@mapNotNull null
            if(info.subscriptionId < 0) throw CapabilityUnavailable("订阅 ID 无效")
            Card(info.subscriptionId, identity, slot, ApplicationMembers.call(enabled, info) as Boolean)
        }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val call = set; enabled; slots; present; ports
        val selectBySlot = plan.text("selector") == "SLOT"; val targetId = plan.int("target")
        fun select(values: List<Card>): Card = values.filter { if(selectBySlot) it.physical == targetId else it.sub == targetId }.singleOrNull()
            ?: throw CapabilityUnavailable("没有唯一匹配的在机 SIM 身份；多端口卡请指定订阅 ID")
        val before = select(read())
        val desired = plan.target { before.enabled }
        if(before.enabled == desired) return applicationServiceBatch(user, listOf(before.sub.toString()), token) { _, _ ->
            mapOf("status" to "NO_OP", "subscriptionId" to before.sub, "slot" to before.physical, "enabled" to desired)
        }
        // One final identity check before submission, not a state-wait or retry loop.
        val current = select(read())
        if(current.sub != before.sub || current.icc != before.icc || current.physical != before.physical || current.enabled != before.enabled)
            throw CapabilityUnavailable("SIM 身份或状态在准备期间发生变化，未提交操作")
        token.check()
        return applicationServiceBatch(user, listOf(before.sub.toString()), token) { _, submitted ->
            submitted(); val result = call.invokeWithArguments(desired, before.sub)
            mapOf("status" to if(result is Int && result <= 0) "REJECTED" else "SUBMITTED", "subscriptionId" to before.sub, "slot" to before.physical, "enabled" to desired)
        }
    }
    override fun close() { owned?.close(); owned = null }
}

internal fun applicationSimMutation(target: HukoriCallTarget): java.lang.invoke.MethodHandle =
    target.optional("setUiccApplicationsEnabled", Void.TYPE, java.lang.Boolean.TYPE, Integer.TYPE)
        ?: target.required("setUiccApplicationsEnabled", Integer.TYPE, java.lang.Boolean.TYPE, Integer.TYPE)
