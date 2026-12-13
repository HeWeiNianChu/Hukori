package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriInputPeer;
interface IHukoriScreenPeer {
    void configure(String configuration);
    String capture(String query);
    byte[] read(String handle, int offset);
    void release(String handle);
    String input(String request);
    IHukoriInputPeer getInputPeer();
}
