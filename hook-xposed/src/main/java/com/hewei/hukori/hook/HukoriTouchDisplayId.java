package com.hewei.hukori.hook;

import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Prepared hidden getter. invokeExact keeps the hot call free of reflection argument arrays/boxing. */
final class HukoriTouchDisplayId {
    private final MethodHandle getter;
    HukoriTouchDisplayId() throws ReflectiveOperationException {
        Method method = InputEvent.class.getMethod("getDisplayId");
        if (method.getReturnType() != int.class || Modifier.isStatic(method.getModifiers())
                || method.getDeclaringClass().getClassLoader() != InputEvent.class.getClassLoader()) {
            throw new NoSuchMethodException("InputEvent.getDisplayId():int contract mismatch");
        }
        method.setAccessible(true);
        getter = MethodHandles.lookup().unreflect(method).asType(MethodType.methodType(int.class, MotionEvent.class));
    }
    int read(MotionEvent event) throws Throwable { return (int) getter.invokeExact(event); }
}
