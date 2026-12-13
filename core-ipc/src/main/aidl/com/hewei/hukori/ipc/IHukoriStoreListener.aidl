package com.hewei.hukori.ipc;
oneway interface IHukoriStoreListener {
    void onStoreChanged(int userId, long generation);
}
