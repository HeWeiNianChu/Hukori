package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HookOwner
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.proto.StoreProto as P

/** Bytes cross module generations without retaining old module-classloader objects. */
object PeerReloadState {
    private const val MAX_BYTES = 8 * 1024 * 1024
    fun encode(owners: List<HookOwner>, user: Int): ByteArray {
        val plan=P.HookPlan.newBuilder().setUserId(user).addAllOwners(owners.map {
            P.Owner.newBuilder().setId(it.id).setRevision(it.revision).setSpec(RuleCodec.hook(it.spec)).setProvider(it.provider).setCommandId(it.commandId).setSmsNormal(it.smsNormal).setSmsBlocked(it.smsBlocked).build()
        }).build()
        check(plan.serializedSize<=MAX_BYTES){"peer_reload_state_too_large"}
        return plan.toByteArray()
    }
    fun decode(bytes: ByteArray, packageName: String, processName: String, user: Int): List<HookOwner> {
        check(bytes.size<=MAX_BYTES){"peer_reload_state_too_large"}
        val plan=P.HookPlan.parseFrom(bytes)
        check(plan.userId==user&&plan.next.isEmpty()){"peer_reload_state_invalid"}
        val ids=HashSet<String>()
        return plan.ownersList.map {
            check(it.id.isNotBlank()&&ids.add(it.id)){"peer_reload_owner_invalid"}
            val spec=RuleCodec.hook(it.spec)
            check(spec.packageName==packageName&&spec.processName==processName){"peer_reload_scope_mismatch"}
            HookOwner(it.id,it.revision,spec,it.provider,it.commandId.ifEmpty{it.id},it.smsNormal,it.smsBlocked)
        }
    }
}
