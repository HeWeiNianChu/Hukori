package com.hewei.hukori.ipc;
interface IHukoriRuntimeLifecycle {
    // A synchronous acknowledgement means all cached old-generation Binder references were dropped.
    boolean onRuntimeRetiring(long generation);
}
