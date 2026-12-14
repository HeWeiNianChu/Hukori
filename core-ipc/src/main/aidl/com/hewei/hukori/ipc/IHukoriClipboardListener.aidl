package com.hewei.hukori.ipc;
/** Independent from the rule-store generation. No clipboard contents are broadcast. */
oneway interface IHukoriClipboardListener {
    void onClipboardChanged(long generation);
}
