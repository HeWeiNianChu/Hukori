package com.hewei.hukori.ipc;
oneway interface IHukoriDirectoryObserver {
    // A negative serial invalidates the complete profile scope.
    void onInvalidated(long userSerial);
}
