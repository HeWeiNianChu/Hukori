package com.hewei.hukori.runtime

import org.mozilla.javascript.*

/** Shares only the JS library. Bindings, import tables and Java wrappers belong to each call. */
internal class FrozenRhinoScopes : AutoCloseable {
    @Volatile private var library: ScriptableObject? = null
    private var closed = false

    @Synchronized fun prepare(cx: Context, token: RunToken): ScriptableObject {
        check(!closed) { "运行时已关闭" }
        token.check()
        library?.let { return it }
        val root = HukoriScopeSupport.newLibrary(cx)
        // Property descriptors do not protect Date's internal time slot. Only reject writes
        // whose receiver is the shared prototype; ordinary user-created instances stay mutable.
        protectNativeReceiver(root, "Date") { it.startsWith("set") }
        protectNativeReceiver(root, "RegExp") { it in setOf("compile", "exec", "test") }
        val interpreted = cx.isInterpretedMode
        try {
            cx.setInterpretedMode(true)
            val objects = cx.evaluateString(root, FREEZE, "hukori-freeze-builtins.js", 1, null) as NativeArray
            for (i in 0 until objects.length.toInt()) {
                token.check()
                (objects.get(i, objects) as ScriptableObject).sealObject()
            }
            token.check()
            library = root // Publish only a completely initialized, protected object graph.
            return root
        } finally { cx.setInterpretedMode(interpreted) }
    }

    fun newScope(cx: Context, token: RunToken): ScriptableObject {
        val root = library ?: prepare(cx, token)
        token.check()
        val scope = ExecutionScope().apply { prototype = root; parentScope = null }
        scope.defineProperty("global", scope, ScriptableObject.EMPTY)
        scope.defineProperty("globalThis", scope, ScriptableObject.DONTENUM)
        ClassCache().associate(scope)
        // Match Rhino's standard Java entry points, with lazy initializers owned by this call.
        val packages = if (isAndroidRuntime()) ANDROID_PACKAGES else JVM_PACKAGES
        for (name in packages) LazilyLoadedCtor(scope, name, "org.mozilla.javascript.NativeJavaTopPackage", false, true)
        LazilyLoadedCtor(scope, "JavaAdapter", "org.mozilla.javascript.JavaAdapter", false, true)
        ImporterTopLevel.init(cx, scope, false, true)
        HukoriScopeSupport.initLocalHelpers(cx, scope)
        return scope
    }

    @Synchronized override fun close() { closed = true; library = null }

    private class ExecutionScope : ImporterTopLevel() { override fun getClassName() = "global" }

    private fun protectNativeReceiver(root: ScriptableObject, constructor: String, protects: (String) -> Boolean) {
        val ctor = ScriptableObject.getProperty(root, constructor) as? Scriptable ?: return
        val target = ScriptableObject.getProperty(ctor, "prototype") as? ScriptableObject ?: return
        for (id in target.allIds) {
            val name = id as? String ?: continue
            if (!protects(name)) continue
            val original = ScriptableObject.getProperty(target, name) as? BaseFunction ?: continue
            val guard = object : BaseFunction(root, ScriptableObject.getFunctionPrototype(root)) {
                override fun getFunctionName() = original.functionName
                override fun getLength() = original.length
                override fun getArity() = original.arity
                override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any? {
                    if (thisObj === target) throw ScriptRuntime.typeError("共享冻结模式不允许修改 $constructor.prototype")
                    return original.call(cx, scope, thisObj, args)
                }
            }
            target.defineProperty(name, guard, target.getAttributes(name))
        }
    }

    companion object {
        private val JVM_PACKAGES = listOf("Packages", "getClass", "java", "javax", "org", "com", "edu", "net")
        private val ANDROID_PACKAGES = JVM_PACKAGES + "android"
        // Resolve lazy properties before reading descriptors. Some Rhino native IDs have no
        // descriptor; preventExtensions plus the final native seal also protects those objects.
        private val FREEZE = """
            (function(root) {
                var seen = [];
                function lock(value) {
                    if (value === null || (typeof value !== 'object' && typeof value !== 'function') || seen.indexOf(value) >= 0) return;
                    seen.push(value);
                    var names = Object.getOwnPropertyNames(value);
                    if (typeof Object.getOwnPropertySymbols === 'function') names = names.concat(Object.getOwnPropertySymbols(value));
                    for (var i = 0; i < names.length; i++) {
                        try { value[names[i]]; } catch (ignoredAccessor) {}
                        var d = Object.getOwnPropertyDescriptor(value, names[i]);
                        if (d) { lock(d.value); lock(d.get); lock(d.set); }
                    }
                    lock(Object.getPrototypeOf(value));
                    for (var j = 0; j < names.length; j++) {
                        var desc = Object.getOwnPropertyDescriptor(value, names[j]);
                        if (desc) {
                            var flags = { configurable: false };
                            if ('value' in desc) flags.writable = false;
                            Object.defineProperty(value, names[j], flags);
                        }
                    }
                    Object.preventExtensions(value);
                }
                // Iterator/generator prototypes are cached in native associated values rather
                // than named global properties. Materialize and protect these entry points too.
                var iterators = [[][Symbol.iterator](), ''[Symbol.iterator](), new Map().entries(), new Set().values(),
                    new Int8Array(0).values()];
                for (var k = 0; k < iterators.length; k++) lock(Object.getPrototypeOf(iterators[k]));
                lock(Object.getPrototypeOf(Object.getPrototypeOf((function*(){})())));
                lock(root);
                return seen;
            })(this);
        """.trimIndent()
    }
}
