package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.Debug;
import com.hewei.hukori.runtime.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Uses only Java/public release boundaries: test-only Kotlin helpers can be removed by app R8. */
public final class SettingsScriptChecks {
    private static String digest(String text) throws Exception {
        byte[] bytes=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder value=new StringBuilder();for(byte b:bytes)value.append(String.format(Locale.ROOT,"%02x",b));return value.toString();
    }
    public static void run(Instrumentation runner,Bundle args) {
        JSONObject report=new JSONObject(); JSONArray samples=new JSONArray();
        File output=new File(runner.getTargetContext().getExternalFilesDir(null),"settings-"+System.currentTimeMillis()+".json");
        AutoCloseable engine=null;PreparedScript prepared=null;
        try {
            if(!runner.getTargetContext().getPackageName().equals("com.hewei.hukori.immersive.editorcheck"))throw new IllegalStateException("Requires owned isolated package");
            String language=args.getString("language","JS");boolean accelerated="true".equals(args.getString("accelerated","false"));
            int count=Integer.parseInt(args.getString("samples","30"));if(count<1||count>40)throw new IllegalArgumentException("samples");
            String source;
            try(InputStream input=runner.getContext().getAssets().open("settings-original/settings."+(language.equals("JS")?"js":"mvel"));ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
                byte[] block=new byte[4096];int n;while((n=input.read(block))!=-1)bytes.write(block,0,n);source=new String(bytes.toByteArray(),StandardCharsets.UTF_8);
            }
            report.put("language",language).put("accelerated",accelerated).put("samples",samples)
                .put("uid",android.os.Process.myUid()).put("pid",android.os.Process.myPid()).put("process",android.app.Application.getProcessName())
                .put("sdk",android.os.Build.VERSION.SDK_INT).put("sourceSha256",digest(source)).put("sourceLength",source.length())
                .put("debuggable",(runner.getTargetContext().getApplicationInfo().flags&android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0);
            long started=System.nanoTime();RhinoEngine js=language.equals("JS")?new RhinoEngine():null;MvelEngine mvel=js==null?new MvelEngine():null;
            engine=js!=null?js:mvel;long initialized=System.nanoTime();prepared=js!=null?js.prepare(source):mvel.prepare(source);long compiled=System.nanoTime();
            report.put("engineInitNs",initialized-started).put("prepareNs",compiled-initialized);
            Map<String,Object> bindings=Collections.singletonMap("context",runner.getTargetContext().getApplicationContext());
            for(int index=0;index<count;index++) {
                RunToken token=new RunToken(accelerated);token.setDeadlineNanos(System.nanoTime()+TimeUnit.SECONDS.toNanos(15));
                long start=System.nanoTime();if(js!=null)js.prepareEnvironment(token);long environment=System.nanoTime();long cpu=Debug.threadCpuTimeNanos();
                Object result=prepared.execute(bindings,token);long endCpu=Debug.threadCpuTimeNanos();long end=System.nanoTime();String text=String.valueOf(result);
                if(!text.contains("Secure")||!text.contains("Global")||text.length()<=100)throw new AssertionError("Missing Settings output");
                int lines=0;for(int i=0;i<text.length();i++)if(text.charAt(i)=='\n')lines++;
                samples.put(new JSONObject().put("index",index).put("environmentNs",environment-start).put("executionNs",end-environment)
                    .put("cpuNs",endCpu-cpu).put("invocationNs",end-start).put("outputLength",text.length()).put("outputLines",lines).put("outputSha256",digest(text)));
            }
            JSONArray diagnostics=new JSONArray();for(Object item:js!=null?js.diagnostics():mvel.diagnostics())diagnostics.put(item.toString());
            report.put("diagnostics",diagnostics).put("passed",true);
        } catch(Throwable error) {try {report.put("passed",false).put("error",android.util.Log.getStackTraceString(error));}catch(JSONException ignored){}}
        finally {
            try {if(prepared!=null)prepared.close();if(engine!=null)engine.close();}catch(Throwable error){try{report.put("passed",false).put("closeError",error.toString());}catch(JSONException ignored){}}
            try(FileOutputStream file=new FileOutputStream(output)){file.write(report.toString(2).getBytes(StandardCharsets.UTF_8));}catch(Exception ignored){}
            Bundle result=new Bundle();result.putString("path",output.getAbsolutePath());result.putString("summary",report.toString());
            runner.finish(report.optBoolean("passed")?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
        }
    }
}
