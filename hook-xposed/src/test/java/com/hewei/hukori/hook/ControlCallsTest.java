package com.hewei.hukori.hook;

import java.lang.invoke.MethodHandles;
import org.junit.Test;
import static org.junit.Assert.*;

public class ControlCallsTest {
    public static class Target {
        int calls; String packageName; String tag; int id; float brightness; long time;
        public void brightness(int display, float value) { assertEquals(0,display); calls++; brightness=value; }
        public void cancel(String pkg, String opPkg, String tag, int id, int user) {
            assertEquals("android",opPkg); assertEquals(10,user); calls++; packageName=pkg; this.tag=tag; this.id=id;
        }
        public void wake(long time, int reason, String detail) { assertEquals(2,reason);assertEquals("Hukori",detail);this.time=time; }
        public boolean interactive(int display) { assertEquals(0,display); return true; }
        public Object resource(int flags, String tag, int display) { assertEquals(10,flags); assertEquals("Hukori",tag); assertEquals(0,display);return this; }
        public void fail(int mode) { throw new IllegalStateException("original-error"); }
    }
    @Test public void receiverFixedIdentityAndPrimitiveArgumentsRemainBoundAcrossWarmCalls() throws Throwable {
        var target=new Target();var lookup=MethodHandles.lookup();
        var set=lookup.unreflect(Target.class.getMethod("brightness",int.class,float.class)).bindTo(target);
        var call=new ControlCalls(MethodHandles.insertArguments(set,0,0),void.class,float.class);
        for(int i=0;i<100;i++)call.decimal(i/100f);
        assertEquals(100,target.calls);assertEquals(.99f,target.brightness,0f);
        var cancel=lookup.unreflect(Target.class.getMethod("cancel",String.class,String.class,String.class,int.class,int.class)).bindTo(target);
        cancel=MethodHandles.insertArguments(cancel,1,"android");cancel=MethodHandles.insertArguments(cancel,3,10);
        new ControlCalls(cancel,void.class,String.class,String.class,int.class).notification("fixture",null,42);
        assertEquals("fixture",target.packageName);assertNull(target.tag);assertEquals(42,target.id);
        var wake=lookup.unreflect(Target.class.getMethod("wake",long.class,int.class,String.class)).bindTo(target);
        new ControlCalls(MethodHandles.insertArguments(wake,1,2,"Hukori"),void.class,long.class).time(123L);
        assertEquals(123L,target.time);
        var query=lookup.unreflect(Target.class.getMethod("interactive",int.class)).bindTo(target);
        assertTrue(new ControlCalls(MethodHandles.insertArguments(query,0,0),boolean.class).truth());
        var resource=lookup.unreflect(Target.class.getMethod("resource",int.class,String.class,int.class)).bindTo(target);
        assertSame(target,new ControlCalls(MethodHandles.insertArguments(resource,0,10,"Hukori",0),Object.class).value());
    }
    @Test public void callErrorsRemainOriginalAndAreNotRetriedOrWrapped() throws Throwable {
        var target=new Target();var method=MethodHandles.lookup().unreflect(Target.class.getMethod("fail",int.class)).bindTo(target);
        var call=new ControlCalls(method,void.class,int.class);
        try { call.integer(1);fail(); } catch(IllegalStateException e) { assertEquals("original-error",e.getMessage()); }
    }
}
