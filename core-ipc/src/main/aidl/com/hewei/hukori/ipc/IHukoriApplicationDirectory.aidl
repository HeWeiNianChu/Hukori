package com.hewei.hukori.ipc;
import android.os.Bundle;
interface IHukoriApplicationDirectory {
    Bundle profiles();
    Bundle page(long userSerial, long expectedRevision, int offset, String query, boolean modules);
    void close();
    Bundle components(long userSerial, long expectedRevision, String packageName, int kind, int offset);
    byte[] icon(long userSerial, long expectedRevision, String packageName);
}
