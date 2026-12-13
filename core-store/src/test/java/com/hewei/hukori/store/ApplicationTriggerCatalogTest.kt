package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class ApplicationTriggerCatalogTest {
    @Test fun originalNamesFindMergedProvidersAndDefinitionsSurviveStorage() {
        val store=IndexedRuleStore(MemoryKv())
        val queries=mapOf("Activity启动" to ApplicationTriggers.ACTIVITY,"Acivity销毁" to ApplicationTriggers.ACTIVITY,
            "应用进入前台" to ApplicationTriggers.VISIBILITY,"进程停止" to ApplicationTriggers.PROCESS,"有新通知" to ApplicationTriggers.NOTIFICATION,
            "任务被移除" to ApplicationTriggers.TASK,"应用卸载" to ApplicationTriggers.PACKAGE,"应用冷启动" to ApplicationTriggers.RUNNING,
            "应用获取音频焦点" to ApplicationTriggers.AUDIO_FOCUS,"停止播放" to ApplicationTriggers.PLAYBACK,"应用失去窗口焦点" to ApplicationTriggers.WINDOW_FOCUS)
        queries.forEach {(word,provider)->assertTrue(word,CapabilityCatalog.query(store,CapabilityQuery(kind=CapabilityKind.TRIGGER,text=word)).items.any {it.provider==provider})}
        ApplicationTriggers.definitions.forEach {d->
            val rule=RuleDefinition(id=d.id,hook=null,automatic=true,triggers=listOf(TriggerInstance(component=CapabilityRef(d.id,d.version))))
            store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
            val restored=RuleCodec.decode(requireNotNull(store.rule(rule.id)))
            assertEquals(d.trigger,CapabilityRules.resolve(restored){CapabilityCatalog.definition(store,it)}.triggerInstances().single().spec)
        }
    }
}
