package org.mozilla.javascript;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/** Only the currently executing Hukori script can supply a Java IO adapter. */
public final class HukoriJavaIo {
    private HukoriJavaIo() {}
    public static final Object UNHANDLED=new Object();
    public interface Adapter {
        Object invoke(Method method,Object target,Object[] args) throws Exception;
        Object construct(Constructor<?> constructor,Object[] args) throws Exception;
    }
    public interface Lease extends AutoCloseable { @Override void close(); }
    private static final ThreadLocal<Adapter> ACTIVE=new ThreadLocal<>();
    public static boolean active(){return ACTIVE.get()!=null;}
    public static Lease enter(Adapter adapter){Adapter old=ACTIVE.get();ACTIVE.set(adapter);return ()->{if(old==null)ACTIVE.remove();else ACTIVE.set(old);};}
    static Object invoke(Method method,Object target,Object[] args) throws Exception {Adapter adapter=ACTIVE.get();return adapter==null?UNHANDLED:adapter.invoke(method,target,args);}
    static Object construct(Constructor<?> ctor,Object[] args) throws Exception {Adapter adapter=ACTIVE.get();return adapter==null?UNHANDLED:adapter.construct(ctor,args);}
}
