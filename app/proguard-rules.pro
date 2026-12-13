-keep class com.hewei.hukori.hook.HukoriModule { *; }
-keep class com.hewei.hukori.ipc.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

# The Release instrumentation is a separate DEX consumer of this read-only client.
# Keep only the exercised boundary: R8 may optimize implementations but must retain
# the signatures the test APK calls. Keep library entry points individually below, never whole runtime/UI packages.
-keep,allowoptimization class com.hewei.hukori.data.ApplicationDirectory {
    public <init>(int);
    public kotlinx.coroutines.flow.StateFlow getSnapshots();
    public kotlinx.coroutines.flow.StateFlow getProfiles();
    public com.hewei.hukori.data.ApplicationDirectory$Connection connection();
    public kotlinx.coroutines.flow.StateFlow view(com.hewei.hukori.ipc.ApplicationDirectoryWire$Profile, boolean);
    public *** request(boolean);
    public void close();
}
-keep,allowoptimization class com.hewei.hukori.data.ApplicationDirectory$Connection {
    public *** activate();
    public void attach(com.hewei.hukori.ipc.IHukoriRuntime);
    public void release();
}
-keep,allowoptimization class com.hewei.hukori.runtime.InstalledApplicationCatalog$Snapshot {
    public boolean getReady();
    public boolean getModulesReady();
    public long getRevision();
    public java.lang.Throwable getFailure();
    public java.util.List getEntries();
    public java.util.List search(java.lang.String);
}
-keep,allowoptimization class com.hewei.hukori.runtime.InstalledApplicationCatalog$Entry {
    public com.hewei.hukori.model.InstalledApplication getApplication();
}
-keep,allowoptimization class com.hewei.hukori.model.InstalledApplication {
    public java.lang.String getPackageName();
    public int getUserId();
    public com.hewei.hukori.model.ApplicationProfileKey getProfile();
}
-keep,allowoptimization class com.hewei.hukori.model.ApplicationProfileKey {
    public java.lang.String getDirectory();
}

# These calls originate in a separate Release test DEX and are invisible to the
# product reachability analysis. Retain the exact exercised entry points, including
# compiler-generated suspend helpers. Ordinary implementation bodies stay optimized.
-keep,allowoptimization class com.hewei.hukori.store.SearchIndex {
    public static com.hewei.hukori.store.SearchIndex INSTANCE;
    public java.lang.String fold(java.lang.String);
}
-keep,allowoptimization class kotlin.ResultKt {
    public static void throwOnFailure(java.lang.Object);
}
-keep,allowoptimization class kotlin.coroutines.intrinsics.IntrinsicsKt { }
-keep,allowoptimization class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsKt {
    public static java.lang.Object getCOROUTINE_SUSPENDED();
}
-keep,allowoptimization class kotlin.coroutines.jvm.internal.Boxing {
    public static java.lang.Boolean boxBoolean(boolean);
}
# Separate test DEX files generate subclasses of this library class. Preserve the
# virtual ABI as well as direct calls: prototype reordering or invokeSuspend
# specialization in the product cannot account for those external overrides.
-keep class kotlin.coroutines.jvm.internal.BaseContinuationImpl {
    public kotlin.coroutines.Continuation create(kotlin.coroutines.Continuation);
    public kotlin.coroutines.Continuation create(java.lang.Object, kotlin.coroutines.Continuation);
    protected abstract java.lang.Object invokeSuspend(java.lang.Object);
}
# Coroutines 1.11.0 uses runBlockingK for Kotlin callers (the Java entry is separate).
-keep,allowoptimization class kotlinx.coroutines.BuildersKt {
    public static java.lang.Object runBlockingK$default(kotlin.coroutines.CoroutineContext, kotlin.jvm.functions.Function2, int, java.lang.Object);
}
-keep,allowoptimization class kotlinx.coroutines.CompletableDeferredKt {
    public static kotlinx.coroutines.CompletableDeferred CompletableDeferred$default(kotlinx.coroutines.Job, int, java.lang.Object);
}
-keep,allowoptimization interface kotlinx.coroutines.CompletableDeferred {
    public boolean complete(java.lang.Object);
}
-keep,allowoptimization interface kotlinx.coroutines.Deferred {
    public java.lang.Object await(kotlin.coroutines.Continuation);
}
-keep,allowoptimization interface kotlinx.coroutines.Job {
    public void cancel(java.util.concurrent.CancellationException);
}
-keep,allowoptimization class kotlinx.coroutines.TimeoutKt {
    public static java.lang.Object withTimeout(long, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
}
-keep,allowoptimization class kotlinx.coroutines.flow.FlowKt {
    public static java.lang.Object first(kotlinx.coroutines.flow.Flow, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
}
