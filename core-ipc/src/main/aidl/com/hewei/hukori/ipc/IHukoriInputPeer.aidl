package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriInputResult;
interface IHukoriInputPeer {
    oneway void execute(String requestId, String payload, IHukoriInputResult callback);
    oneway void cancel(String requestId);
}
