package com.hewei.hukori.validation;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Uses the reviewed APK's residual method signature, not an unoptimized library ABI. */
final class CapabilityEditorAccess {
    static void allow(ClassLoader loader, String className, String methodName,
            String descriptor, String[] prefixes) throws ReflectiveOperationException {
        Class<?> result;
        if ("([Ljava/lang/String;)V".equals(descriptor)) result = void.class;
        else if ("([Ljava/lang/String;)Z".equals(descriptor)) result = boolean.class;
        else throw new IllegalArgumentException("Unreviewed hidden API residual descriptor");
        Class<?> type = Class.forName(className, true, loader);
        if (type.getClassLoader() != loader) throw new IllegalStateException("Hidden API loader differs");
        Method method = type.getDeclaredMethod(methodName, String[].class);
        if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != result)
            throw new IllegalStateException("Hidden API residual method differs from reviewed APK");
        method.setAccessible(true);
        Object accepted = method.invoke(null, (Object) prefixes);
        if (result == boolean.class && !Boolean.TRUE.equals(accepted))
            throw new IllegalStateException("Owned hidden API preparation rejected");
    }
}
