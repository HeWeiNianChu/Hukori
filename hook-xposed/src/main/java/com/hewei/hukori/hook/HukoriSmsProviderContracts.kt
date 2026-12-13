package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodNotFoundException
import com.hewei.hukori.discovery.SystemDexMatch
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.io.File

/** Static provider inspection only: none of these provider classes are loaded or invoked. */
internal object HukoriSmsProviderContracts {
    enum class Profile(val subscriptionColumn: String) { PLATFORM("sub_id"), NORMALIZED_SIM("sim_id") }
    const val PROVIDER = "com.android.providers.telephony.SmsProvider"
    private const val provider = PROVIDER
    private const val helper = "com.android.providers.telephony.MmsSmsUtils"
    private val wrap = SystemMethodDescriptor(helper, "wrapSubId", listOf("java.lang.String[]"), "java.lang.String[]")
    private val insert = SystemMethodDescriptor(provider, "insertInner",
        listOf("android.net.Uri", "android.content.ContentValues", "java.lang.String"), "android.net.Uri")
    val queries = listOf(
        SystemMethodQuery("sms/normalized-projection/1", helper, wrap.name, wrap.result, listOf(wrap.parameters),
            strings = listOf("sub_id", "sim_id AS sub_id")),
        SystemMethodQuery("sms/normalized-query/1", provider, "query", "android.database.Cursor",
            listOf(listOf("android.net.Uri", "java.lang.String[]", "java.lang.String", "java.lang.String[]", "java.lang.String")),
            invokes = listOf(wrap)),
        // HyperOS17 adds the caller UID captured by insert before clearing Binder identity.
        // This is inspected only; Hukori never invokes a provider insert method.
        SystemMethodQuery("sms/normalized-insert/2", provider, insert.name, insert.result,
            listOf(insert.parameters, insert.parameters + "int"),
            strings = listOf("sub_id", "sim_id", "sms"), invokes = listOf(
                SystemMethodDescriptor("android.content.ContentValues", "getAsInteger", listOf("java.lang.String"), "java.lang.Integer"),
                SystemMethodDescriptor("android.content.ContentValues", "put", listOf("java.lang.String", "java.lang.Integer"), "void"))),
    )
    data class Prepared(val profile: Profile, val limitInSort: Boolean) {
        fun sortOrder(limit: Int): String {
            require(limit in 1..1000)
            return "date DESC, _id DESC" + if(limitInSort) " LIMIT ${limit+1}" else ""
        }
    }
    private const val checker = "com.android.providers.telephony.MmsSmsSqlQueryChecker"
    val limitQueries = listOf(
        SystemMethodQuery("sms/legacy-sort-limit/query/1", provider, "query", "android.database.Cursor",
            listOf(listOf("android.net.Uri", "java.lang.String[]", "java.lang.String", "java.lang.String[]", "java.lang.String")),
            invokes = listOf(wrap,
                SystemMethodDescriptor("android.database.sqlite.SQLiteQueryBuilder", "query",
                    listOf("android.database.sqlite.SQLiteDatabase", "java.lang.String[]", "java.lang.String", "java.lang.String[]",
                        "java.lang.String", "java.lang.String", "java.lang.String"), "android.database.Cursor"),
                SystemMethodDescriptor(checker, "checkQueryParametersForSubqueries",
                    listOf("java.lang.String[]", "java.lang.String", "java.lang.String"), "void"))),
        // MIUI uses checkToken; the retained HyperOS17 body renamed it to
        // checkTokenForSelect. Both reject SELECT only. Keep full source uniqueness
        // and validate the matched name below, including when the resolver is cached.
        SystemMethodQuery("sms/legacy-sort-limit/guard/2", checker, "checkToken", "void", listOf(listOf("java.lang.String")),
            strings = listOf("select", "SELECT token not allowed in query"), namePrefix = true),
    )
    fun selectPrepared(results: Map<SystemMethodQuery, Result<SystemDexMatch>>, declaredProvider: String): Prepared {
        val profile = select(results, declaredProvider)
        limitQueries.forEach { query -> results.getValue(query).exceptionOrNull()?.let { failure ->
            if(failure !is SystemMethodNotFoundException) throw failure
        } }
        val guard = results.getValue(limitQueries.last()).getOrNull()?.descriptor?.name
        return Prepared(profile, profile == Profile.NORMALIZED_SIM &&
            limitQueries.all { results.getValue(it).isSuccess } && guard in setOf("checkToken", "checkTokenForSelect"))
    }
    fun inspectPrepared(resolver: SystemDexResolver, files: List<File>, identity: String, declaredProvider: String): Prepared =
        selectPrepared(resolver.locateAll(queries + limitQueries, files, identity), declaredProvider)

    fun select(results: Map<SystemMethodQuery, Result<SystemDexMatch>>, declaredProvider: String): Profile {
        val values = queries.map { results.getValue(it) }
        values.forEach { result -> result.exceptionOrNull()?.let { failure ->
            // Only a proved zero match means absence. Parse/I/O/ambiguity failures must survive.
            if(failure !is SystemMethodNotFoundException) throw failure
        } }
        if(values.all { it.isSuccess }) {
            if(declaredProvider != PROVIDER) throw CapabilityUnavailable("短信订阅字段实现与实际 Provider 入口不一致")
            return Profile.NORMALIZED_SIM
        }
        if(values.all { it.isFailure }) return Profile.PLATFORM
        throw CapabilityUnavailable("短信 Provider 订阅字段契约不完整，不能确定 SIM 筛选")
    }
    fun inspect(resolver: SystemDexResolver, files: List<File>, identity: String, declaredProvider: String): Profile =
        select(resolver.locateAll(queries, files, identity), declaredProvider)
}
