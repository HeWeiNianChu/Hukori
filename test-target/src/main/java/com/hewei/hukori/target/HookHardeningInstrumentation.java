package com.hewei.hukori.target;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import org.json.JSONObject;

/** One owned process; execution and completion use a callable, never status polling. */
public final class HookHardeningInstrumentation extends Instrumentation {
    private String runId;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        runId=args==null?null:args.getString("runId");
        if(runId==null||!runId.matches("[a-z0-9-]{1,64}"))runId="invalid-run-id";
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
            try { write(new JSONObject().put("passed",false).put("uncaughtThread",thread.getName())
                    .put("error",android.util.Log.getStackTraceString(error)),"-uncaught"); }
            catch(Throwable ignored) { }
            // Exclusively owned test process: do not invoke RuntimeInit's system crash reporter.
            System.exit(1);
        });
        start();
    }

    @Override public void onStart() {
        JSONObject result=new JSONObject();
        boolean passed=false;
        try {
            if("invalid-run-id".equals(runId))throw new IllegalArgumentException("runId required");
            Function<android.content.Context,String> runner=HookFixture.hardeningRunner;
            if(runner==null)throw new IllegalStateException("hardening runner missing: "+HookFixture.hardeningStartupError);
            result=new JSONObject(runner.apply(getTargetContext()));
            passed=result.getBoolean("passed");
        } catch(Throwable error) {
            try { result.put("passed",false).put("error",android.util.Log.getStackTraceString(error)); }
            catch(Throwable ignored) { }
        } finally {
            // The module separately retains its verifier if handles or workers failed to retire.
            HookFixture.hardeningRunner=null;
            HookFixture.hardeningStartupError=null;
        }
        Bundle status=new Bundle();
        try { result.put("runId",runId);write(result,""); }
        catch(Throwable error) {
            passed=false;
            status.putString("reportWriteError",android.util.Log.getStackTraceString(error));
        }
        status.putString("stream","HUKORI_OWNED_HOOK_HARDENING passed="+passed+" runId="+runId);
        finish(passed?Activity.RESULT_OK:Activity.RESULT_CANCELED,status);
    }

    private void write(JSONObject result,String suffix) throws Exception {
        File output=new File(getTargetContext().getFilesDir(),"owned-hook-"+runId+suffix+".json");
        AtomicFile atomic=new AtomicFile(output);
        FileOutputStream stream=atomic.startWrite();
        try {
            stream.write(result.toString().getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
            atomic.finishWrite(stream);
        } catch(Exception error) {
            atomic.failWrite(stream);
            throw error;
        }
    }
}
