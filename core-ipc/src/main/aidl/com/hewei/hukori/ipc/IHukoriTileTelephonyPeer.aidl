package com.hewei.hukori.ipc;
// Protocol 66: only the authenticated system runtime may call the phone process.
// [active subscription, overall enabled 0/1]; [-1, -1] means no active subscription.
interface IHukoriTileTelephonyPeer {
    int[] read();
    // Protocol 67: active subscription only; does not require initialized data settings.
    int readActiveSubscription();
}
