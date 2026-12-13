package com.hewei.hukori.ipc;
interface IHukoriNotificationHost {
    String exchange(int userId, String request, IBinder gate);
}
