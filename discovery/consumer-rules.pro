# Manifest entry and AIDL descriptor are external component identities.
-keep class com.hewei.hukori.discovery.DiscoveryService { public <init>(); }
-keep class com.hewei.hukori.discovery.IDiscovery { *; }
-keep class com.hewei.hukori.discovery.IDiscovery$Stub { *; }
-keep class com.hewei.hukori.discovery.IDiscovery$Stub$Proxy { *; }

-keep public class com.hewei.hukori.discovery.DexKitResolver {
    public <init>(java.lang.String);
    public java.lang.String resolve(java.lang.String,java.lang.String[],long);
    public void close();
    public boolean awaitClosed(long);
}

# Keep the module's native-loading boundary callable by the owned Release regression probe.
# This exposes no Android component or Binder endpoint.
-keep class com.hewei.hukori.discovery.DexKitNativeLibrary {
    public static com.hewei.hukori.discovery.DexKitNativeLibrary INSTANCE;
    public void configure(java.lang.String);
    public void load();
    public void checkReload(java.lang.String);
}
