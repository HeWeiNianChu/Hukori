package com.hewei.hukori.target;

import android.app.*;
import android.content.*;
import android.os.*;
import org.json.*;
import java.io.*;
import java.util.concurrent.*;

public final class HookInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle args){super.onCreate(args);start();}
    @Override public void onStart(){
        JSONObject report=new JSONObject();final IBinder[] worker={null};CountDownLatch bound=new CountDownLatch(1);
        ServiceConnection connection=new ServiceConnection(){public void onServiceConnected(ComponentName n,IBinder b){worker[0]=b;bound.countDown();}public void onServiceDisconnected(ComponentName n){worker[0]=null;}};
        boolean connected=false;boolean passed=false;
        try{
            connected=getTargetContext().bindService(new Intent(getTargetContext(),HookWorkerService.class),connection,Context.BIND_AUTO_CREATE);
            if(!connected || !bound.await(10,TimeUnit.SECONDS))throw new IllegalStateException("worker bind failed");
            long deadline=SystemClock.elapsedRealtime()+60000;String child=null;
            while(SystemClock.elapsedRealtime()<deadline){
                Parcel data=Parcel.obtain(),reply=Parcel.obtain();try{if(worker[0].transact(IBinder.FIRST_CALL_TRANSACTION,data,reply,0)){reply.readException();child=reply.readString();}}finally{data.recycle();reply.recycle();}
                if(child!=null && HookFixture.report!=null)break;Thread.sleep(100);
            }
            if(child==null || HookFixture.report==null)throw new IllegalStateException("Verification module not active in both target processes");
            JSONObject main=new JSONObject(HookFixture.report),sub=new JSONObject(child);report.put("main",main).put("worker",sub);
            passed=main.getBoolean("passed")&&sub.getBoolean("passed");
        }catch(Throwable e){try{report.put("error",android.util.Log.getStackTraceString(e));}catch(Exception ignored){}}
        finally{if(connected)getTargetContext().unbindService(connection);}
        try{report.put("passed",passed);File file=new File(getTargetContext().getExternalFilesDir(null),"hook-result.json");try(FileOutputStream output=new FileOutputStream(file)){output.write(report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));output.getFD().sync();}}catch(Exception e){passed=false;}
        Bundle result=new Bundle();result.putString("stream","HUKORI_REAL_HOOK passed="+passed);finish(passed?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }
}
