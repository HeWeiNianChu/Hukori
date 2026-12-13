package com.hewei.hukori.target;

import android.app.Service;
import android.content.Intent;
import android.os.*;

public final class HookWorkerService extends Service {
    @Override public IBinder onBind(Intent intent) {
        return new Binder() {
            @Override protected boolean onTransact(int code,Parcel data,Parcel reply,int flags) {
                if(code!=IBinder.FIRST_CALL_TRANSACTION || Binder.getCallingUid()!=android.os.Process.myUid()) return false;
                reply.writeNoException();reply.writeString(HookFixture.report);return true;
            }
        };
    }
}
