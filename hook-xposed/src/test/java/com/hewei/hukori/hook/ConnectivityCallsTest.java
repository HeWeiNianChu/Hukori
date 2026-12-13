package com.hewei.hukori.hook;
import java.lang.invoke.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConnectivityCallsTest {
    public static class Service {
        int calls; boolean enabled;
        public boolean set(int sub, int reason, boolean value, String name) { calls++; enabled = value; return sub == 7 && reason == 0 && name.equals("android"); }
        public boolean read() { return enabled; }
        public void reject(boolean value) { throw new IllegalStateException("refused"); }
    }
    @Test public void boundArgumentsAndExactTypedHotCalls() throws Throwable {
        Service service = new Service(); MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle set = lookup.unreflect(Service.class.getMethod("set", int.class, int.class, boolean.class, String.class)).bindTo(service);
        set = MethodHandles.insertArguments(set, 0, 7, 0);
        set = MethodHandles.insertArguments(set, 1, "android");
        ConnectivityCalls write = new ConnectivityCalls(set, boolean.class, boolean.class);
        ConnectivityCalls read = new ConnectivityCalls(lookup.unreflect(Service.class.getMethod("read")).bindTo(service), boolean.class);
        for(int i=0; i<10000; i++) { assertTrue(write.boolArg((i & 1) == 0)); assertEquals((i & 1) == 0, read.bool()); }
        assertEquals(10000, service.calls);
    }
    @Test public void originalExceptionEscapesWithoutInvocationWrapperOrRetry() throws Throwable {
        Service service = new Service();
        ConnectivityCalls write = new ConnectivityCalls(MethodHandles.lookup().unreflect(Service.class.getMethod("reject", boolean.class)).bindTo(service), void.class, boolean.class);
        try { write.voidBool(true); fail(); } catch(IllegalStateException expected) { assertEquals("refused", expected.getMessage()); }
    }
    @Test public void mismatchedReturnIsRejectedDuringPreparationWithoutExecuting() throws Throwable {
        Service service = new Service();
        MethodHandle read = MethodHandles.lookup().unreflect(Service.class.getMethod("read")).bindTo(service);
        assertThrows(NoSuchMethodException.class, () -> new ConnectivityCalls(read, void.class));
        assertThrows(NoSuchMethodException.class, () -> new ConnectivityCalls(read, Object.class));
        assertEquals(0, service.calls);
    }
}
