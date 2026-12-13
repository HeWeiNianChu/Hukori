package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriStoreListener;
import com.hewei.hukori.ipc.IHukoriRuntimeLifecycle;
import com.hewei.hukori.ipc.IHukoriScreenPeer;
import com.hewei.hukori.ipc.IHukoriTileTelephonyPeer;
interface IHukoriHookPeer {
    byte[] getPlan(in byte[] request);
    void registerListener(IHukoriStoreListener listener);
    oneway void submit(in byte[] events);
    oneway void reportErrors(in String[] ruleIds, in String[] messages);
    int getProtocolVersion();
    void close();
    void registerLifecycleListener(IHukoriRuntimeLifecycle listener);
    byte[] variables(in byte[] request);
    void attachScreen(IHukoriScreenPeer peer);
    oneway void screenChanged(int displayId, int windowId, String sourceId, String text);
    // Retired protocol-42 transactions: preserve numbers and wire shapes. Never reuse.
    byte[] reserved11(IBinder ignored);
    void reserved12(IBinder ignored);
    void reserved13(in byte[] ignored);
    byte[] getContextMenuPlan(String packageName);
    // Protocol 54: an acknowledgement identifies the plan actually installed by the peer.
    oneway void reportSources(long planRevision, int userId, in String[] ownerIds, in long[] ownerRevisions, in String[] messages);
    oneway void reportContextMenuFailure(long catalogRevision, int userId, String message);
    // Protocol 66: an endpoint borrowed only for this authenticated phone session.
    void attachTileTelephony(IHukoriTileTelephonyPeer peer);
}
