package com.hewei.hukori.data

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** JobScheduler serializes a job ID's start/stop on main; async work may outlive stop.
 * Only our locally captured owner (never a parcel object's identity) gates completion. */
internal class HukoriNetworkJobOwners {
    class Owner internal constructor(val token: String = UUID.randomUUID().toString())
    private val running = ConcurrentHashMap<Int, Owner>()

    fun start(jobId: Int): Owner = Owner().also { running[jobId] = it }
    fun stop(jobId: Int): Owner? = running.remove(jobId)
    fun finish(jobId: Int, owner: Owner): Boolean = running.remove(jobId, owner)
    fun clear() = running.clear()
}
