package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriSpeechResult;
interface IHukoriSpeech {
    oneway void speak(String requestId, String configuration, IHukoriSpeechResult result);
    oneway void cancel(String requestId);
}
