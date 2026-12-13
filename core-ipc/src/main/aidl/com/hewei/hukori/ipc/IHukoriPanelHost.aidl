package com.hewei.hukori.ipc;
interface IHukoriPanelHost {
    String read(int userId);
    String control(int userId, String provider, long session);
    // Register an opaque, one-notification replay token before any SystemUI delivery.
    void prepareReplay(int userId, String key, long postTime, String token);
    void cancelReplay(String token);
    int readTile(int userId, String tileSpec);
    void clickTile(int userId, String tileSpec);
}
