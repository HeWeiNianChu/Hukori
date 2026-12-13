package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Application;
import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.FutureTask;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.ViewGroup;
import android.view.Choreographer;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.hewei.hukori.ipc.IHukoriHookPeer;
import com.hewei.hukori.ipc.IHukoriInputPeer;
import com.hewei.hukori.ipc.IHukoriInputResult;
import com.hewei.hukori.ipc.IHukoriScreenPeer;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.*;

/** Actual system node selection and production input endpoint, in a uniquely owned native window. */
final class CapabilityEditorSystemChecks {
    static final String SCOPE="owned-editor-v1";
    static final int CASE_COUNT=29;
    final Run r;
    Activity activity;
    LinearLayout root;
    OwnedEdit first,second;
    TextView label;
    ClipboardManager clipboard;
    CapabilityEditorPeer production;
    IHukoriHookPeer channel;
    boolean channelAttempted,channelClosed,endpointClosed,activityDestroyed,clipboardEmpty,clipboardTouched,clipboardRestored;
    boolean destroyCallbackRegistered,destroyCallbackRemoved,destroyCallbackObserved;
    final JSONObject hiddenApiAccess=new JSONObject();
    final Set<String> ownedClipboard=new HashSet<>();
    final Set<String> requests=new HashSet<>();
    final JSONArray inputRequests=new JSONArray(), configurations=new JSONArray();
    final JSONObject preflight=new JSONObject();
    final JSONArray nodeDiagnostics=new JSONArray();
    boolean insetsListenerInstalled,insetsListenerRemoved;
    volatile int menuCalls,nodeEditCalls;
    volatile Throwable endpointFailure;
    HandlerThread connectionThread;
    Handler connectionHandler;
    final CountDownLatch connectionThreadExited=new CountDownLatch(1);
    final JSONArray connectionCalls=new JSONArray();
    boolean connectionThreadStopped;
    final Binder lifetime=new Binder();
    CapabilityEditorSystemChecks(Run r){this.r=r;}
    interface UiWork {void run() throws Exception;}
    void ui(UiWork work) throws Exception {
        Throwable[] error={null};r.runner.runOnMainSync(()->{try{work.run();}catch(Throwable e){error[0]=e;}});
        if(error[0]!=null)throw new IllegalStateException("Owned editor UI failure",error[0]);
    }
    final class OwnedEdit extends EditText {
        InputConnection served;
        boolean workerConnection;
        CountDownLatch ready=new CountDownLatch(1);
        OwnedEdit(String description){super(activity);setContentDescription(description);setSingleLine(true);
            setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);}
        @Override public int getAutofillType(){return View.AUTOFILL_TYPE_NONE;}
        @Override public boolean performAccessibilityAction(int action,Bundle arguments){
            if(action==AccessibilityNodeInfo.ACTION_COPY || action==AccessibilityNodeInfo.ACTION_CUT || action==AccessibilityNodeInfo.ACTION_PASTE)nodeEditCalls++;
            return super.performAccessibilityAction(action,arguments);
        }
        @Override public InputConnection onCreateInputConnection(EditorInfo info){
            InputConnection original=super.onCreateInputConnection(info);
            info.imeOptions |= EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
            if(original==null)return null;
            served=new InputConnectionWrapper(original,false){
                @Override public boolean performContextMenuAction(int id){menuCalls++;return super.performContextMenuAction(id);}
            };
            if(workerConnection)served=workerConnection(served);
            CountDownLatch created=ready;post(created::countDown);return served;
        }
        @Override public void onWindowFocusChanged(boolean focused){
            super.onWindowFocusChanged(focused);
            if(focused && isFocused())getContext().getSystemService(InputMethodManager.class).showSoftInput(this,InputMethodManager.SHOW_IMPLICIT);
        }
    }
    /** The proxy declares a real worker Looper; all delegate View access stays on UI. */
    InputConnection workerConnection(InputConnection delegate){
        check(connectionHandler!=null,"Owned connection Looper missing");
        final Handler declared=connectionHandler;
        return (InputConnection)Proxy.newProxyInstance(InputConnection.class.getClassLoader(),new Class<?>[]{InputConnection.class},(proxy,method,args)->{
            String name=method.getName();
            if(method.getDeclaringClass()==Object.class){
                if(name.equals("toString"))return "HukoriOwnedWorkerConnection";
                if(name.equals("hashCode"))return System.identityHashCode(proxy);
                if(name.equals("equals"))return proxy==args[0];
            }
            if(name.equals("getHandler"))return declared;
            try{
                if(java.util.Arrays.asList("performContextMenuAction","getExtractedText","finishComposingText","setSelection","commitText").contains(name)){
                    check(Looper.myLooper()==declared.getLooper(),"Connection callback used wrong Looper: "+name);
                    synchronized(connectionCalls){check(connectionCalls.length()<128,"Connection call evidence budget");
                        connectionCalls.put(object("method",name,"threadId",Thread.currentThread().getId(),"mainThread",Looper.myLooper()==Looper.getMainLooper()));}
                }
                java.util.concurrent.Callable<Object> call=()->{
                    try{return method.invoke(delegate,args);}
                    catch(InvocationTargetException e){throw new IllegalStateException("Owned connection delegate failed",e.getCause());}
                };
                if(Looper.myLooper()==Looper.getMainLooper())return call.call();
                FutureTask<Object> pending=new FutureTask<>(call);
                Handler main=new Handler(Looper.getMainLooper());check(main.post(pending),"Owned UI handler rejected connection call");
                try{return pending.get(5,TimeUnit.SECONDS);}
                finally{if(!pending.isDone()){pending.cancel(false);main.removeCallbacks(pending);}}
            }catch(Throwable error){
                // Capture locally: an owned probe callback failure must not reach RuntimeInit.
                endpointFailure=error;
                if(method.getReturnType()==boolean.class)return false;
                if(method.getReturnType()==int.class)return 0;
                return null;
            }
        });
    }
    JSONArray connectionEvidence(int from){
        JSONArray rows=new JSONArray();synchronized(connectionCalls){for(int i=from;i<connectionCalls.length();i++)rows.put(connectionCalls.opt(i));}return rows;
    }
    void caller(){check(Binder.getCallingUid()==Process.SYSTEM_UID,"Input endpoint requires real system UID");}
    final IHukoriInputPeer input=new IHukoriInputPeer.Stub(){
        @Override public void execute(String id,String payload,IHukoriInputResult callback){
            caller();try{
                JSONObject request=new JSONObject(payload),target=request.getJSONObject("target");
                check("com.hewei.hukori".equals(target.getString("packageName")) && target.getInt("userId")==Process.myUid()/100000,"Unowned input target");
                synchronized(requests){check(inputRequests.length()<256 && requests.size()<32 && requests.add(id),"Input request budget/identity");
                    inputRequests.put(object("id",id,"command",request.getString("command"),"editAction",request.optString("editAction"),
                        "callerUid",Binder.getCallingUid(),"target",target));}
                production.getEndpoint().execute(id,payload,new IHukoriInputResult.Stub(){
                    @Override public void complete(String requestId,String result){throw new IllegalStateException("Production endpoint must finish atomically");}
                    @Override public void retired(String requestId){throw new IllegalStateException("Unexpected split retirement");}
                    @Override public void finished(String requestId,String result){
                        try {check(id.equals(requestId),"Input completion identity changed");callback.finished(requestId,result);}
                        catch(Throwable error){endpointFailure=error;}
                        finally {synchronized(requests){requests.remove(id);}}
                    }
                });
            }catch(Throwable error){endpointFailure=error;throw new IllegalStateException(error);}
        }
        @Override public void cancel(String id){caller();try{production.getEndpoint().cancel(id);}catch(Throwable error){endpointFailure=error;throw new IllegalStateException(error);}}
    };
    final IHukoriScreenPeer screen=new IHukoriScreenPeer.Stub(){
        @Override public void configure(String raw){caller();try{JSONObject value=new JSONObject(raw);check(!value.getBoolean("enabled"),"Owned input fixture cannot supply enhanced capture");synchronized(configurations){check(configurations.length()<128,"Configuration budget exceeded");configurations.put(value);}}catch(Throwable e){endpointFailure=e;throw new IllegalStateException(e);}}
        @Override public String capture(String query){caller();throw new IllegalStateException("Use actual system nodes");}
        @Override public byte[] read(String handle,int offset){caller();throw new IllegalStateException("No synthetic capture");}
        @Override public void release(String handle){caller();throw new IllegalStateException("No capture handles owned");}
        @Override public String input(String request){caller();throw new IllegalStateException("Use asynchronous production input endpoint");}
        @Override public IHukoriInputPeer getInputPeer(){caller();return input;}
    };
    void state() throws Exception {
        // Binder callbacks keep appending after state() returns. The report must own
        // detached values because Run.save() also serializes it outside these locks.
        synchronized(requests){synchronized(configurations){r.report.put("ownedEditor",object("registration","explicit-owned-peer","routeEvidenceVersion",3,
            "productionEndpoint",true,"systemNodeSource",true,"channelAttempted",channelAttempted,"channelClosed",channelClosed,
            "endpointCreated",production!=null,"endpointClosed",endpointClosed,"activityCreated",activity!=null,
            "activityDestroyed",activityDestroyed,"destroyCallbackRegistered",destroyCallbackRegistered,
            "destroyCallbackRemoved",destroyCallbackRemoved,"destroyCallbackObserved",destroyCallbackObserved,
            "hiddenApiAccess",hiddenApiAccess,"clipboardEmpty",clipboardEmpty,"clipboardTouched",clipboardTouched,
            "clipboardRestored",clipboardRestored,"preflight",preflight,"pendingInputs",new JSONArray(requests),
            "inputRequests",new JSONArray(inputRequests.toString()),"configurations",new JSONArray(configurations.toString()),"menuCalls",menuCalls,"nodeEditCalls",nodeEditCalls,
            "nodeDiagnosticsVersion",1,"nodeDiagnostics",nodeDiagnostics,"insetsListenerInstalled",insetsListenerInstalled,"insetsListenerRemoved",insetsListenerRemoved,
            "connectionThreadCreated",connectionThread!=null,"connectionThreadStopped",connectionThreadStopped,
            "connectionThreadId",connectionThread==null?JSONObject.NULL:connectionThread.getId(),
            "connectionThreadAlive",connectionThread!=null&&connectionThread.isAlive(),
            "endpointError",endpointFailure==null?JSONObject.NULL:endpointFailure.toString()));}}r.save();
    }
    void frames() throws Exception {
        CountDownLatch ready=new CountDownLatch(1);
        ui(()->{Choreographer.FrameCallback callback=new Choreographer.FrameCallback(){int left=3;
            @Override public void doFrame(long t){if(--left==0)ready.countDown();else Choreographer.getInstance().postFrameCallback(this);}};
            Choreographer.getInstance().postFrameCallback(callback);});
        check(ready.await(5,TimeUnit.SECONDS),"Owned window did not draw");r.runner.waitForIdleSync();
    }
    void focus(OwnedEdit editor) throws Exception {
        ui(()->{editor.ready=new CountDownLatch(1);editor.served=null;editor.clearFocus();check(editor.requestFocus(),"Owned editor focus rejected");
            activity.getSystemService(InputMethodManager.class).restartInput(editor);
            activity.getSystemService(InputMethodManager.class).showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT);});
        check(editor.ready.await(10,TimeUnit.SECONDS),"No actual served connection");frames();
        ui(()->check(editor.hasWindowFocus() && editor.isFocused() && editor.served!=null,"Owned editor not ready"));
    }
    boolean clipboardReadable(){
        return Build.VERSION.SDK_INT>=28 && activity.hasWindowFocus() && activity.getWindow().getDecorView().isShown() &&
            activity.getSystemService(PowerManager.class).isInteractive() && !activity.getSystemService(KeyguardManager.class).isKeyguardLocked() &&
            !activity.getSystemService(KeyguardManager.class).isDeviceLocked() &&
            activity.getSystemService(AppOpsManager.class).checkOpNoThrow("android:read_clipboard",Process.myUid(),activity.getPackageName())==AppOpsManager.MODE_ALLOWED;
    }
    boolean clipboardOwned(){
        if(!clipboardReadable())return false;ClipData clip=clipboard.getPrimaryClip();
        return clip==null && !clipboard.hasPrimaryClip() || clip!=null && clip.getItemCount()==1 && clip.getItemAt(0).getUri()==null &&
            clip.getItemAt(0).getIntent()==null && ownedClipboard.contains(String.valueOf(clip.getItemAt(0).getText()));
    }
    JSONObject viewState(OwnedEdit editor) throws Exception {return object("text",editor.getText().toString(),"start",editor.getSelectionStart(),"end",editor.getSelectionEnd(),"focused",editor.isFocused(),"windowFocused",editor.hasWindowFocus());}
    JSONObject action(String provider,String operation,String description) throws Exception {
        JSONObject result=node(provider,"capEdit","editAction",operation,"packages","com.hewei.hukori","waitMs","0");
        if(description!=null)result.getJSONObject("configuration").put("description",description).put("descriptionMode","EXACT");return result;
    }
    int nodeAction(String operation){
        switch(operation){case "COPY":return AccessibilityNodeInfo.ACTION_COPY;case "CUT":return AccessibilityNodeInfo.ACTION_CUT;
            case "PASTE":return AccessibilityNodeInfo.ACTION_PASTE;default:return 0;}
    }
    void perform(String name,String provider,String operation,OwnedEdit editor,String description,UiWork assertion) throws Exception {
        perform(name,action(provider,operation,description),operation,editor,assertion);
    }
    void perform(String name,JSONObject action,String operation,OwnedEdit editor,UiWork assertion) throws Exception {
        if(java.util.Arrays.asList("COPY","CUT","PASTE","SELECT_ALL_PASTE").contains(operation))ui(()->{check(clipboardEmpty && clipboardOwned(),"Clipboard not owned/readable");clipboardTouched=true;});
        int actionId=nodeAction(operation);boolean[] advertised={false};
        ui(()->{AccessibilityNodeInfo info=editor.createAccessibilityNodeInfo();check(info!=null,"Missing actual node actions");
            try{for(AccessibilityNodeInfo.AccessibilityAction available:info.getActionList())if(available.getId()==actionId)advertised[0]=true;}finally{info.recycle();}});
        String route=actionId!=0 && advertised[0]?"NODE":"CONNECTION";
        int callsBefore; synchronized(connectionCalls){callsBefore=connectionCalls.length();}
        int before=menuCalls,nodeBefore=nodeEditCalls,requestsBefore; synchronized(requests){requestsBefore=inputRequests.length();}
        long started=SystemClock.elapsedRealtimeNanos();
        JSONObject record=r.oneOwned(name,array(action),new JSONArray(),"SUCCESS");
        JSONObject[] after={null};ui(()->{assertion.run();after[0]=viewState(editor);});
        int menuExpected=route.equals("NODE")||operation.equals("START_SELECTION")||operation.equals("STOP_SELECTION")?0:operation.equals("SELECT_ALL_PASTE")?2:1;
        check(menuCalls-before==menuExpected && nodeEditCalls-nodeBefore==(route.equals("NODE")?1:0),"Actual editor route or menu sequence differs");
        int inputDelta; synchronized(requests){inputDelta=inputRequests.length()-requestsBefore;}
        check(route.equals("NODE")?inputDelta==0:inputDelta>0,"Wrong peer request route");
        check(endpointFailure==null,"Input endpoint reported failure");
        r.controlRow(name,object("record",record,"after",after[0],"menuCallDelta",menuCalls-before,"nodeActionDelta",nodeEditCalls-nodeBefore,
            "inputRequestDelta",inputDelta,"route",route,"nodeActionAdvertised",advertised[0],"connectionCalls",connectionEvidence(callsBefore),"requestToAssertionNs",SystemClock.elapsedRealtimeNanos()-started));state();
    }
    void looperTargets() throws Exception {
        connectionThread=new HandlerThread("hukori-owned-editor-connection"){
            @Override public void run(){try{super.run();}catch(Throwable error){endpointFailure=error;}finally{connectionThreadExited.countDown();}}
        };
        connectionThread.setUncaughtExceptionHandler((thread,error)->{endpointFailure=error;connectionThreadExited.countDown();});
        connectionThread.start();connectionHandler=new Handler(connectionThread.getLooper());
        ui(()->{root.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            first.setContentDescription("hukori-editor-first-"+r.runId);second.setContentDescription("hukori-editor-second-"+r.runId);
            second.workerConnection=true;second.setText("owned worker text");second.setSelection(2);});focus(second);
        perform("focused-looper-select-all","system.input.edit_text","SELECT_ALL",second,null,
            ()->check(second.getSelectionStart()==0&&second.getSelectionEnd()==second.length(),"Worker focused select-all differs"));
        ui(()->second.setSelection(2));focus(first);
        perform("node-looper-select-all","system.input.edit_node","SELECT_ALL",second,"hukori-editor-second-"+r.runId,
            ()->check(second.isFocused()&&second.getSelectionStart()==0&&second.getSelectionEnd()==second.length(),"Worker node select-all differs"));
        int from; synchronized(connectionCalls){from=connectionCalls.length();}
        int before; synchronized(requests){before=inputRequests.length();}
        long started=SystemClock.elapsedRealtimeNanos();String text="Hukori worker replacement";
        JSONObject command=node("system.input.text","capWorkerText","method","CONNECTION","target","FOCUSED",
            "text",text,"operation","REPLACE","cursor","END","editorAction","NONE","restoreClipboard","false","waitMs","0");
        JSONObject record=r.oneOwned("looper-replace-text",array(command),new JSONArray(),"SUCCESS");
        JSONObject[] after={null};ui(()->{check(text.equals(second.getText().toString())&&second.getSelectionStart()==text.length()&&second.getSelectionEnd()==text.length(),"Worker text/cursor differs");after[0]=viewState(second);});
        int delta; synchronized(requests){delta=inputRequests.length()-before;}check(delta>0&&endpointFailure==null,"Worker text endpoint failed");
        r.controlRow("looper-replace-text",object("record",record,"after",after[0],"expectedText",text,
            "inputRequestDelta",delta,"connectionCalls",connectionEvidence(from),"requestToAssertionNs",SystemClock.elapsedRealtimeNanos()-started));state();
    }
    void regexTargets() throws Exception {
        ui(()->{root.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            first.setContentDescription("hukori-editor-first-"+r.runId);second.setContentDescription("hukori-editor-second-"+r.runId);
            first.setText("owned first");second.setText("owned second");second.setSelection(2);});focus(first);
        JSONObject full=action("system.input.edit_node","SELECT_ALL",null);
        full.getJSONObject("configuration").put("description","^hukori-editor-second-"+java.util.regex.Pattern.quote(r.runId)+"$").put("descriptionMode","REGEX_FULL");
        perform("node-regex-full",full,"SELECT_ALL",second,()->check(second.isFocused()&&second.getSelectionStart()==0&&second.getSelectionEnd()==second.length(),"Regex full target differs"));
        ui(()->second.setSelection(2));
        JSONObject contains=action("system.input.edit_node","SELECT_ALL",null);
        contains.getJSONObject("configuration").put("description","(?<=hukori-editor-)second-"+java.util.regex.Pattern.quote(r.runId)).put("descriptionMode","REGEX_CONTAINS");
        perform("node-regex-lookbehind",contains,"SELECT_ALL",second,()->check(second.getSelectionStart()==0&&second.getSelectionEnd()==second.length(),"Regex contains target differs"));
        JSONObject missing=action("system.input.edit_node","SELECT_ALL",null);
        missing.getJSONObject("configuration").put("description","^hukori-no-such-"+r.runId+"$").put("descriptionMode","REGEX_FULL");
        rejected("node-regex-zero-match",missing,"没有匹配");
        JSONObject ambiguous=action("system.input.edit_node","SELECT_ALL",null);
        ambiguous.getJSONObject("configuration").put("description","^hukori-editor-(first|second)-"+java.util.regex.Pattern.quote(r.runId)+"$").put("descriptionMode","REGEX_FULL");
        rejected("node-regex-multiple-match",ambiguous,"不唯一");
    }
    void operations(String provider,OwnedEdit editor,boolean nodeTarget) throws Exception {
        String prefix=nodeTarget?"node-":"focused-",description=nodeTarget?editor.getContentDescription().toString():null;
        String base="Hukori 中文 😀 "+prefix+r.runId;
        ui(()->{editor.setText(base);editor.setSelection(2);});focus(nodeTarget?first:editor);
        perform(prefix+"select-all",provider,"SELECT_ALL",editor,description,()->{check(editor.isFocused()&&editor.getSelectionStart()==0&&editor.getSelectionEnd()==editor.length(),"Select-all/focus differs");});
        ui(()->editor.setSelection(2));
        perform(prefix+"start-selection",provider,"START_SELECTION",editor,description,()->check(editor.hasSelection(),"Selection did not start"));
        perform(prefix+"stop-selection",provider,"STOP_SELECTION",editor,description,()->check(!editor.hasSelection(),"Selection did not stop"));
        ui(()->{editor.setSelection(editor.length());check(editor.served!=null && editor.served.commitText(" added",1),"Owned undo preparation failed");check(editor.getText().toString().equals(base+" added"),"Owned insert differs");});
        perform(prefix+"undo",provider,"UNDO",editor,description,()->check(editor.getText().toString().equals(base),"Undo differs"));
        perform(prefix+"redo",provider,"REDO",editor,description,()->check(editor.getText().toString().equals(base+" added"),"Redo differs"));
        if(!clipboardEmpty){r.report.put("clipboardCasesNotRun","Clipboard baseline not provably empty; user data retained");r.save();return;}
        String selected=base+" added";ui(()->{editor.selectAll();ownedClipboard.add(selected);});
        perform(prefix+"copy",provider,"COPY",editor,description,()->check(clipboardOwned()&&selected.contentEquals(clipboard.getPrimaryClip().getItemAt(0).getText())&&editor.getText().toString().equals(selected),"Copy differs"));
        perform(prefix+"cut",provider,"CUT",editor,description,()->check(editor.length()==0&&clipboardOwned(),"Cut differs"));
        perform(prefix+"paste",provider,"PASTE",editor,description,()->check(editor.getText().toString().equals(selected),"Paste differs"));
        ui(()->{editor.setText("owned replacement");editor.setSelection(1);});
        perform(prefix+"select-all-paste",provider,"SELECT_ALL_PASTE",editor,description,()->check(editor.getText().toString().equals(selected),"Select-all paste differs"));
    }
    JSONObject geometry(View view) throws Exception {
        Rect global=new Rect(),visibleFrame=new Rect();boolean shown=view.getGlobalVisibleRect(global);
        view.getWindowVisibleDisplayFrame(visibleFrame);
        AccessibilityNodeInfo info=view.createAccessibilityNodeInfo();
        check(info!=null,"Owned view has no accessibility node");
        try {Rect bounds=new Rect();info.getBoundsInScreen(bounds);
            return object("description",String.valueOf(view.getContentDescription()),"globalVisible",shown,
                "globalBounds",global.toShortString(),"visibleFrame",visibleFrame.toShortString(),
                "nodeBounds",bounds.toShortString(),"visibleToUser",info.isVisibleToUser(),
                "enabled",info.isEnabled(),"editable",info.isEditable(),"focused",info.isFocused(),
                "paddingTop",root.getPaddingTop(),"paddingBottom",root.getPaddingBottom());
        } finally {info.recycle();}
    }
    JSONObject systemNodes(String stage) throws Exception {
        JSONObject read=node("system.screen.content.read","capEditorNodes","packages","com.hewei.hukori",
            "includeDescriptions","true","maxNodes","64","output","JSON");
        JSONObject record=r.oneOwned("nodes-"+stage,array(read),new JSONArray(),"SUCCESS");
        StringBuilder detail=new StringBuilder();int offset=0;
        for(int pages=0;pages<16;pages++) {
            JSONObject page=new JSONObject(r.remote.getExecutionOutput(record.getString("id"),offset));
            check(page.getBoolean("available"),"Owned node detail unavailable");
            String chunk=page.getString("data");check(!chunk.isEmpty(),"Empty node detail page");detail.append(chunk);
            check(detail.length()<=65536,"Owned node diagnostic budget exceeded");
            if(page.isNull("nextOffset"))break;
            int next=page.getInt("nextOffset");check(next==offset+chunk.length() && pages<15,"Invalid node detail cursor");offset=next;
        }
        JSONObject decoded=new JSONObject(detail.toString());check(!decoded.getBoolean("truncated"),"Node diagnostic truncated");
        JSONArray sections=decoded.getJSONArray("sections");JSONObject snapshot=null;
        for(int i=0;i<sections.length();i++) {JSONObject section=sections.getJSONObject(i);
            if(read.getString("id").equals(section.optString("nodeId")) && "capEditorNodes".equals(section.optString("label"))) {
                check(snapshot==null,"Duplicate node detail");snapshot=new JSONObject(section.getString("text"));
            }
        }
        check(snapshot!=null,"Missing actual system node detail");
        JSONObject[] local={null};ui(()->local[0]=object("label",geometry(label),"first",geometry(first),"second",geometry(second),"root",geometry(root)));
        JSONObject diagnostic=object("stage",stage,"record",record,"snapshot",snapshot,"local",local[0]);
        nodeDiagnostics.put(diagnostic);state();
        check(snapshot.getInt("userId")==Process.myUid()/100000 && snapshot.getInt("displayId")==0 &&
            "SYSTEM_NODE".equals(snapshot.getString("source")) && snapshot.getBoolean("complete") &&
            snapshot.getJSONArray("issues").length()==0,"Incomplete or foreign system nodes");
        return snapshot;
    }
    JSONArray targets(JSONObject snapshot,String description,boolean focused) throws Exception {
        JSONArray found=new JSONArray(),nodes=snapshot.getJSONArray("nodes");
        for(int i=0;i<nodes.length();i++) {JSONObject n=nodes.getJSONObject(i);
            if("com.hewei.hukori".equals(n.getString("packageName")) && n.getBoolean("visible") && n.getBoolean("enabled") &&
                (!focused || n.getBoolean("focused")) && (description==null || description.equals(n.optString("contentDescription"))))found.put(n);
        }
        return found;
    }
    void requireTargets(String stage,String description,int count,boolean editable,boolean focused) throws Exception {
        JSONArray selected=targets(systemNodes(stage),description,focused);
        check(selected.length()==count,"Unexpected actual system target count for "+stage+": "+selected);
        for(int i=0;i<selected.length();i++)check(selected.getJSONObject(i).getBoolean("editable")==editable,"Wrong target editability for "+stage);
    }
    void installInsets() throws Exception {
        ui(()->{final int padding=Math.round(12*activity.getResources().getDisplayMetrics().density);
            root.setOnApplyWindowInsetsListener((view,insets)->{
                view.setPadding(padding+insets.getSystemWindowInsetLeft(),padding+insets.getSystemWindowInsetTop(),
                    padding+insets.getSystemWindowInsetRight(),padding+insets.getSystemWindowInsetBottom());
                return insets;
            });insetsListenerInstalled=true;root.requestApplyInsets();});frames();
    }
    void rejected(String name,JSONObject action,String message) throws Exception {
        JSONObject[] before={null},after={null};ui(()->before[0]=object("first",viewState(first),"second",viewState(second)));
        int menuBefore=menuCalls,nodeBefore=nodeEditCalls;JSONObject record=r.oneOwned(name,array(action),new JSONArray(),"FAILED");
        ui(()->after[0]=object("first",viewState(first),"second",viewState(second)));
        check(menuCalls==menuBefore && nodeEditCalls==nodeBefore && before[0].toString().equals(after[0].toString()),"Rejected operation changed owned editors");
        check(record.getString("error").contains(message),"Wrong rejection cause: "+record);
        r.controlRow(name,object("record",record,"before",before[0],"after",after[0],"menuCallDelta",0,"nodeActionDelta",0));state();
    }
    void run() throws Exception {
        JSONObject binding=new JSONObject(r.arguments.getString("editorBindings"));
        check(binding.getInt("schema")==1 && r.arguments.getString("expectedApkSha256").equals(binding.getString("apkSha256")),"Hidden API mapping does not match fixed APK");
        JSONObject access=binding.getJSONObject("hiddenApiAccess");
        check("org.lsposed.hiddenapibypass.HiddenApiBypass".equals(access.getString("sourceClass")) &&
            "addHiddenApiExemptions".equals(access.getString("sourceMethod")),"Wrong hidden API preparation method");
        CapabilityEditorAccess.allow(r.context.getClassLoader(),access.getString("className"),access.getString("methodName"),
            access.getString("descriptor"),new String[]{"Landroid/view/","Landroid/widget/","Lcom/android/internal/inputmethod/","Lcom/android/internal/view/"});
        hiddenApiAccess.put("invoked",true).put("className",access.getString("className")).put("methodName",access.getString("methodName")).put("descriptor",access.getString("descriptor"));
        r.report.put("editorBindingsSha256",r.arguments.getString("editorBindingsSha256"));state();
        activity=r.runner.startActivitySync(new Intent().setClassName("com.hewei.hukori","com.hewei.hukori.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        ui(()->{
            check(activity.getSystemService(PowerManager.class).isInteractive()&&!activity.getSystemService(KeyguardManager.class).isKeyguardLocked()&&!activity.getSystemService(KeyguardManager.class).isDeviceLocked(),"Phone is locked or not interactive");
            root=new LinearLayout(activity);root.setOrientation(LinearLayout.VERTICAL);int dp=Math.round(activity.getResources().getDisplayMetrics().density);
            root.setPadding(12*dp,12*dp,12*dp,12*dp);root.setFocusableInTouchMode(true);
            root.setContentDescription("hukori-editor-root-"+r.runId);
            first=new OwnedEdit("hukori-editor-first-"+r.runId);second=new OwnedEdit("hukori-editor-second-"+r.runId);
            label=new TextView(activity);label.setText("应弦自有文本编辑验收");label.setContentDescription("hukori-editor-label-"+r.runId);
            root.addView(label);for(OwnedEdit editor:new OwnedEdit[]{first,second}){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);lp.topMargin=6*dp;root.addView(editor,lp);}
            activity.setContentView(root);clipboard=activity.getSystemService(ClipboardManager.class);
        });focus(first);
        ui(()->{boolean readable=clipboardReadable();boolean empty=readable&&!clipboard.hasPrimaryClip()&&clipboard.getPrimaryClip()==null;
            preflight.put("readable",readable).put("emptyBaseline",empty);clipboardEmpty=empty;});state();
        production=new CapabilityEditorPeer((Application)r.context.getApplicationContext(),binding,r.arguments.getString("expectedApkSha256"));
        r.report.put("editorBindingsSha256",r.arguments.getString("editorBindingsSha256"));
        channelAttempted=true;state();channel=r.remote.connectHookPeer(lifetime);check(channel!=null,"No authenticated owned peer");channel.attachScreen(screen);state();
        systemNodes("before-insets");installInsets();
        requireTargets("after-insets",label.getContentDescription().toString(),1,false,false);
        operations("system.input.edit_text",first,false);operations("system.input.edit_node",second,true);
        requireTargets("node-zero-match","hukori-absent-"+r.runId,0,false,false);
        rejected("node-zero-match",action("system.input.edit_node","SELECT_ALL","hukori-absent-"+r.runId),"没有匹配");
        requireTargets("node-not-editable",label.getContentDescription().toString(),1,false,false);
        rejected("node-not-editable",action("system.input.edit_node","SELECT_ALL",label.getContentDescription().toString()),"可编辑");
        ui(()->{first.setContentDescription("hukori-duplicate-"+r.runId);second.setContentDescription("hukori-duplicate-"+r.runId);});frames();
        requireTargets("node-multiple-match","hukori-duplicate-"+r.runId,2,true,false);
        rejected("node-multiple-match",action("system.input.edit_node","SELECT_ALL","hukori-duplicate-"+r.runId),"不唯一");
        ui(()->{root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);check(root.requestFocus(),"Owned root focus failed");});frames();
        requireTargets("focused-not-editable",null,1,false,true);
        rejected("focused-not-editable",action("system.input.edit_text","SELECT_ALL",null),"可编辑");
        regexTargets();
        looperTargets();
    }
    void cleanup() throws Exception {
        ArrayList<Throwable> failures=new ArrayList<>();
        if(channel!=null)try{channel.close();channelClosed=true;}catch(Throwable e){failures.add(e);}
        if(channelAttempted&&channel==null)failures.add(new IllegalStateException("Peer connection result unknown"));
        if(production!=null)try{endpointClosed=production.closeAndAwait();check(endpointClosed,"Production input queue still active");}catch(Throwable e){failures.add(e);}
        if(activity!=null)try{ui(()->{if(clipboardTouched){check(clipboardOwned(),"Clipboard changed externally; retained");clipboard.clearPrimaryClip();check(!clipboard.hasPrimaryClip()&&clipboard.getPrimaryClip()==null,"Owned clipboard not cleared");}clipboardRestored=true;});}catch(Throwable e){failures.add(e);}
        if(insetsListenerInstalled)try{ui(()->{root.setOnApplyWindowInsetsListener(null);insetsListenerRemoved=true;});}catch(Throwable e){failures.add(e);}
        if(activity!=null)try{finishActivity();}catch(Throwable e){failures.add(e);}
        if(connectionThread!=null&&(production==null||endpointClosed)&&(activity==null||activityDestroyed))try{
            connectionThread.quitSafely();check(connectionThreadExited.await(5,TimeUnit.SECONDS),"Owned connection thread did not exit");
            connectionThread.join(5000);connectionThreadStopped=!connectionThread.isAlive();check(connectionThreadStopped,"Owned connection thread still alive");
            connectionHandler=null;ui(()->{if(first!=null)first.served=null;if(second!=null)second.served=null;});
        }catch(Throwable e){failures.add(e);}
        state();if(!failures.isEmpty()){Exception error=new Exception("Owned editor cleanup incomplete");for(Throwable e:failures)error.addSuppressed(e);throw error;}
    }
    void finishActivity() throws Exception {
        CountDownLatch destroyed=new CountDownLatch(1);
        Application app=activity.getApplication();
        Application.ActivityLifecycleCallbacks callbacks=new Application.ActivityLifecycleCallbacks(){
            @Override public void onActivityCreated(Activity value,Bundle state){}
            @Override public void onActivityStarted(Activity value){}
            @Override public void onActivityResumed(Activity value){}
            @Override public void onActivityPaused(Activity value){}
            @Override public void onActivityStopped(Activity value){}
            @Override public void onActivitySaveInstanceState(Activity value,Bundle state){}
            @Override public void onActivityDestroyed(Activity value){if(value==activity){destroyCallbackObserved=true;destroyed.countDown();}}
        };
        try {
            ui(()->{
                if(activity.isDestroyed()){activityDestroyed=true;destroyed.countDown();return;}
                app.registerActivityLifecycleCallbacks(callbacks);destroyCallbackRegistered=true;
                activity.finish();
            });
            check(destroyed.await(10,TimeUnit.SECONDS),"Owned activity destruction callback did not finish");
            ui(()->activityDestroyed=activity.isDestroyed());
            check(activityDestroyed,"Owned activity did not finish");
        } finally {
            if(destroyCallbackRegistered)ui(()->{app.unregisterActivityLifecycleCallbacks(callbacks);destroyCallbackRemoved=true;});
        }
    }
    boolean cleaned(){synchronized(requests){return (!channelAttempted||channelClosed)&&(production==null||endpointClosed)&&(activity==null||activityDestroyed)&&(!destroyCallbackRegistered||destroyCallbackRemoved)&&(!clipboardTouched||clipboardRestored)&&(connectionThread==null||connectionThreadStopped)&&requests.isEmpty();}}
}
