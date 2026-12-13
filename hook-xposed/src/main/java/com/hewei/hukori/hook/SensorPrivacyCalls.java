package com.hewei.hukori.hook;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

/** Contract selection happens before invocation. No catch-and-retry around a state-changing call. */
final class SensorPrivacyCalls {
    private final Object api;
    private final Class<?> type;
    private final Object local;
    private final Class<?> localType;
    private MethodHandle allRead, allWrite, individualRead, individualWrite;
    SensorPrivacyCalls(Object api, Class<?> type, Object local, Class<?> localType) {
        this.api = api; this.type = type; this.local = local; this.localType = localType;
    }
    private static MethodHandle bind(Object receiver, Class<?> owner, String name, Class<?> result, Class<?>... args) throws ReflectiveOperationException {
        Method method = owner.getMethod(name, args);
        if (method.getReturnType() != result) throw new NoSuchMethodException(name + " return type");
        method.setAccessible(true);
        return MethodHandles.lookup().unreflect(method).bindTo(receiver);
    }
    void prepare(boolean all, boolean writing) throws ReflectiveOperationException {
        if (all) {
            if (allRead == null) allRead = bind(api, type, "isSensorPrivacyEnabled", boolean.class);
            if (writing && allWrite == null) allWrite = bind(api, type, "setSensorPrivacy", void.class, boolean.class);
        } else {
            if (individualRead == null) {
                if (local != null && localType != null) {
                    try { individualRead = bind(local, localType, "isSensorPrivacyEnabled", boolean.class, int.class, int.class); }
                    catch (NoSuchMethodException ignored) { /* Old Binder's first int is a user. */ }
                }
                if (individualRead == null) individualRead = bind(api, type, "isIndividualSensorPrivacyEnabled", boolean.class, int.class, int.class);
            }
            if (writing && individualWrite == null) {
                try { individualWrite = bind(api, type, "setToggleSensorPrivacy", void.class, int.class, int.class, int.class, boolean.class); }
                catch (NoSuchMethodException missing) { individualWrite = bind(api, type, "setIndividualSensorPrivacy", void.class, int.class, int.class, int.class, boolean.class); }
            }
        }
    }
    boolean readAll() throws Throwable { prepare(true, false); return (boolean) allRead.invokeExact(); }
    void writeAll(boolean enabled) throws Throwable { prepare(true, true); allWrite.invokeExact(enabled); }
    boolean read(int user, int sensor) throws Throwable { prepare(false, false); return (boolean) individualRead.invokeExact(user, sensor); }
    void write(int user, int source, int sensor, boolean enabled) throws Throwable {
        prepare(false, true); individualWrite.invokeExact(user, source, sensor, enabled);
    }
}
