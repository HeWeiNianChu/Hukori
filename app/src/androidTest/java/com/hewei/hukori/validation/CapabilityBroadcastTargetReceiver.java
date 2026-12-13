package com.hewei.hukori.validation;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Explicit destination owned by this test APK; deliberately preserves ordered result fields. */
public final class CapabilityBroadcastTargetReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) { }
}
