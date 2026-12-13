package com.hewei.hukori.runtime;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Exact, side-effect-free preparation. A missing contract never invokes the target to test it. */
public final class HukoriMethodContracts {
    private HukoriMethodContracts() {}

    public static Method optional(Class<?> owner, String name, Class<?> result, Class<?>... args) {
        return optional(owner, name, result, false, args);
    }

    public static Method optionalStatic(Class<?> owner, String name, Class<?> result, Class<?>... args) {
        return optional(owner, name, result, true, args);
    }

    private static Method optional(Class<?> owner, String name, Class<?> result, boolean isStatic, Class<?>... args) {
        try {
            Method method = owner.getMethod(name, args);
            if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers()) != isStatic) return null;
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException missing) { return null; }
    }

    public static Method inherited(Class<?> owner, String name, Class<?> result, Class<?>... args) {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, args);
                if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers())) return null;
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException missing) { /* Follow the actual superclass. */ }
        }
        return null;
    }

    public static MethodHandle bind(Object receiver, Method method) throws IllegalAccessException {
        if (!method.getDeclaringClass().isInstance(receiver)) throw new IllegalArgumentException("method_receiver_mismatch");
        return MethodHandles.lookup().unreflect(method).bindTo(receiver);
    }

    public static Object invoke(Method method, Object receiver, Object... args) throws Throwable {
        try { return method.invoke(receiver, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
}
