package com.hewei.hukori.hook;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;

/** Signature adaptation happens once. Warm calls use invokeExact, not reflection or Object[]. */
final class ConnectivityCalls {
    private final MethodHandle handle;
    ConnectivityCalls(MethodHandle source, Class<?> result, Class<?>... parameters) throws NoSuchMethodException {
        Class<?> actual = source.type().returnType();
        if (result != actual && (result != Object.class || actual.isPrimitive()))
            throw new NoSuchMethodException("connectivity_return_contract: " + actual + " != " + result);
        handle = source.asType(MethodType.methodType(result, parameters));
    }
    boolean bool() throws Throwable { return (boolean) handle.invokeExact(); }
    int integer() throws Throwable { return (int) handle.invokeExact(); }
    Object value() throws Throwable { return (Object) handle.invokeExact(); }
    void nothing() throws Throwable { handle.invokeExact(); }
    boolean boolArg(boolean value) throws Throwable { return (boolean) handle.invokeExact(value); }
    void voidBool(boolean value) throws Throwable { handle.invokeExact(value); }
    int intObject(Object value) throws Throwable { return (int) handle.invokeExact(value); }
    Object objectArg(Object value) throws Throwable { return (Object) handle.invokeExact(value); }
    void voidObject(Object value) throws Throwable { handle.invokeExact(value); }
    void voidObjects(Object first, Object second) throws Throwable { handle.invokeExact(first, second); }
    Object objectObjects(Object first, Object second) throws Throwable { return (Object) handle.invokeExact(first, second); }
}
