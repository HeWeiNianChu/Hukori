package com.hewei.hukori.validation

import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** Inert until explicitly added to QS. A click changes only this test package's count/state. */
class CapabilityOwnedTileService : TileService() {
    private var count = 0L
    private var sequence = 0L
    private var listening = false
    private var healthy = false
    private var failureRecorded = false

    override fun onCreate() {
        // This is a separate owned process, outside the instrumentation's error handler.
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            recordFailure("uncaught", error)
            Runtime.getRuntime().halt(2)
        }
        super.onCreate()
        guarded("create") {
            check(packageName == CapabilityBatchOwnedChecks.PACKAGE + ".test")
            val file = AtomicFile(File(filesDir, STATE_FILE))
            if (file.baseFile.exists()) {
                val bytes = file.openRead().use { input ->
                    val buffer = ByteArray(8193)
                    var used = 0
                    while (used < buffer.size) {
                        val read = input.read(buffer, used, buffer.size - used)
                        if (read < 0) break
                        check(read > 0) { "Owned state read made no progress" }
                        used += read
                    }
                    buffer.copyOf(used)
                }
                check(bytes.size <= 8192) { "Owned tile state exceeded its budget" }
                val previous = JSONObject(bytes.toString(Charsets.UTF_8))
                check(previous.getInt("schema") == 1 && previous.getString("package") == packageName)
                count = previous.getLong("clickCount")
                sequence = previous.getLong("sequence")
                check(count >= 0 && sequence >= 0)
            }
            healthy = true
            record("create", published = false)
        }
    }

    override fun onTileAdded() = guarded("added") { record("added", published = false) }

    override fun onStartListening() = guarded("start-listening") {
        check(healthy) { "Owned tile fixture is unavailable; inspect its failure file" }
        listening = true
        publish()
        record("start-listening", published = true)
    }

    override fun onClick() = guarded("click") {
        check(healthy) { "Owned tile fixture is unavailable; inspect its failure file" }
        count = Math.addExact(count, 1L)
        // The framework only permits updateTile during the listening interval.
        // A non-listening click still records its own effect; the next start publishes it.
        if (listening) publish()
        record("click", published = listening)
    }

    override fun onStopListening() = guarded("stop-listening") {
        listening = false
        record("stop-listening", published = false)
    }

    override fun onTileRemoved() = guarded("removed") {
        listening = false
        record("removed", published = false)
    }

    override fun onDestroy() {
        // TileService calls onStopListening when necessary. No owned callbacks or workers exist.
        super.onDestroy()
        guarded("destroy") { record("destroy", published = false) }
    }

    private fun state() = if (count % 2L == 0L) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE

    private fun publish() {
        check(listening)
        requireNotNull(qsTile) { "System did not supply the owned tile" }.apply {
            label = "应弦自有验收磁贴"
            state = this@CapabilityOwnedTileService.state()
            contentDescription = "仅自有计数 $count"
            updateTile()
        }
    }

    private fun record(event: String, published: Boolean) {
        check(healthy) { "Refusing to overwrite an unavailable fixture's state" }
        sequence = Math.addExact(sequence, 1L)
        val record = JSONObject().put("schema", 1).put("package", packageName)
            .put("event", event).put("sequence", sequence).put("clickCount", count)
            .put("requestedState", state()).put("updateTileReturned", published)
            .put("listening", listening).put("pid", Process.myPid()).put("uid", Process.myUid())
            .put("elapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
            .put("boundary", "Owned tile callbacks only; updateTile return does not prove SystemUI rendered or Hukori read the state")
        val bytes = record.toString(2).toByteArray(Charsets.UTF_8)
        check(bytes.size <= 8192)
        val file = AtomicFile(File(filesDir, STATE_FILE))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (error: Throwable) { file.failWrite(output); throw error }
    }

    private fun guarded(event: String, work: () -> Unit) {
        try { work() } catch (error: Throwable) {
            healthy = false
            recordFailure(event, error)
        }
    }

    private fun recordFailure(event: String, error: Throwable) {
        if (failureRecorded) return
        failureRecorded = true
        runCatching {
            File(filesDir, "capability-tile-failure-${SystemClock.elapsedRealtimeNanos()}.txt")
                .writeText("$event\n${error.stackTraceToString().take(32768)}")
        }
    }

    companion object { const val STATE_FILE = "capability-tile-state.json" }
}
