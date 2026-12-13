package com.android.server.telecom;

/** Inert layouts for reflection/loader tests; the scanner is explicitly simulated. */
public class TelecomLoaderService {
    public static class TelecomServiceConnection {
        public void onServiceConnected(android.content.ComponentName name, android.os.IBinder binder) {}
    }
    public static class LoaderServiceConnection {
        public void onServiceConnected(android.content.ComponentName name, android.os.IBinder binder) {}
    }
}
