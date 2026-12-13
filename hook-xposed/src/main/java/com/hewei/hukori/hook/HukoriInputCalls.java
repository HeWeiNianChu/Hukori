package com.hewei.hukori.hook;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;

/** Bound to one service generation; the event parameter is adapted once, not on every MOVE. */
final class HukoriInputCalls {
    private final MethodHandle call;
    private final MethodHandle display;
    private final boolean explicitDisplay;
    private final int displayId;
    HukoriInputCalls(MethodHandle call, MethodHandle display, boolean explicitDisplay, int displayId) {
        this.call = call.asType(explicitDisplay
                ? MethodType.methodType(boolean.class, Object.class, int.class)
                : MethodType.methodType(boolean.class, Object.class));
        this.display = display == null ? null : display.asType(MethodType.methodType(void.class, Object.class, int.class));
        this.explicitDisplay = explicitDisplay;
        this.displayId = displayId;
    }
    boolean send(Object event) throws Throwable {
        if (display != null) display.invokeExact(event, displayId);
        return explicitDisplay ? (boolean) call.invokeExact(event, displayId) : (boolean) call.invokeExact(event);
    }
}
