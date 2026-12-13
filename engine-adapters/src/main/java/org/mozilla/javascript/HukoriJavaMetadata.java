package org.mozilla.javascript;

import java.lang.reflect.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import org.mozilla.javascript.lc.type.*;
import org.mozilla.javascript.lc.member.NativeJavaField;
import org.mozilla.javascript.lc.type.impl.factory.WithCacheFactory;

/** Only reflection/type descriptions are reusable. JavaMembers, MemberBox and JS functions stay local. */
public final class HukoriJavaMetadata {
    private HukoriJavaMetadata() {}
    private static final ThreadLocal<Cache> ACTIVE = new ThreadLocal<>();
    public interface Lease extends AutoCloseable { @Override void close(); }
    private static final class BoundedMap<K,V> extends LinkedHashMap<K,V> {
        BoundedMap() { super(64,.75f,true); }
        @Override protected boolean removeEldestEntry(Map.Entry<K,V> eldest) { return size()>256; }
        @Override public V computeIfAbsent(K key,Function<? super K,? extends V> create) {
            V value=get(key);if(value==null){value=create.apply(key);if(value!=null)put(key,value);}return value;
        }
    }
    private static final class Types extends WithCacheFactory {
        @Override protected <K,V> Map<K,V> createTypeCache() { return Collections.synchronizedMap(new BoundedMap<>()); }
        @Override protected <K,V> Map<K,V> createConsolidationMappingCache() { return Collections.synchronizedMap(new BoundedMap<>()); }
        @Override public Map<VariableTypeInfo,TypeInfo> getConsolidationMapping(Class<?> from) {
            return Collections.unmodifiableMap(super.getConsolidationMapping(from));
        }
    }
    public static final class Cache implements AutoCloseable {
        private volatile Types types=new Types();
        private final LinkedHashMap<Object,Object> values=new LinkedHashMap<>(128,.75f,true);
        private long bytes;
        public void associate(ScriptableObject scope) { types.associate(scope); }
        public Lease enter() {
            Cache previous=ACTIVE.get();ACTIVE.set(this);
            return ()->{if(previous==null)ACTIVE.remove();else ACTIVE.set(previous);};
        }
        private synchronized Object get(Object key) { return values.get(key); }
        private synchronized Object put(Object key,Object value) {
            Object old=values.get(key);if(old!=null)return old;
            long cost=size(value);if(cost>4*1024*1024)return value;
            values.put(key,value);bytes+=cost;
            while(bytes>4*1024*1024 || values.size()>8192) {
                Iterator<Map.Entry<Object,Object>> entries=values.entrySet().iterator();
                bytes-=size(entries.next().getValue());entries.remove();
            }
            return value;
        }
        private static long size(Object value) { return value instanceof Object[] ? 128L+64L*((Object[])value).length : 512L; }
        @Override public synchronized void close() { values.clear();bytes=0;types=new Types(); }
    }
    private static final class Key {
        final Object member;final Object owner;final int kind;
        Key(Object member,Object owner,int kind){this.member=member;this.owner=owner;this.kind=kind;}
        @Override public int hashCode(){return 31*(31*System.identityHashCode(member)+System.identityHashCode(owner))+kind;}
        @Override public boolean equals(Object other){if(!(other instanceof Key))return false;Key key=(Key)other;return kind==key.kind&&member==key.member&&owner==key.owner;}
    }
    // Reflection Member.hashCode() calls native getName() on ART. These keys intentionally use
    // identity: the reflection discovery cache already returns the same per-loader Member objects.
    static String memberName(Member member) {
        Cache cache=ACTIVE.get();if(cache==null)return member.getName();
        Key key=new Key(member,null,10);Object found=cache.get(key);
        return found!=null?(String)found:(String)cache.put(key,member.getName());
    }
    static Class<?>[] parameterTypes(Method method) {
        Cache cache=ACTIVE.get();if(cache==null)return method.getParameterTypes();
        Key key=new Key(method,null,12);Object found=cache.get(key);
        return found!=null?(Class<?>[])found:(Class<?>[])cache.put(key,method.getParameterTypes());
    }
    static NativeJavaField field(Field field,TypeInfoFactory factory) {
        Cache cache=ACTIVE.get();if(cache==null||factory!=cache.types)return new NativeJavaField(field,factory);
        Key key=new Key(field,null,11);Object found=cache.get(key);
        // NativeJavaField contains only final reflection/type metadata. Its get/set always receive
        // the current receiver; no field value, script object or bound Java receiver is retained.
        return found!=null?(NativeJavaField)found:(NativeJavaField)cache.put(key,new NativeJavaField(field,factory));
    }
    static final class Signature {
        final List<TypeInfo> arguments;final TypeInfo result;
        Signature(List<TypeInfo> arguments,TypeInfo result){this.arguments=List.copyOf(arguments);this.result=result;}
    }
    static Signature signature(Member member,TypeInfoFactory factory,Class<?> owner) {
        Cache cache=ACTIVE.get();if(cache==null||factory!=cache.types)return null;
        Key key=new Key(member,owner,0);Object found=cache.get(key);if(found!=null)return (Signature)found;
        Signature value;
        if(member instanceof Method) {
            Method method=(Method)member;Map<VariableTypeInfo,TypeInfo> mapping=factory.getConsolidationMapping(owner);
            value=new Signature(TypeInfoFactory.consolidateAll(factory.createList(method.getGenericParameterTypes()),mapping),factory.create(method.getGenericReturnType()).consolidate(mapping));
        } else {
            Constructor<?> constructor=(Constructor<?>)member;
            value=new Signature(factory.createList(constructor.getGenericParameterTypes()),TypeInfo.NONE);
        }
        return (Signature)cache.put(key,value);
    }
    @SuppressWarnings({"unchecked", "removal"})
    static <T> T reflection(Class<?> type,int kind,Supplier<T> inspect) {
        Cache cache=ACTIVE.get();
        // A JVM security policy can be caller-dependent. Keep upstream discovery under that policy.
        if(cache==null||System.getSecurityManager()!=null)return inspect.get();
        Key key=new Key(type,null,kind);Object found=cache.get(key);if(found!=null)return (T)found;
        return (T)cache.put(key,inspect.get());
    }
}
