package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriShell;
import com.hewei.hukori.ipc.IHukoriExecutionListener;
import com.hewei.hukori.ipc.IHukoriStoreListener;
import com.hewei.hukori.ipc.IHukoriHookPeer;
import com.hewei.hukori.ipc.IHukoriRuntimeLifecycle;
import com.hewei.hukori.ipc.IHukoriDialogHost;
import com.hewei.hukori.ipc.IHukoriNotificationHost;
import com.hewei.hukori.ipc.IHukoriPickResult;
import com.hewei.hukori.ipc.IHukoriScreenshotHost;
import com.hewei.hukori.ipc.IHukoriScreenshotResult;
import com.hewei.hukori.ipc.IHukoriSystemBarHost;
import android.os.ParcelFileDescriptor;
import android.net.Network;
import com.hewei.hukori.ipc.IHukoriExternalReceipt;
import com.hewei.hukori.ipc.IHukoriPanelHost;
import com.hewei.hukori.ipc.IHukoriNetworkHost;
import com.hewei.hukori.ipc.IHukoriApplicationDirectory;
import com.hewei.hukori.ipc.IHukoriDirectoryObserver;
interface IHukoriRuntime {
    String getState();
    String getRecords();
    void updateRules(String snapshot);
    String run(String ruleId);
    void cancel(String executionId);
    oneway void submit(String event);
    String getSnapshot();
    String executeDraft(String definition);
    void attachShell(IHukoriShell shell);
    void systemUiHeartbeat();
    void attachInjectedShell(IHukoriShell shell);
    // Append-only ABI: old loaded modules still support the original methods.
    int getProtocolVersion();
    String getExecutionRecords(in String[] executionIds);
    void registerExecutionListener(IHukoriExecutionListener listener);
    void unregisterExecutionListener(IHukoriExecutionListener listener);
    byte[] getHookPage(in byte[] request);
    oneway void submitBatch(in byte[] events);
    String executeStoredDraft(String id);
    void registerHookListener(IHukoriStoreListener listener);
    void unregisterHookListener(IHukoriStoreListener listener);
    IHukoriHookPeer connectHookPeer(IBinder lifetime);
    void registerLifecycleListener(IHukoriRuntimeLifecycle listener);
    void unregisterLifecycleListener(IHukoriRuntimeLifecycle listener);
    void detachInjectedShell(IHukoriShell shell);
    String getExecutionOutput(String executionId, int offset);
    String getDeviceCapabilityState();
    void attachDialogHost(IHukoriDialogHost host);
    void detachDialogHost(IHukoriDialogHost host);
    String getDialogHostState();
    void attachNotificationHost(IHukoriNotificationHost host);
    void detachNotificationHost(IHukoriNotificationHost host);
    void notificationAppReady();
    String notificationCallback(String key, String token, String action, String reply);
    String startInputPick(String request, IHukoriPickResult callback);
    void cancelInputPick(String requestId);
    void attachScreenshotHost(IHukoriScreenshotHost host, boolean application);
    void detachScreenshotHost(IHukoriScreenshotHost host, boolean application);
    String getScreenshotHostState(boolean application);
    String selectScreenshotArea(String configuration, IHukoriScreenshotResult callback);
    void cancelScreenshotSelection(String requestId);
    ParcelFileDescriptor openScreenshotArtifact(String requestId);
    String getRuntimeWindowState(String query);
    void attachSystemBarHost(IHukoriSystemBarHost host);
    void detachSystemBarHost(IHukoriSystemBarHost host);
    // Manager-authenticated external ingress, separate from native Hook peer events.
    void submitExternal(String event, IHukoriExternalReceipt receipt);
    String getActiveExternalOccurrences();
    void attachPanelHost(IHukoriPanelHost host);
    void detachPanelHost(IHukoriPanelHost host);
    String getNotificationHideRules();
    String restoreNotificationHideRules(String hideId, boolean all);
    // Append-only manager metadata query; never returns WifiConfiguration or credentials.
    String getSavedWifiNetworks();
    // Protocol 56: manager-only recording controls, appended after protocol 55 WiFi metadata.
    String gestureControl(String request);
    // v57: append-only network peer ABI. Identity is authenticated by the runtime.
    void attachNetworkPeer(IHukoriNetworkHost host);
    void detachNetworkPeer(IHukoriNetworkHost host);
    IHukoriNetworkHost getNetworkPeer();
    oneway void networkBackendChanged();
    // Protocol 60: manager-authenticated, bounded native selectors. Capture belongs to the callback Binder.
    String queryShortcuts(String packageName, int userId, boolean pinnedOnly);
    String startCapabilityCapture(String request, IHukoriPickResult callback);
    void cancelCapabilityCapture(String requestId);
    // Protocol 63: authenticated SystemUI caller's default network, including blocked networks.
    // UID comes from Binder identity in the runtime; userId is only a foreground-user guard.
    Network getTileDefaultNetwork(int userId);
    // Protocol 64: explicit foreground-user software OR hardware privacy, microphone/camera only.
    boolean getTileSensorBlocked(int userId, int sensorId);
    // Protocol 65: initialized ColorDisplayService activation on its original user-switch queue.
    boolean getTileColorActivated(int userId, boolean reduceBrightColors);
    // Protocol 66: foreground-user guarded committed phone data snapshot.
    int[] getTileMobileData(int userId);
    int getTileActiveSubscription(int userId);
    // Protocol 68. The directory is read-only and bound to the authenticated manager.
    IHukoriApplicationDirectory openApplicationDirectory(IHukoriDirectoryObserver observer);
}
