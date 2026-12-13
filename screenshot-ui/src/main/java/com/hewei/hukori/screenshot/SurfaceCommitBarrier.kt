package com.hewei.hukori.screenshot

import android.os.Handler
import android.os.Looper
import android.view.View
import com.hewei.hukori.ipc.HukoriSurfaceCommit
import com.hewei.hukori.ipc.HukoriWindowCapture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Excludes owned windows from the next capture, via a committed hide or creation-time metadata. */
internal object SurfaceCommitBarrier {
    fun hide(views: List<View>, io: Executor, ui: Handler = Handler(Looper.myLooper() ?: error("Window Looper required")), complete: (Result<Unit>) -> Unit) {
        val main = ui
        val delivered=AtomicBoolean()
        fun finish(result: Result<Unit>) {
            if(delivered.compareAndSet(false,true)) {
                if(Looper.myLooper()===main.looper)complete(result)
                else if(!main.post { complete(result) })android.util.Log.e("HukoriScreenshot","Window Looper stopped before Surface retirement")
            }
        }
        try {
            val attached = views.filter { it.isAttachedToWindow }
            // O MR1 / P metadata is installed before addView and re-applied by WMS on rebuild.
            // No global openTransaction/closeTransactionSync nesting is mistaken for a barrier.
            val surfaces=attached.filterNot(HukoriWindowCapture::hasCreationExclusion).map(HukoriWindowCapture::surface)
            // Preserve an asynchronous boundary even when no Surface was ever attached.
            if(surfaces.isEmpty()) { check(main.post { finish(Result.success(Unit)) });return }
            val transaction=HukoriSurfaceCommit.create()
            try { surfaces.forEach { HukoriSurfaceCommit.hide(transaction,it) } }
            catch(t:Throwable) { runCatching { HukoriSurfaceCommit.close(transaction) }.onFailure(t::addSuppressed);throw t }
            HukoriSurfaceCommit.apply(transaction,io,main,::finish)
        } catch(t:Throwable) { if(!main.post { finish(Result.failure(t.cause ?: t)) })android.util.Log.e("HukoriScreenshot","Window Looper unavailable",t) }
    }
}
