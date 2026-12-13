package org.mozilla.javascript;

/** Per-call legacy helpers may hold script state and are deliberately excluded from sharing. */
public final class HukoriScopeSupport {
    private HukoriScopeSupport() {}
    private static final String[] LOCAL_HELPERS = {"With", "Call", "Script", "Continuation"};

    public static ScriptableObject newLibrary(Context cx) {
        ScriptableObject scope = cx.initSafeStandardObjects(new SharedLibrary(), false);
        for (String name : LOCAL_HELPERS) scope.delete(name);
        return scope;
    }

    public static ScriptableObject newMutableScope(Context cx, HukoriJavaMetadata.Cache metadata) {
        ImporterTopLevel scope = new ImporterTopLevel();
        metadata.associate(scope);
        scope.initStandardObjects(cx, false);
        return scope;
    }

    static final class SharedLibrary extends TopLevel {
        Scriptable executionScope() {
            Context cx = Context.getCurrentContext();
            Scriptable active = cx == null ? null : cx.topCallScope;
            return active != null && active.getPrototype() == this ? active : this;
        }
    }

    public static void initLocalHelpers(Context cx, ScriptableObject scope) {
        NativeWith.init(scope, false);
        NativeCall.init(scope, false);
        NativeScript.init(cx, scope, false);
        // Keep this helper lazy, as in Rhino's ordinary standard-library initialization.
        new LazilyLoadedCtor(scope, "Continuation", "org.mozilla.javascript.NativeContinuation", false, true);
    }
}
