package com.hewei.hukori.hook;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;

/** Prepared receiver/fixed arguments. No reflective lookup or argument array on warm calls. */
final class ControlCalls {
    private final MethodHandle handle;
    ControlCalls(MethodHandle source, Class<?> result, Class<?>... args) {
        handle = source.asType(MethodType.methodType(result, args));
    }
    Object value() throws Throwable { return (Object) handle.invokeExact(); }
    boolean truth() throws Throwable { return (boolean) handle.invokeExact(); }
    boolean truth(int value) throws Throwable { return (boolean) handle.invokeExact(value); }
    int integer() throws Throwable { return (int) handle.invokeExact(); }
    int readInteger(int value) throws Throwable { return (int) handle.invokeExact(value); }
    float decimal() throws Throwable { return (float) handle.invokeExact(); }
    void nothing() throws Throwable { handle.invokeExact(); }
    void integer(int value) throws Throwable { handle.invokeExact(value); }
    void integers(int first, int second) throws Throwable { handle.invokeExact(first, second); }
    void integers(int first, int second, int third) throws Throwable { handle.invokeExact(first, second, third); }
    void decimal(float value) throws Throwable { handle.invokeExact(value); }
    void time(long value) throws Throwable { handle.invokeExact(value); }
    void notification(String pkg, String tag, int id) throws Throwable { handle.invokeExact(pkg,tag,id); }
}
