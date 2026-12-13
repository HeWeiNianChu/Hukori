package com.hewei.hukori.validation;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Application;
import android.app.UiAutomation;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.app.KeyguardManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.*;

/** Actual system action to the production chooser, using only generated owned content. */
final class CapabilityShareSystemChecks {
    static final String SCOPE="owned-share-system-v1";
    static final String MIME="application/x-hukori-capability-hewei-check";
    final CapabilityTextSystemChecks.Run r;
    final Uri endpoint=Uri.parse("content://com.hewei.hukori.share-content");
    final LinkedHashMap<String,Uri> owned=new LinkedHashMap<>();
    final LinkedHashMap<String,String> payloads=new LinkedHashMap<>();
    final CountDownLatch destroyed=new CountDownLatch(1);
    Activity activity;UiAutomation automation;
    boolean callbackRegistered,callbackRemoved,activityDestroyed,automationReturnedToInstrumentation,chooserPending,sourceMutationUnknown;
    String currentTitle, currentText, observedChooserMarker;
    String returnPackage="com.hewei.hukori";
    boolean backgroundCase;
    final Application.ActivityLifecycleCallbacks callback=new Application.ActivityLifecycleCallbacks(){
        public void onActivityCreated(Activity a,Bundle b){}public void onActivityStarted(Activity a){}
        public void onActivityResumed(Activity a){}public void onActivityPaused(Activity a){}
        public void onActivityStopped(Activity a){}public void onActivitySaveInstanceState(Activity a,Bundle b){}
        public void onActivityDestroyed(Activity a){if(a==activity)destroyed.countDown();}
    };
    CapabilityShareSystemChecks(CapabilityTextSystemChecks.Run run){r=run;}
    File directory(){return new File(r.context.getCacheDir(),"hukori-outgoing-shares");}
    void state() throws Exception {r.report.put("ownedShare",object("activityCreated",activity!=null,"activityDestroyed",activityDestroyed,
        "callbackRegistered",callbackRegistered,"callbackRemoved",callbackRemoved,"automationCreated",automation!=null,
        "automationReturnedToInstrumentation",automationReturnedToInstrumentation,"sourceMutationUnknown",sourceMutationUnknown,"chooserPending",chooserPending,"pendingOwnedUris",new JSONArray(owned.keySet())));r.save();}
    static boolean windowEvent(AccessibilityEvent e){return e.getEventType()==AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        e.getEventType()==AccessibilityEvent.TYPE_WINDOWS_CHANGED || e.getEventType()==AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;}
    boolean window(boolean chooser){
        AccessibilityNodeInfo root=automation.getRootInActiveWindow();if(root==null)return false;
        ArrayList<AccessibilityNodeInfo> nodes=new ArrayList<>();
        try{
            String pkg=String.valueOf(root.getPackageName());
            if(!chooser)return returnPackage.equals(pkg);
            if(!"android".equals(pkg)&&!"com.android.intentresolver".equals(pkg))return false;
            // Android 16 ignores the chooser title for SEND. Bind the foreground
            // resolver to exact generated content/filenames, not its generic heading.
            ArrayList<String> markers=new ArrayList<>();markers.add(currentText);markers.addAll(payloads.keySet());
            for(String marker:markers){
                nodes.addAll(root.findAccessibilityNodeInfosByText(marker));
                for(AccessibilityNodeInfo node:nodes)if(node.isVisibleToUser()&&
                    (marker.contentEquals(node.getText()==null?"":node.getText())||marker.contentEquals(node.getContentDescription()==null?"":node.getContentDescription()))){
                    observedChooserMarker=marker;return true;
                }
                for(AccessibilityNodeInfo node:nodes)node.recycle();nodes.clear();
            }
            return false;
        }finally{for(AccessibilityNodeInfo node:nodes)node.recycle();root.recycle();}
    }
    String currentPackage(){
        AccessibilityNodeInfo root=automation.getRootInActiveWindow();if(root==null)return "";
        try{return String.valueOf(root.getPackageName());}finally{root.recycle();}
    }
    void moveOwnedTaskToBackground() throws Exception {
        check(window(false),"Owned manager is not foreground before background case");
        AccessibilityEvent event=automation.executeAndWaitForEvent(()->r.runner.runOnMainSync(()->{
            check(!activity.isInMultiWindowMode(),"Background case requires a fullscreen owned task");
            check(activity.moveTaskToBack(true),"Owned task refused background move");
        }),e->{String pkg=currentPackage();return windowEvent(e)&&!pkg.isEmpty()&&!"com.hewei.hukori".equals(pkg)&&!"com.android.systemui".equals(pkg);},5000);
        try{
            returnPackage=currentPackage();check(!returnPackage.isEmpty()&&!"com.hewei.hukori".equals(returnPackage),"Manager remains foreground");
            r.runner.runOnMainSync(()->check(!activity.hasWindowFocus(),"Owned activity retained window focus"));
            check(r.context.getSystemService(PowerManager.class).isInteractive()&&!r.context.getSystemService(KeyguardManager.class).isKeyguardLocked(),"Background baseline is locked or asleep");
            backgroundCase=true;r.report.put("shareBackground",object("ownedTaskMoved",true,"managerWindowFocused",false,"returnPackage",returnPackage));r.save();
        }finally{event.recycle();}
    }
    void cancelChooser() throws Exception {
        if(!chooserPending)return;
        check(window(true),"Current window is not the exact owned chooser; no global back sent");
        AccessibilityEvent event=automation.executeAndWaitForEvent(()->check(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK),"Owned chooser back rejected"),
            e->windowEvent(e)&&window(false),5000);
        try{check(window(false),"Owned chooser dismissal not observed");chooserPending=false;state();}finally{event.recycle();}
    }
    Uri source(String name,String text) throws Exception {
        Bundle values=new Bundle();values.putString("name",name);values.putString("mime",MIME);
        payloads.put(name,text);sourceMutationUnknown=true;state();
        Bundle result=r.context.getContentResolver().call(endpoint,"reserve",null,values);
        check(result!=null&&result.getString("uri")!=null,"No owned source URI");Uri uri=Uri.parse(result.getString("uri"));
        check(endpoint.getAuthority().equals(uri.getAuthority())&&uri.getLastPathSegment().matches("[0-9a-f-]{36}"),"Wrong owned URI");
        owned.put(uri.toString(),uri);sourceMutationUnknown=false;state();
        ParcelFileDescriptor fd=r.context.getContentResolver().openFileDescriptor(uri,"w");check(fd!=null,"No owned source writer");
        try(ParcelFileDescriptor.AutoCloseOutputStream output=new ParcelFileDescriptor.AutoCloseOutputStream(fd)){output.write(text.getBytes(StandardCharsets.UTF_8));}
        r.context.getContentResolver().call(endpoint,"commit",uri.toString(),null);return uri;
    }
    JSONArray collectOwned() throws Exception {
        File[] files=directory().listFiles();check(files!=null&&files.length<=256,"Unbounded or missing share inventory");
        JSONArray found=new JSONArray();
        for(File meta:files){
            if(!meta.getName().matches("[0-9a-f-]{36}\\.json"))continue;
            check(meta.length()<=4096,"Share metadata exceeds reviewed bound");
            JSONObject value=new JSONObject(new String(Files.readAllBytes(meta.toPath()),StandardCharsets.UTF_8));
            String name=value.optString("name");String payload=payloads.get(name);if(payload==null)continue;
            String id=meta.getName().substring(0,36);File bytes=new File(directory(),id);
            check(bytes.isFile()&&bytes.length()<=512,"Owned share bytes missing or oversized");
            check(payload.equals(new String(Files.readAllBytes(bytes.toPath()),StandardCharsets.UTF_8)),"Owned share source/copy changed");
            Uri uri=Uri.withAppendedPath(endpoint,id);owned.put(uri.toString(),uri);
            found.put(object("uri",uri.toString(),"name",name,"bytes",bytes.length(),"ready",value.getBoolean("ready"),"mime",value.getString("mime")));
        }
        state();return found;
    }
    void releaseOwned() throws Exception {
        ArrayList<Throwable> errors=new ArrayList<>();
        for(Uri uri:new ArrayList<>(owned.values()))try{
            r.context.getContentResolver().call(endpoint,"release",uri.toString(),null);
            String id=uri.getLastPathSegment();check(!new File(directory(),id).exists()&&!new File(directory(),id+".json").exists(),"Owned release incomplete");
            owned.remove(uri.toString());
        }catch(Throwable error){errors.add(error);}
        state();if(!errors.isEmpty()){Exception error=new Exception("Owned share release incomplete");for(Throwable e:errors)error.addSuppressed(e);throw error;}
    }
    void run() throws Exception {
        Application app=(Application)r.context.getApplicationContext();app.registerActivityLifecycleCallbacks(callback);callbackRegistered=true;state();
        activity=r.runner.startActivitySync(new Intent().setClassName("com.hewei.hukori","com.hewei.hukori.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        check(r.context.getSystemService(PowerManager.class).isInteractive()&&!r.context.getSystemService(KeyguardManager.class).isKeyguardLocked(),"Share fixture needs unlocked foreground");
        automation=r.runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);state();check(window(false),"Owned manager is not foreground");
        for(int count=0;count<=2;count++){
            if(count==2)moveOwnedTaskToBackground();
            String name="share-system-"+count;ArrayList<Uri> inputs=new ArrayList<>();
            for(int i=0;i<count;i++)inputs.add(source("hukori-share-"+r.runId+"-"+count+"-"+i+".txt",r.runId+"/"+count+"/"+i));
            StringBuilder attachments=new StringBuilder();for(Uri uri:inputs){if(attachments.length()>0)attachments.append('\n');attachments.append(uri);}
            currentTitle="Hukori "+r.runId+" "+count;currentText=currentTitle;observedChooserMarker=null;final int expected=count;JSONObject[] result={null};
            chooserPending=true;state();
            AccessibilityEvent event;
            try{event=automation.executeAndWaitForEvent(()->{try{
                JSONObject rule=r.ownedRule(name,array(node("system.content.share","capShare","text",currentText,"attachments",attachments.toString(),"mimeType",expected==0?"text/plain":MIME,"title",currentTitle),
                    r.expression("capShareCount","capShare['attachmentCount']"),r.expression("capShareSubmitted","capShare['status'] == 'SUBMITTED'")),new JSONArray());
                result[0]=r.ownedTerminal(r.submitOwned(rule));
                r.report.put("lastShareExecution",result[0]);r.save();
                check("SUCCESS".equals(result[0].getString("status")),"Actual share execution failed: "+result[0]);
            }catch(Throwable error){throw new IllegalStateException("Actual share action failed",error);}},e->windowEvent(e)&&window(true),7000);
            }catch(TimeoutException timeout){throw new TimeoutException("Exact owned chooser was not observed; actual action is preserved in lastShareExecution");}
            try{
                check(result[0]!=null&&Integer.toString(expected).equals(r.output(result[0],"capShareCount"))&&"true".equals(r.output(result[0],"capShareSubmitted")),"Wrong submitted share output");
                check(window(true),"Exact owned chooser absent");
            }finally{event.recycle();}
            JSONArray files=count==0?new JSONArray():collectOwned();check(files.length()==count*2,"Missing source/copy or unexpected owned import");
            for(Uri uri:inputs){File source=new File(directory(),uri.getLastPathSegment());check(source.isFile(),"Original owned source removed");}
            cancelChooser();releaseOwned();payloads.clear();
            r.controlRow(name,object("record",result[0],"attachmentCount",count,"chooserObserved",true,"chooserCancelled",true,
                "ownedSourceAndCopies",files,"allOwnedLeasesReleased",true,"receiverConsumptionClaimed",false,"managerInBackground",backgroundCase,"ownedChooserMarker",observedChooserMarker));
        }
    }
    void cleanup() throws Exception {
        ArrayList<Throwable> errors=new ArrayList<>();
        if(chooserPending&&automation!=null)try{cancelChooser();}catch(Throwable e){errors.add(e);}
        if(!payloads.isEmpty())try{collectOwned();}catch(Throwable e){errors.add(e);}
        try{releaseOwned();}catch(Throwable e){errors.add(e);}
        if(activity!=null)try{r.runner.runOnMainSync(()->activity.finish());check(destroyed.await(5,TimeUnit.SECONDS),"Owned share activity not destroyed");activityDestroyed=true;}catch(Throwable e){errors.add(e);}
        if(callbackRegistered)try{((Application)r.context.getApplicationContext()).unregisterActivityLifecycleCallbacks(callback);callbackRemoved=true;}catch(Throwable e){errors.add(e);}
        if(automation!=null)try{automation.setOnAccessibilityEventListener(null);automationReturnedToInstrumentation=true;}catch(Throwable e){errors.add(e);}
        // Instrumentation owns UiAutomation: finish() disconnects it. Host must prove instrumentation/process exit.
        state();if(!errors.isEmpty()){Exception error=new Exception("Share fixture cleanup incomplete");for(Throwable e:errors)error.addSuppressed(e);throw error;}
    }
    boolean cleaned(){return !sourceMutationUnknown&&!chooserPending&&owned.isEmpty()&&(activity==null||activityDestroyed)&&(!callbackRegistered||callbackRemoved)&&(automation==null||automationReturnedToInstrumentation);}
}
