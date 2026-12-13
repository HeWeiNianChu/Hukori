-keep public class com.hewei.hukori.runtime.HukoriScriptApi { public *; }
-keep public class com.hewei.hukori.runtime.HukoriConsole { public *; }
-keep class org.mozilla.javascript.VMBridge { *; }
-keep class org.mozilla.javascript.jdk18.VMBridge_jdk18 { *; }
-keep class org.mozilla.javascript.** extends org.mozilla.javascript.Scriptable { *; }
-keepclassmembers class org.mozilla.javascript.** { public protected *; }
-keep class org.mvel2.optimizers.impl.refl.ReflectiveAccessorOptimizer { *; }
-keep class org.mvel2.optimizers.dynamic.DynamicOptimizer { *; }

# These names and descriptors are referenced from code generated after R8 ran.
-keep class org.mozilla.javascript.optimizer.Codegen { *; }
-keep interface org.mozilla.javascript.GeneratedClassLoader { *; }
-keep class org.mozilla.javascript.optimizer.OptRuntime { *; }
-keep class org.mozilla.javascript.optimizer.OptRuntime$* { *; }
-keep class org.mozilla.javascript.optimizer.Hukori* { *; }
-keep class org.mozilla.javascript.ScriptRuntime { public protected *; }
-keep class org.mozilla.javascript.ScriptRuntime$* { public protected *; }
-keep class org.mozilla.javascript.JSCode { *; }
-keep class org.mozilla.javascript.JSCode$* { *; }
-keep class org.mozilla.javascript.JSDescriptor { *; }
-keep class org.mozilla.javascript.JSDescriptor$* { *; }
-keep class org.mozilla.javascript.ScriptOrFn { *; }
-keep class org.mozilla.javascript.JSScript { *; }
-keep interface org.mozilla.javascript.Script { *; }
-keep class org.mozilla.javascript.optimizer.OptJSCode { *; }
-keep class org.mozilla.javascript.optimizer.OptJSCode$* { *; }
-keep class org.mozilla.javascript.optimizer.OptJSFunctionCode { *; }
-keep class org.mozilla.javascript.optimizer.OptJSScriptCode { *; }
-keep class org.mozilla.javascript.JavaScriptException { *; }
-keep class org.mozilla.javascript.EvaluatorException { *; }
-keep class org.mozilla.javascript.EcmaError { *; }
-keep class org.mozilla.javascript.Undefined { *; }
-keep class org.mozilla.javascript.NewLiteralStorage { *; }
-keep class org.mozilla.javascript.ES6Generator$YieldStarResult { *; }
-keep class org.mozilla.javascript.Ref { *; }
-keep interface org.mozilla.javascript.Callable { *; }
-keep interface org.mozilla.javascript.RegExpProxy { *; }
-keep public interface com.hewei.hukori.runtime.HukoriMemberInvoker { *; }
-keep interface org.mvel2.optimizers.HukoriMemberAccess$Read { *; }
-keep interface org.mvel2.optimizers.HukoriMemberAccess$Invocation { *; }
# Public engine diagnostics also allow exact-release owned-process validation.
-keep public class com.hewei.hukori.runtime.RhinoEngine { public *; }
-keep public class com.hewei.hukori.runtime.MvelEngine { public *; }
-keep public class com.hewei.hukori.runtime.RunToken { public *; }
-keep public class com.hewei.hukori.runtime.ScriptPerformance { public *; }
-keep public enum com.hewei.hukori.runtime.ScriptOptimization { *; }
-keep public enum com.hewei.hukori.runtime.ScriptTier { *; }
-keep public interface com.hewei.hukori.runtime.PreparedScript { *; }
-keep public interface com.hewei.hukori.runtime.ScriptEngine { *; }

# Android does not expose desktop JavaBeans. Every context installs its Android converter;
# the optional JavaToJSONConverters.BEAN converter is outside the supported bridge.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
# MVEL is called directly; the desktop JSR-223 service descriptor is excluded by the app.
-dontwarn javax.script.AbstractScriptEngine
-dontwarn javax.script.Compilable
-dontwarn javax.script.ScriptEngine
-dontwarn javax.script.ScriptEngineFactory

# Public JSON boundary used by preview and separately installed instrumentation.
# The implementation behind this small interface remains optimized/obfuscated.
-keep public class com.hewei.hukori.runtime.RuntimeSession {
    public <init>(java.lang.Object);
    public java.lang.String execute(java.lang.String);
    public void configure(java.lang.String);
    public java.lang.String recordsJson();
    public void cancel(java.lang.String);
    public void close();
}

# ScriptRuntime resolves these exact names through Kit.classOrNull, which R8 cannot infer.
-keep,allowoptimization class org.mozilla.javascript.Context
-keep,allowoptimization class org.mozilla.javascript.ContextFactory
-keep,allowoptimization interface org.mozilla.javascript.Function
-keep,allowoptimization interface org.mozilla.javascript.Scriptable
-keep,allowoptimization class org.mozilla.javascript.JavaAdapter { public *; }
-keep,allowoptimization class org.mozilla.javascript.Interpreter { public <init>(); }

-keep public class com.hewei.hukori.runtime.ShortXBridge { public *; }
-keep public class com.hewei.hukori.runtime.*Handle { public *; }
-keep class com.hewei.hukori.runtime.rhino.** { *; }
-keep public class com.hewei.hukori.runtime.HukoriHookParam { public *; }
-keep class com.hewei.hukori.runtime.AndroidVirtualMethod$Native { *; }

-keep public class com.hewei.hukori.runtime.HukoriVariablesApi { public *; }
-keep public class com.hewei.hukori.model.VariableInfo { public *; }

-keep public class com.hewei.hukori.runtime.RemoteVariablesApi { public *; }

-keep public class com.hewei.hukori.model.DictionaryMapView { public *; }
-keep public class com.hewei.hukori.model.DictionaryListView { public *; }

-keep public class com.hewei.hukori.runtime.ScreenApi { public *; }

# Standard Java stream subclasses are exposed by the Rhino file bridge.
-keep class com.hewei.hukori.files.RemoteStreams$* { public *; }
-keep public class com.hewei.hukori.files.FileManager { public *; }
-keep public interface com.hewei.hukori.files.FileManager$Launcher { *; }

# Owned Release probes exercise the same installed-path boundary as the module.
-keep class com.hewei.hukori.runtime.HukoriNativeMethodLibrary {
    public static com.hewei.hukori.runtime.HukoriNativeMethodLibrary INSTANCE;
    public void configureInstalled(java.lang.String);
    public void configureApplication(java.lang.String,kotlin.jvm.functions.Function0);
    public void releasePreparation();
    public void load();
    public void checkReload(java.lang.String);
}

# Verify copied default-method dispatch using only probe-owned classes on ART.
-keep class com.hewei.hukori.runtime.AndroidVirtualMethod {
    public static com.hewei.hukori.runtime.AndroidVirtualMethod INSTANCE;
    public java.lang.reflect.Method resolve(java.lang.Class,java.lang.reflect.Method);
    public long identity(java.lang.reflect.Method);
}

# Exact JNI symbols are packaged in the existing module-owned method lookup library.
-keep class com.hewei.hukori.runtime.HukoriSensorNative { native <methods>; }
