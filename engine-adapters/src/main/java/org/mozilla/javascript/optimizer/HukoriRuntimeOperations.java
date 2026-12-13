package org.mozilla.javascript.optimizer;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;

/** Exact DefaultLinker fallbacks with the literal name at the end of the argument list. */
public final class HukoriRuntimeOperations {
    public static Object getObjectProp(Object o,Context cx,Scriptable s,String name) { return ScriptRuntime.getObjectProp(o,name,cx,s); }
    public static Object getObjectPropNoWarn(Object o,Context cx,Scriptable s,String name) { return ScriptRuntime.getObjectPropNoWarn(o,name,cx,s); }
    public static Object getSuperProp(Object o,Context cx,Scriptable s,Object self,boolean noWarn,String name) { return ScriptRuntime.getSuperProp(o,name,cx,s,self,noWarn); }
    public static ScriptRuntime.LookupResult getPropAndThis(Object o,Context cx,Scriptable s,String name) { return ScriptRuntime.getPropAndThis(o,name,cx,s); }
    public static ScriptRuntime.LookupResult getPropAndThisOptional(Object o,Context cx,Scriptable s,String name) { return ScriptRuntime.getPropAndThisOptional(o,name,cx,s); }
    public static Object setObjectProp(Object o,Object v,Context cx,Scriptable s,String name) { return ScriptRuntime.setObjectProp(o,name,v,cx,s); }
    public static Object setSuperProp(Object o,Object v,Context cx,Scriptable s,Object self,String name) { return ScriptRuntime.setSuperProp(o,name,v,cx,s,self); }
    public static Scriptable bind(Scriptable s,Context cx,String name) { return ScriptRuntime.bind(cx,s,name); }
    public static Object name(Scriptable s,Context cx,String name) { return ScriptRuntime.name(cx,s,name); }
    public static ScriptRuntime.LookupResult getNameAndThis(Scriptable s,Context cx,String name) { return ScriptRuntime.getNameAndThis(name,cx,s); }
    public static ScriptRuntime.LookupResult getNameAndThisOptional(Scriptable s,Context cx,String name) { return ScriptRuntime.getNameAndThisOptional(name,cx,s); }
    public static Object setName(Scriptable bound,Object v,Context cx,Scriptable s,String name) { return ScriptRuntime.setName(bound,v,cx,s,name); }
    public static Object strictSetName(Scriptable bound,Object v,Context cx,Scriptable s,String name) { return ScriptRuntime.strictSetName(bound,v,cx,s,name); }
    public static Object setConst(Scriptable bound,Object v,Context cx,String name) { return ScriptRuntime.setConst(bound,v,cx,name); }
    private HukoriRuntimeOperations() {}
}
