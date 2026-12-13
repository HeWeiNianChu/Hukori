package org.mvel2.optimizers;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** A scoped invocation seam. Compilers receive metadata, never live script bindings. */
public final class HukoriMemberAccess {
    public interface Provider {
        Object invoke(Method method, Object receiver, Object[] arguments) throws Exception;
        Object get(Field field, Object receiver) throws Exception;
        // A null binding denotes the raw reflective path after metadata collection.
        default Invocation method(Method method) { return (receiver, arguments) -> invoke(method, receiver, arguments); }
        default Read field(Field field) { return receiver -> get(field, receiver); }
    }
    public interface Invocation { Object invoke(Object receiver, Object[] arguments) throws Exception; }
    public interface Read { Object get(Object receiver) throws Exception; }

    /**
     * Bound when an AST node is built under its program's scope. Programs own their
     * ASTs and never change providers. Hot member access needs neither a ThreadLocal
     * lookup nor a shared map; nested programs capture their own scope.
     */
    public static final class Site {
        private final Provider provider = CURRENT.get();
        private Object member;
        private Invocation invocation;
        private Read read;
        public Invocation method(Method method) {
            if (provider != null && member != method) {
                invocation = provider.method(method); member = method;
            }
            return invocation;
        }
        public Read field(Field field) {
            if (provider != null && member != field) {
                read = provider.field(field); member = field;
            }
            return read;
        }
        public Object invoke(Method method, Object receiver, Object[] arguments) throws Exception {
            Invocation bound = method(method);
            return bound == null ? method.invoke(receiver, arguments) : bound.invoke(receiver, arguments);
        }
        public Object get(Field field, Object receiver) throws Exception {
            Read bound = field(field);
            return bound == null ? field.get(receiver) : bound.get(receiver);
        }

    }

    private static final ThreadLocal<Provider> CURRENT = new ThreadLocal<>();

    public static AutoCloseable enter(Provider provider) {
        Provider previous = CURRENT.get();
        CURRENT.set(provider);
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }

    public static Object invoke(Method method, Object receiver, Object[] arguments) throws Exception {
        Provider provider = CURRENT.get();
        return provider == null ? method.invoke(receiver, arguments) : provider.invoke(method, receiver, arguments);
    }

    public static Object reflectInvoke(Method method, Object receiver, Object[] arguments) throws Exception {
        return method.invoke(receiver, arguments);
    }

    public static Object get(Field field, Object receiver) throws Exception {
        Provider provider = CURRENT.get();
        return provider == null ? field.get(receiver) : provider.get(field, receiver);
    }

    private HukoriMemberAccess() {}
}
