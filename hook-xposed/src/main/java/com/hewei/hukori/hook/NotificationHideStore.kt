package com.hewei.hukori.hook

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.NotificationHidePersistence
import com.hewei.hukori.store.UserStores
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.builtins.ListSerializer

internal class NotificationHideStore(private val users: UserStores) : NotificationHidePersistence {
    private val serializer = ListSerializer(NotificationHideRule.serializer())
    private val domain = "notification-hiding-v1"
    override fun load(user: Int): List<NotificationHideRule> = users.withUser(user) {
        val rows = users.get(user).store.entries(domain, "", 2)
        require(rows.size <= 1 && rows.all { it.key == "rules" }) { "隐藏规则存储结构无效" }
        rows.singleOrNull()?.value?.toStringUtf8()?.let {
            require(it.length <= 1048576); Wire.json.decodeFromString(serializer, it)
        }.orEmpty()
    }
    override fun replace(user: Int, rules: List<NotificationHideRule>) = users.withUser(user) {
        val opened = users.get(user); check(!opened.readOnly) { "系统存储当前只读" }
        val payload = Wire.json.encodeToString(serializer, rules)
        require(payload.toByteArray().size <= 1048576)
        val entry = P.Entry.newBuilder().setDomain(domain).setKey("rules").setSecret(true).setValue(ByteString.copyFromUtf8(payload))
        check(opened.store.commit(P.Mutation.newBuilder().addPuts(entry).build()).durable) { "隐藏规则未持久写入" }
    }
}
