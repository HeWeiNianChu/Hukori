package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.system.Os
import com.hewei.hukori.model.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator

/** Actual Android file/SQLite operations in this test UID. No runtime connection or input. */
object GestureStorageDeviceChecks {
    fun run(runner: Instrumentation) {
        val context = runner.targetContext
        check(context.packageName == GestureUiInstrumentation.PACKAGE)
        check(android.os.Build.MODEL == "GM1910" && android.os.Build.DEVICE == "guacamoleb")
        val directory = File(context.getExternalFilesDir(null), "gesture-ui-storage-${System.currentTimeMillis()}").apply { check(mkdirs()) }
        val owned = File(context.cacheDir, "hukori-gesture-storage-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val checks = JSONArray()
        var failure: Throwable? = null
        try {
            val source = File(owned, "source.hkg")
            val geometry = GestureGeometry(100, 200, 0)
            val down = GestureMotion(0, 0, listOf(GesturePointer(0, 1)),
                listOf(GestureSample(0, listOf(GestureCoords(10f, 20f)))))
            GestureCodec.Writer(source.outputStream()).use { writer ->
                writer.append(GesturePacket.Geometry(geometry))
                writer.append(GesturePacket.Motion(down))
                writer.append(GesturePacket.Motion(down.copy(action = 1,
                    samples = listOf(GestureSample(20, listOf(GestureCoords(30f, 40f)))))))
                writer.append(GesturePacket.End("STOPPED", false))
            }
            val metadata = GestureStore.describe(source, "自有存储验收")
            val bytes = source.readBytes()
            val rule = RuleDefinition(id = "gesture-storage-${UUID.randomUUID()}", enabled = false, hook = null,
                automatic = false, actions = listOf(ScriptNode(provider = GestureCapabilities.PLAY,
                    configuration = mapOf("gestureId" to JsonPrimitive(metadata.id)))))
            val archive = File(owned, "shared.hukori")
            val command = Wire.json.decodeFromString<CommandShare>(CommandTransfer.export(listOf(rule)))
            archive.outputStream().use { GesturePackage.write(it, command, listOf(GestureResource(metadata, source))) }
            val imported = File(owned, "imports")
            val preview = archive.inputStream().use { GesturePackage.read(it, imported) }
            try {
                check(preview.canImport && preview.gestures.single().metadata == metadata)
                check(preview.gestures.single().file.readBytes().contentEquals(bytes))
                val materialized = CommandTransfer.materialize(preview)
                check(materialized.rules.single().id != rule.id)
                check(GestureReferences.collect(materialized.rules, materialized.components) {
                    error("Unexpected component reference")
                }.ids == setOf(metadata.id))
            } finally { GesturePackage.discard(preview) }
            check(imported.listFiles()!!.isEmpty())
            checks.put(JSONObject().put("id", "android-share-materialize-discard").put("status", "passed"))
            // Ephemeral key belongs only to these fixtures; never touch the system store's key alias.
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val codec = SecretCodec { key }
            for (engine in listOf("sqlite", StoreFactory.DEFAULT)) {
                val storeDir = File(owned, "$engine-store")
                val backup = File(owned, "$engine.hkb")
                StoreFactory.open(engine, storeDir, codec).use { store ->
                    val incomplete = GestureStore.put(metadata, source).toBuilder().removePuts(1).build()
                    check(runCatching { store.commit(incomplete) }.isFailure)
                    check(GestureStore.metadata(store, metadata.id) == null && store.entries(GestureStore.DATA).isEmpty())
                    store.commit(GestureStore.put(metadata, source).toBuilder().addUpserts(RuleCodec.encode(rule)).build())
                    StoreBackup.write(store, backup)
                    check((Os.stat(backup.path).st_mode and 511) == 384) { "Backup permissions are not 0600" }
                    check(!File(backup.path + ".new").exists()) { "Unfinished staged backup" }
                    var encryptedChunks = 0
                    StoreBackup.verify(backup) { row ->
                        if (row.key.toStringUtf8().startsWith("e/")) {
                            val entry = P.Entry.parseFrom(row.value)
                            if (entry.domain == GestureStore.DATA) {
                                check(entry.secret && !entry.value.toByteArray().contentEquals(bytes))
                                check(codec.decrypt(entry.domain, entry.key, entry.value.toByteArray()).contentEquals(bytes))
                                encryptedChunks++
                            }
                        }
                    }
                    check(encryptedChunks == GestureStore.chunks(metadata))
                }
                StoreFactory.open(engine, storeDir, codec).use { reopened ->
                    check(GestureStore.metadata(reopened, metadata.id) == metadata)
                    check(RuleCodec.decode(reopened.rule(rule.id)!!) == rule)
                    val output = ByteArrayOutputStream()
                    GestureStore.copy(reopened, metadata, output)
                    check(output.toByteArray().contentEquals(bytes))
                }
                StoreFactory.open(engine, File(owned, "$engine-restored"), codec).use { restored ->
                    StoreBackup.restore(backup, restored)
                    StoreBackup.verifyRestored(backup, restored)
                    check(GestureStore.metadata(restored, metadata.id) == metadata)
                    check(RuleCodec.decode(restored.rule(rule.id)!!) == rule)
                    val output = ByteArrayOutputStream()
                    GestureStore.copy(restored, metadata, output)
                    check(output.toByteArray().contentEquals(bytes))
                    restored.commit(GestureStore.remove(metadata))
                    check(GestureStore.metadata(restored, metadata.id) == null && restored.entries(GestureStore.DATA).isEmpty())
                }
                val corrupt = File(owned, "$engine-corrupt.hkb")
                val broken = backup.readBytes().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
                corrupt.writeBytes(broken)
                StoreFactory.open(engine, File(owned, "$engine-rejected"), codec).use { empty ->
                    check(runCatching { StoreBackup.restore(corrupt, empty) }.isFailure)
                    check(GestureStore.metadata(empty, metadata.id) == null && empty.rule(rule.id) == null)
                }
                checks.put(JSONObject().put("id", "android-$engine-encrypted-persist-backup-restore")
                    .put("status", "passed").put("gestureSha256", metadata.sha256)
                    .put("backupSha256", MessageDigest.getInstance("SHA-256").digest(backup.readBytes()).joinToString("") { "%02x".format(it) })
                    .put("partialImportRejected", true).put("corruptRestoreRejected", true).put("backupMode", "0600"))
            }
        } catch (error: Throwable) { failure = error }
        finally {
            try { check(owned.deleteRecursively()) { "Owned fixture cleanup failed: $owned" } }
            catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) }
        }
        val result = JSONObject().put("passed", failure == null).put("checks", checks)
            .put("cleanupComplete", !owned.exists()).put("model", android.os.Build.MODEL).put("device", android.os.Build.DEVICE)
            .put("scope", "Owned app UID file/SQLite/share validation; ephemeral encryption key; no system service or gesture execution, no performance conclusion")
        failure?.let { result.put("error", it.stackTraceToString()); File(directory, "failure.txt").writeText(it.stackTraceToString()) }
        File(directory, "result.json").writeText(result.toString(2))
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "HUKORI_GESTURE_STORAGE ${if (failure == null) "passed=${checks.length()}" else "FAILED"} directory=$directory\n${failure?.stackTraceToString().orEmpty()}")
        })
    }
}
