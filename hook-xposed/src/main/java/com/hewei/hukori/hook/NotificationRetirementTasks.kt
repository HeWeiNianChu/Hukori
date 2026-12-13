package com.hewei.hukori.hook

import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** ScheduledThreadPoolExecutor wraps execute(Runnable); remove(original) cannot cancel that wrapper.
 * Keep each owned Future so close removes only this endpoint's scheduled work from the shared lane.
 */
internal fun notificationRetirementTasks(executor: ScheduledThreadPoolExecutor): SystemBarTasks {
    val jobs = HashMap<Runnable, Future<*>>()
    return SystemBarTasks({ work ->
        synchronized(jobs) {
            jobs[work] = executor.schedule({
                synchronized(jobs) { jobs.remove(work) }
                work.run()
            }, 0, TimeUnit.MILLISECONDS)
        }
        true
    }, { work -> synchronized(jobs) { jobs.remove(work) }?.cancel(false); Unit }, 2)
}
