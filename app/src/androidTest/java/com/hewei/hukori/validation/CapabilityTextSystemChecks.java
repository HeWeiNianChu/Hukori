package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import com.hewei.hukori.ipc.IHukoriExecutionListener;
import com.hewei.hukori.ipc.IHukoriRuntime;
import com.hewei.hukori.ipc.Protocol;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Fixed public wire inputs; no dependency on classes removed from the minified app. */
public final class CapabilityTextSystemChecks {
    private static final String SCOPE = "text-context-v1";
    private static final String CONTROL_SCOPE = "owned-control-read-v1";
    private static final String COMBINED_SCOPE = "text-control-v1";
    private static final String PROCESS = "text.process";
    private static final String MATCH = "text.regex.match";
    private static final String REPLACE = "text.regex.replace";
    private static final String CONDITION = "text.regex.condition";

    static void check(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
    private static String trace(Throwable error) {
        StringWriter text = new StringWriter();
        error.printStackTrace(new PrintWriter(text));
        return text.toString();
    }
    public static void fatal(Instrumentation runner, Throwable error) {
        // This path must work even if any Kotlin/serialization linkage fails.
        try {
            File file = new File(runner.getTargetContext().getFilesDir(),
                "capability-text-system-uncaught-" + Process.myPid() + ".txt");
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(trace(error).getBytes(StandardCharsets.UTF_8)); output.getFD().sync();
            }
        } catch (Throwable ignored) { }
        Runtime.getRuntime().halt(2);
    }
    public static void startup(Instrumentation runner) {
        Thread.UncaughtExceptionHandler handler = (thread, error) -> fatal(runner, error);
        Thread.setDefaultUncaughtExceptionHandler(handler);
        Thread.currentThread().setUncaughtExceptionHandler(handler);
    }
    public static void run(Instrumentation runner, Bundle arguments) {
        startup(runner);
        try { new Run(runner, arguments).run(); }
        catch (Throwable error) { fatal(runner, error); }
    }
    static JSONObject object(Object... pairs) throws Exception {
        JSONObject value = new JSONObject();
        check(pairs.length % 2 == 0, "Invalid fixture fields");
        for (int i = 0; i < pairs.length; i += 2) value.put((String)pairs[i], pairs[i + 1]);
        return value;
    }
    static JSONArray array(JSONObject... values) {
        JSONArray result = new JSONArray();
        for (JSONObject value : values) result.put(value);
        return result;
    }
    static JSONObject node(String provider, String output, Object... fields) throws Exception {
        return object("id", UUID.randomUUID().toString(), "provider", provider,
            "outputKey", output, "timeoutMs", 5000, "configuration", object(fields));
    }
    private static String sha(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[32768]; int size;
            while ((size = input.read(buffer)) >= 0) digest.update(buffer, 0, size);
        }
        StringBuilder text = new StringBuilder();
        char[] hex = "0123456789abcdef".toCharArray();
        for (byte item : digest.digest()) { text.append(hex[(item & 255) >>> 4]); text.append(hex[item & 15]); }
        return text.toString();
    }
    static final class Run {
        final Instrumentation runner;
        final Bundle arguments;
        final Context context;
        final String runId = UUID.randomUUID().toString();
        final String scope;
        final LinkedHashMap<String, String> ownedExecutions = new LinkedHashMap<>();
        final JSONObject report;
        final ArrayBlockingQueue<Boolean> events = new ArrayBlockingQueue<>(1);
        final IHukoriExecutionListener listener = new IHukoriExecutionListener.Stub() {
            @Override public void onExecutionsChanged() { events.offer(Boolean.TRUE); }
        };
        File directory, reportFile;
        IHukoriRuntime remote;
        boolean registrationAttempted, listenerRemoved, uncertainSubmission;
        ContentObserver discoveryObserver;
        boolean discoveryAttempted, discoveryRemovalAttempted, discoveryRemoved;
        String pending;
        long generation;
        int protocol;
        Throwable failure;
        CapabilityAutoRuleSystemChecks autoChecks;
        CapabilityEditorSystemChecks editorChecks;
        CapabilityShareSystemChecks shareChecks;
        CapabilityBroadcastSystemChecks broadcastChecks;
        Run(Instrumentation runner, Bundle arguments) throws Exception {
            this.runner = runner; this.arguments = arguments; this.context = runner.getTargetContext();
            scope = arguments.getString("capabilitySystemScope", "");
            report = object("runId", runId, "status", "not-run", "cases", new JSONArray(), "scope", scope);
        }
        void writeReport(File file) throws Exception {
            File temporary = new File(file.getParentFile(), file.getName() + "." + UUID.randomUUID() + ".pending");
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(report.toString(2).getBytes(StandardCharsets.UTF_8)); output.getFD().sync();
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            reportFile = file;
        }
        void save() throws Exception { check(directory != null, "Evidence directory unavailable"); writeReport(new File(directory, "report.json")); }
        String hashArgument(String name) {
            String value = arguments.getString(name);
            check(value != null && value.matches("[0-9a-f]{64}"), "Missing reviewed " + name); return value;
        }
        JSONObject identity() throws Exception {
            check(remote.getProtocolVersion() == protocol, "Runtime protocol changed");
            JSONObject state = new JSONObject(remote.getState());
            check(state.getBoolean("connected") && state.getInt("api") >= 102 &&
                "system_server".equals(state.getString("environment")) && !state.getBoolean("faulted") &&
                state.getLong("runtimeGeneration") > 0 && CapabilityRuntimePolicy.accepts(
                    arguments.getString("retainedRuntimePolicy"), scope, arguments.getString("capabilityTextSystemMode", "text"),
                    arguments.getString("expectedApkSha256"), arguments.getString("retainedModuleApkSha256"), generation,
                    state.getLong("runtimeGeneration"), state.getString("reloadState"), state.optString("reloadReason")),
                "Runtime identity unavailable");
            if (generation != 0) check(state.getLong("runtimeGeneration") == generation, "Runtime generation changed");
            return state;
        }
        IBinder discover() throws Exception {
            try {
                Object found=Class.forName("android.os.ServiceManager").getMethod("checkService",String.class).invoke(null,"hukori.runtime.v3");
                if(found instanceof IBinder && "com.hewei.hukori.ipc.IHukoriRuntime".equals(((IBinder)found).getInterfaceDescriptor()))return (IBinder)found;
            } catch(ReflectiveOperationException | SecurityException error) {
                report.put("serviceManagerDiscoveryError",trace(error)); save();
            }
            ArrayBlockingQueue<Boolean> ready=new ArrayBlockingQueue<>(1);
            discoveryObserver=new ContentObserver(null) {
                @Override public void onChange(boolean selfChange) { ready.offer(Boolean.TRUE); }
                @Override public void onChange(boolean selfChange, Uri uri) { ready.offer(Boolean.TRUE); }
            };
            // Repository.connect emits this existing notification after publishing the Binder.
            // Subscribe before the initial read so the startup event cannot be missed.
            discoveryAttempted=true;
            context.getContentResolver().registerContentObserver(
                Uri.parse("content://com.hewei.hukori.bridge/"+Protocol.PEER_READY_PATH),false,discoveryObserver);
            long began=SystemClock.elapsedRealtimeNanos();
            long deadline=began+TimeUnit.SECONDS.toNanos(10);
            int notifications=0;
            boolean requested=false;
            JSONArray reads=new JSONArray();report.put("discoveryReads",reads);
            while(true) {
                Bundle reply=context.getContentResolver().call(Uri.parse("content://com.hewei.hukori.bridge"),Protocol.CONNECT,null,null);
                IBinder binder=reply==null?null:reply.getBinder(Protocol.BINDER);
                reads.put(object("elapsedNanos",SystemClock.elapsedRealtimeNanos()-began,"notifications",notifications,
                    "binderPresent",binder!=null,"replyKeys",reply==null?new JSONArray():new JSONArray(reply.keySet())));
                report.put("discoveryNotifications",notifications);save();
                if(binder!=null) {
                    report.put("discoveryNotifications",notifications);save();
                    discoveryRemovalAttempted=true;
                    context.getContentResolver().unregisterContentObserver(discoveryObserver);discoveryRemoved=true;
                    return binder;
                }
                if(!requested) {
                    // One explicit demand on the existing authenticated manager-ready path.
                    // A startup broadcast is not this fixture's connection acknowledgement.
                    requested=true;report.put("discoveryRequestCount",1);save();
                    context.sendBroadcast(new Intent(Protocol.MANAGER_READY).setPackage("android"));
                }
                long remaining=deadline-SystemClock.elapsedRealtimeNanos();
                check(remaining>0 && ready.poll(remaining,TimeUnit.NANOSECONDS)!=null,
                    "Runtime unavailable after bounded connection-event wait; no activation or retry");
                notifications++;
            }
        }
        JSONObject terminal(String id) throws Exception {
            long deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(30);
            while (true) {
                JSONArray records = new JSONArray(remote.getExecutionRecords(new String[]{id}));
                JSONObject match = null;
                for (int i = 0; i < records.length(); i++) {
                    JSONObject value = records.getJSONObject(i);
                    if (id.equals(value.getString("id"))) { check(match == null, "Duplicate execution identity"); match = value; }
                }
                if (match != null && !"RUNNING".equals(match.getString("status"))) return match;
                long remaining = deadline - SystemClock.elapsedRealtimeNanos();
                check(remaining > 0 && events.poll(remaining, TimeUnit.NANOSECONDS) != null,
                    "No terminal execution event; preserve pending identity and do not resubmit");
                // Only a real execution notification permits another read, never a timeout tick.
            }
        }
        void execute(String name, JSONArray actions, JSONArray conditions, String expected,
                     String verifier, JSONObject expectedOutputs) throws Exception {
            identity();
            JSONObject marker = object("id", UUID.randomUUID().toString(), "language", "MVEL", "source", verifier,
                "outputKey", "verified", "timeoutMs", 5000);
            actions.put(marker);
            String ruleId = "hukori-capability-text-" + runId + "-" + report.getJSONArray("cases").length();
            JSONObject rule = object("id", ruleId, "name", name, "hook", JSONObject.NULL,
                "triggers", new JSONArray(), "automatic", false, "enabled", false, "conditions", conditions, "actions", actions);
            events.clear();
            report.put("submittingCase", name).put("uncertainSubmission", true); save(); uncertainSubmission = true;
            long began = SystemClock.elapsedRealtimeNanos();
            String id = remote.executeDraft(rule.toString());
            check(id != null && !id.trim().isEmpty(), "Missing execution identity; do not resubmit");
            pending = id; uncertainSubmission = false;
            report.put("pendingExecution", id).put("uncertainSubmission", false); save();
            JSONObject record = terminal(id); pending = null;
            JSONObject row = object("case", name, "expectedStatus", expected, "elapsedNanos",
                SystemClock.elapsedRealtimeNanos() - began, "record", record, "passed", false);
            report.getJSONArray("cases").put(row); save();
            check(ruleId.equals(record.getString("ruleId")) && "system_server".equals(record.getString("environment")) &&
                expected.equals(record.getString("status")), "Wrong system execution result");
            JSONArray steps = record.getJSONArray("steps"); int markers = 0;
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.getJSONObject(i);
                if (marker.getString("id").equals(step.getString("nodeId"))) {
                    markers++; check("SUCCESS".equals(expected) && "true".equals(step.getJSONObject("output").getString("verified")),
                        "Wrong context verifier result");
                }
            }
            check(markers == ("SUCCESS".equals(expected) ? 1 : 0), "Missing or unexpected marker execution");
            Iterator<String> keys = expectedOutputs.keys();
            while (keys.hasNext()) {
                String key = keys.next(); int found = 0;
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject output = steps.getJSONObject(i).getJSONObject("output");
                    if (output.has(key)) {
                        found++; check(output.length() == 1 && expectedOutputs.getString(key).equals(output.getString(key)),
                            "Wrong output contract for " + key);
                    }
                }
                check(found == 1, "Missing or duplicate output " + key);
            }
            identity(); row.put("passed", true); save();
        }
        void action(String name, JSONObject node, String output) throws Exception {
            execute(name, array(node), new JSONArray(), "SUCCESS", "true", object("capText", output));
        }
        void cases() throws Exception {
            execute("ordered-unicode-pinyin-root",array(node(PROCESS,"capText","text","\u2003中文😀heLLo-WORLD\u00a0","trimSpace","true","maxLength","5","toPinyin","true","case","UPPER")),new JSONArray(),"SUCCESS","capText == 'ZHONG WEN😀HE'",object("capText","ZHONG WEN😀HE"));
            action("title-nonalphanumeric-boundary", node(PROCESS,"capText","text","ΟΣ.αΒ","case","TITLE"), "Ος.Αβ");
            action("sentence-does-not-skip-leading-codepoint", node(PROCESS,"capText","text","😀hello","case","SENTENCE"), "😀hello");
            action("pinyin-preserves-other-characters", node(PROCESS,"capText","text","中文A，测试","toPinyin","true"), "zhong wenA，ce shi");
            action("root-lowercase", node(PROCESS,"capText","text","I","case","LOWER"), "i");
            StringBuilder many = new StringBuilder(2402); for (int i=0;i<1201;i++) many.append("x ");
            execute("complete-1201-matches",array(node(MATCH,"capText","text",many.toString(),"pattern","x","mode","CONTAINS")),new JSONArray(),"SUCCESS",
                "capText['matched'] == true && capText['count'] == 1201 && capText['matches'].size() == 1201 && capText['matches'][0] == 'x' && capText['matches'][1200] == 'x'",object());
            execute("full-match-does-not-accept-substring",array(node(MATCH,"capText","text","owned-42","pattern","[0-9]+","mode","FULL")),new JSONArray(),"SUCCESS",
                "capText['matched'] == false && capText['count'] == 0 && capText['matches'].isEmpty()",object());
            action("replace-all-named-groups",node(REPLACE,"capText","text","ab cd","pattern","(?<word>\\p{L}+)","replacement","[${word}]"),"[ab] [cd]");
            execute("prior-action-context-and-numeric-group",array(node(PROCESS,"capInput","text","owned-42"),node(REPLACE,"capText","text","{capInput}","pattern","owned-([0-9]+)","replacement","done-$1")),new JSONArray(),"SUCCESS",
                "capInput == 'owned-42' && capText == 'done-42'",object("capInput","owned-42","capText","done-42"));
            execute("condition-true-boolean-only",new JSONArray(),array(node(CONDITION,"capText","text","owned-42","pattern","^owned-[0-9]+$")),"SUCCESS","capText == true",object("capText","true"));
            execute("condition-false-stops-actions",new JSONArray(),array(node(CONDITION,"capText","text","abc","pattern","^d$")),"NOT_MATCHED","true",object("capText","false"));
            execute("condition-context-reference",new JSONArray(),array(node(CONDITION,"capInput","text","owned","pattern","^owned$"),node(CONDITION,"capText","text","{capInput}","pattern","^true$")),"SUCCESS",
                "capInput == true && capText == true",object("capInput","true","capText","true"));
        }
        JSONObject ownedRule(String suffix, JSONArray actions, JSONArray conditions) throws Exception {
            return object("id","hukori-capability-owned-"+runId+"-"+suffix,"name",suffix,"hook",JSONObject.NULL,
                "triggers",new JSONArray(),"automatic",false,"enabled",false,"actions",actions,"conditions",conditions);
        }
        JSONObject marker(String value) throws Exception {
            return node(PROCESS,"capOwned","text",value);
        }
        JSONObject expression(String key,String source) throws Exception {
            return object("id",UUID.randomUUID().toString(),"language","MVEL","source",source,"outputKey",key,"timeoutMs",5000);
        }
        JSONArray stopActions(String ruleId) throws Exception {
            return array(node("system.runtime.cancel.rule","capStop","ruleId",ruleId),
                expression("capStopCount","capStop['requested']"),expression("capStopAccepted","capStop['status'] == 'CANCEL_REQUESTED'"));
        }
        JSONObject delay(long millis) throws Exception {
            JSONObject node=node("time.delay","capDelay","duration",Long.toString(millis),"unit","MS","mode","NORMAL");
            node.put("timeoutMs",35000);return node;
        }
        String submitOwned(JSONObject rule) throws Exception {
            identity();events.clear();uncertainSubmission=true;
            report.put("uncertainSubmission",true).put("submittingRule",rule.getString("id"));save();
            String id=remote.executeDraft(rule.toString());
            check(id!=null && !id.trim().isEmpty() && !ownedExecutions.containsKey(id),"Unknown/duplicate owned submission");
            ownedExecutions.put(id,rule.getString("id"));uncertainSubmission=false;
            report.put("uncertainSubmission",false).put("pendingOwnedExecutions",new JSONArray(ownedExecutions.keySet()));save();
            return id;
        }
        JSONObject ownedTerminal(String id) throws Exception {
            String ruleId=ownedExecutions.get(id);check(ruleId!=null,"Not an owned execution");
            JSONObject value=terminal(id);
            check(ruleId.equals(value.getString("ruleId")) && "system_server".equals(value.getString("environment")),"Wrong owned execution identity");
            ownedExecutions.remove(id);return value;
        }
        JSONObject runningOwned(String id) throws Exception {
            check(ownedExecutions.containsKey(id),"Not an owned execution");
            long deadline=SystemClock.elapsedRealtimeNanos()+TimeUnit.SECONDS.toNanos(10);
            while(true) {
                JSONArray records=new JSONArray(remote.getExecutionRecords(new String[]{id}));
                for(int i=0;i<records.length();i++) {
                    JSONObject record=records.getJSONObject(i);
                    if(id.equals(record.getString("id"))) {
                        check(ownedExecutions.get(id).equals(record.getString("ruleId")) && "system_server".equals(record.getString("environment")) &&
                            "RUNNING".equals(record.getString("status")),"Owned instance is not running");return record;
                    }
                }
                long left=deadline-SystemClock.elapsedRealtimeNanos();
                check(left>0 && events.poll(left,TimeUnit.NANOSECONDS)!=null,"No owned start event");
            }
        }
        String output(JSONObject record,String key) throws Exception {
            String value=null;JSONArray steps=record.getJSONArray("steps");
            for(int i=0;i<steps.length();i++) {
                JSONObject fields=steps.getJSONObject(i).getJSONObject("output");
                if(fields.has(key)) {check(value==null,"Duplicate output "+key);value=fields.getString(key);}
            }
            return value;
        }
        JSONObject oneOwned(String suffix,JSONArray actions,JSONArray conditions,String expected) throws Exception {
            JSONObject record=ownedTerminal(submitOwned(ownedRule(suffix,actions,conditions)));
            check(expected.equals(record.getString("status")),"Wrong owned status: "+suffix+": "+record.toString());return record;
        }
        void controlRow(String name,JSONObject details) throws Exception {
            details.put("case",name).put("passed",true);report.getJSONArray("cases").put(details);save();
        }
        int displayState() {
            Display display=context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            check(display!=null,"Default display unavailable");return display.getState();
        }
        void controlCases() throws Exception {
            JSONObject a=ownedRule("a",array(delay(30000),marker("cancelled-a-must-not-run")),new JSONArray());
            JSONObject b=ownedRule("b",array(delay(15000),marker("other-id-completed")),new JSONArray());
            String first=submitOwned(a),second=submitOwned(a),other=submitOwned(b);
            JSONObject firstBefore=runningOwned(first),duplicate=ownedTerminal(second),otherBefore=runningOwned(other);
            check("SKIPPED".equals(duplicate.getString("status")) && output(duplicate,"capOwned")==null,"Concurrent duplicate did not preserve SkipNew admission");
            String target=a.getString("id");
            JSONObject stop=oneOwned("stop-a",stopActions(target),new JSONArray(),"SUCCESS");
            check("1".equals(output(stop,"capStopCount")) && "true".equals(output(stop,"capStopAccepted")),"Wrong cancellation count");
            JSONObject firstAfter=ownedTerminal(first);
            check("CANCELLED".equals(firstAfter.getString("status")) && output(firstAfter,"capOwned")==null,"Cancelled instance ran later actions");
            JSONObject otherAfter=runningOwned(other);
            controlRow("stop-selected-instance-and-admission",object("targetRuleId",target,"stopRecord",stop,"before",array(firstBefore),"after",array(firstAfter),"duplicate",duplicate));
            JSONObject otherTerminal=ownedTerminal(other);
            check("SUCCESS".equals(otherTerminal.getString("status")) && "other-id-completed".equals(output(otherTerminal,"capOwned")),"Other ID was cancelled");
            controlRow("other-id-remains-running-and-completes",object("before",otherBefore,"afterStop",otherAfter,"terminal",otherTerminal));
            JSONObject again=oneOwned("stop-a-again",stopActions(target),new JSONArray(),"SUCCESS");
            check("0".equals(output(again,"capStopCount")) && "true".equals(output(again,"capStopAccepted")),"Repeated stop is not idempotent");
            controlRow("repeated-stop-is-idempotent",object("record",again));
            JSONObject later=ownedTerminal(submitOwned(ownedRule("a",array(marker("same-id-restarted")),new JSONArray())));
            check("SUCCESS".equals(later.getString("status")) && "same-id-restarted".equals(output(later,"capOwned")),"Later same ID was suppressed");
            controlRow("same-id-can-start-again",object("record",later));
            JSONObject self=ownedRule("self-stop",new JSONArray(),new JSONArray());
            self.put("actions",array(node("system.runtime.cancel.rule","capStop","ruleId",self.getString("id")),marker("self-after-must-not-run")));
            JSONObject selfResult=ownedTerminal(submitOwned(self));
            check("CANCELLED".equals(selfResult.getString("status")) && output(selfResult,"capOwned")==null,"Self stop ran next action");
            controlRow("self-stop-skips-next-action",object("record",selfResult));
            int displayBefore=displayState();
            check(displayBefore==Display.STATE_ON || displayBefore==Display.STATE_OFF,"Display is in unsupported transition/doze state");
            long began=SystemClock.elapsedRealtimeNanos();
            JSONObject read=oneOwned("screen-read",array(node("system.screen.on_time.read","capScreen","mode","CONTINUOUS")),new JSONArray(),"SUCCESS");
            long firstSeconds=Long.parseLong(output(read,"capScreen"));check(firstSeconds>=0,"Negative screen duration");
            controlRow("continuous-screen-read",object("record",read,"displayState",displayBefore,"seconds",firstSeconds));
            JSONObject next=oneOwned("screen-read-later",array(delay(1200),node("system.screen.on_time.read","capScreen","mode","CONTINUOUS")),new JSONArray(),"SUCCESS");
            long nextSeconds=Long.parseLong(output(next,"capScreen")),elapsed=SystemClock.elapsedRealtimeNanos()-began;
            int displayAfter=displayState();check(displayAfter==displayBefore,"Display changed during read checks");
            if(displayBefore==Display.STATE_ON)check(nextSeconds>=firstSeconds+1 && nextSeconds-firstSeconds<=TimeUnit.NANOSECONDS.toSeconds(elapsed)+1,"Continuous duration did not advance correctly");
            else check(firstSeconds==0 && nextSeconds==0,"Screen-off duration must be zero");
            controlRow("continuous-screen-progress",object("record",next,"displayState",displayAfter,"seconds",nextSeconds,"elapsedNanos",elapsed));
            String zeroStatus=displayBefore==Display.STATE_ON?"SUCCESS":"NOT_MATCHED";
            JSONObject zero=oneOwned("screen-zero",array(marker("screen-condition-ran")),array(node("system.screen.on_time.condition","capCondition","seconds","0")),zeroStatus);
            check(Boolean.toString(displayBefore==Display.STATE_ON).equals(output(zero,"capCondition")) &&
                (displayBefore==Display.STATE_ON?"screen-condition-ran".equals(output(zero,"capOwned")):output(zero,"capOwned")==null),"Wrong zero-threshold condition");
            controlRow("screen-condition-current-state",object("record",zero,"displayState",displayBefore));
            JSONObject high=oneOwned("screen-high",array(marker("high-threshold-must-not-run")),array(node("system.screen.on_time.condition","capCondition","seconds","9223372036854775")),"NOT_MATCHED");
            check("false".equals(output(high,"capCondition")) && output(high,"capOwned")==null,"Impossible threshold ran actions");
            check(displayState()==displayBefore,"Display changed during condition checks");
            controlRow("screen-condition-unmet-skips-actions",object("record",high));
        }
        void run() throws Exception {
            try {
                check("com.hewei.hukori".equals(context.getPackageName()), "Requires the formal manager identity");
                boolean broadcastScope = CapabilityBroadcastSystemChecks.SCOPE.equals(scope);
                boolean approvedDevice = "GM1910".equals(Build.MODEL) && "guacamoleb".equals(Build.DEVICE) ||
                    broadcastScope && "Pixel 4".equals(Build.MODEL) && "flame".equals(Build.DEVICE);
                check(approvedDevice, "Wrong physical device for reviewed scope");
                if (broadcastScope) check(Build.MODEL.equals(arguments.getString("expectedDeviceModel")) &&
                    Build.DEVICE.equals(arguments.getString("expectedDeviceCode")), "Claimed broadcast device changed");
                check(SCOPE.equals(scope) || CONTROL_SCOPE.equals(scope) || COMBINED_SCOPE.equals(scope) || CapabilityAutoRuleSystemChecks.SCOPE.equals(scope) || CapabilityEditorSystemChecks.SCOPE.equals(scope) || CapabilityScreenTimeSystemChecks.accepts(scope) || CapabilityShareSystemChecks.SCOPE.equals(scope) || broadcastScope, "Wrong reviewed scope");
                String expectedApk = hashArgument("expectedApkSha256");
                String mode = arguments.getString("capabilityTextSystemMode", "text");
                check("inspect".equals(mode) || "text".equals(mode) || "inspect-text".equals(mode), "Wrong mode");
                String activation = "inspect".equals(mode) ? null : hashArgument("activationEvidenceSha256");
                String authorization = hashArgument("authorizationEvidenceSha256");
                if ("text".equals(mode)) { generation = Long.parseLong(arguments.getString("expectedRuntimeGeneration")); check(generation > 0, "Missing generation"); }
                protocol = Integer.parseInt(arguments.getString("expectedRuntimeProtocol"));
                check(protocol == Protocol.RUNTIME_VERSION, "Protocol differs from compiled contract");
                check(expectedApk.equals(sha(new File(context.getApplicationInfo().sourceDir))), "Installed APK changed");
                File external = context.getExternalFilesDir(null); check(external != null, "External evidence storage unavailable");
                directory = new File(external, "capability-text-system-" + runId);
                check(directory.mkdirs() && directory.isDirectory(), "Cannot create fresh evidence directory");
                report.put("apkSha256", expectedApk).put("activationEvidenceSha256", activation == null ? JSONObject.NULL : activation)
                    .put("authorizationEvidenceSha256", authorization).put("mode", mode).put("pid", Process.myPid()).put("status", "checking-runtime"); save();
                if (arguments.containsKey("retainedRuntimePolicy")) {
                    report.put("retainedRuntimePolicy", arguments.getString("retainedRuntimePolicy"))
                        .put("retainedModuleApkSha256", hashArgument("retainedModuleApkSha256")); save();
                }
                IBinder binder=discover();
                remote=IHukoriRuntime.Stub.asInterface(binder);
                JSONObject before=identity(); generation=before.getLong("runtimeGeneration");
                report.put("runtimeBefore",before).put("runtimeProtocol",protocol).put("status","inspect".equals(mode)?"inspected":"running"); save();
                if (!"inspect".equals(mode)) {
                    registrationAttempted=true; remote.registerExecutionListener(listener);
                    if(broadcastScope) { broadcastChecks=new CapabilityBroadcastSystemChecks(this);broadcastChecks.run(); }
                    else if(CapabilityAutoRuleSystemChecks.SCOPE.equals(scope)) { autoChecks=new CapabilityAutoRuleSystemChecks(this);autoChecks.run(); }
                    else if(CapabilityEditorSystemChecks.SCOPE.equals(scope)) { editorChecks=new CapabilityEditorSystemChecks(this);editorChecks.run(); }
                    else if(CapabilityShareSystemChecks.SCOPE.equals(scope)) { shareChecks=new CapabilityShareSystemChecks(this);shareChecks.run(); }
                    else if(CapabilityScreenTimeSystemChecks.accepts(scope)) new CapabilityScreenTimeSystemChecks(this).run();
                    else if(COMBINED_SCOPE.equals(scope)) { cases();controlCases(); }
                    else if(CONTROL_SCOPE.equals(scope)) controlCases(); else cases();
                    check(report.getJSONArray("cases").length()==(broadcastScope?CapabilityBroadcastSystemChecks.CASE_COUNT:CapabilityEditorSystemChecks.SCOPE.equals(scope)?CapabilityEditorSystemChecks.CASE_COUNT:CapabilityShareSystemChecks.SCOPE.equals(scope)?3:CapabilityScreenTimeSystemChecks.accepts(scope)?CapabilityScreenTimeSystemChecks.count(scope):CapabilityAutoRuleSystemChecks.SCOPE.equals(scope)?8:COMBINED_SCOPE.equals(scope)?21:CONTROL_SCOPE.equals(scope)?9:12),"Missing cases");
                    report.put("runtimeAfter",identity()).put("status","passed");
                }
            } catch (Throwable error) { failure=error; report.put("status","failed").put("error",trace(error)); }
            finally {
                if((CONTROL_SCOPE.equals(scope) || COMBINED_SCOPE.equals(scope) || autoChecks!=null || editorChecks!=null || shareChecks!=null || broadcastChecks!=null || CapabilityScreenTimeSystemChecks.accepts(scope)) && remote!=null) {
                    for(String id:new ArrayList<>(ownedExecutions.keySet())) try {
                        remote.cancel(id); JSONObject record=terminal(id);
                        check(!"RUNNING".equals(record.getString("status")),"Owned cancellation has no terminal record");
                        report.put("cleanupRecord-"+id,record);ownedExecutions.remove(id);
                    } catch(Throwable error) {
                        report.put("ownedCleanupError-"+id,trace(error));
                        if(failure==null)failure=error;else failure.addSuppressed(error);
                    }
                }
                if(broadcastChecks!=null)try{broadcastChecks.cleanup();}catch(Throwable error){report.put("broadcastCleanupError",trace(error));if(failure==null)failure=error;else failure.addSuppressed(error);}
                if(autoChecks!=null)try{autoChecks.cleanup();}catch(Throwable error){report.put("autoCleanupError",trace(error));if(failure==null)failure=error;else failure.addSuppressed(error);}
                if(shareChecks!=null)try{shareChecks.cleanup();}catch(Throwable error){report.put("shareCleanupError",trace(error));if(failure==null)failure=error;else failure.addSuppressed(error);}
                if(editorChecks!=null)try{editorChecks.cleanup();}catch(Throwable error){report.put("editorCleanupError",trace(error));if(failure==null)failure=error;else failure.addSuppressed(error);}
                if (registrationAttempted) try { remote.unregisterExecutionListener(listener); listenerRemoved=true; }
                catch (Throwable error) { report.put("listenerCleanupError",trace(error)); if(failure==null)failure=error;else failure.addSuppressed(error); }
                if(discoveryAttempted && !discoveryRemoved)try {
                    discoveryRemovalAttempted=true;
                    context.getContentResolver().unregisterContentObserver(discoveryObserver);discoveryRemoved=true;
                } catch(Throwable error) {
                    report.put("discoveryCleanupError",trace(error));if(failure==null)failure=error;else failure.addSuppressed(error);
                }
                report.put("discoveryRegistrationAttempted",discoveryAttempted).put("discoveryObserverRemoved",discoveryRemoved);
                report.put("pendingOwnedExecutions",new JSONArray(ownedExecutions.keySet()));
                boolean complete=!uncertainSubmission && pending==null && ownedExecutions.isEmpty() && (!registrationAttempted || listenerRemoved)
                    && (!discoveryAttempted || discoveryRemoved) && (autoChecks==null || autoChecks.cleaned()) && (editorChecks==null || editorChecks.cleaned()) && (shareChecks==null || shareChecks.cleaned()) && (broadcastChecks==null || broadcastChecks.cleaned());
                report.put("pendingExecution",pending==null?JSONObject.NULL:pending).put("uncertainSubmission",uncertainSubmission)
                    .put("listenerRegistrationAttempted",registrationAttempted).put("listenerRemoved",listenerRemoved).put("cleanupComplete",complete)
                    .put("resourceBoundary","Manager listener and own terminal executions only; shared worker idle retirement is not attested");
                if(failure!=null || !complete)report.put("status","failed");
                try { save(); } catch(Throwable error) {
                    if(failure==null)failure=error;else failure.addSuppressed(error);
                    report.put("status","failed").put("evidenceWriteError",trace(error));
                    try { writeReport(new File(context.getFilesDir(),"capability-text-system-"+runId+"-failure.json")); }
                    catch(Throwable fallback) { error.addSuppressed(fallback); reportFile=null; }
                }
                Bundle result=new Bundle();
                result.putString("stream","HUKORI_CAPABILITY_TEXT_SYSTEM "+report.getString("status")+" "+(reportFile==null?"no-durable-report":reportFile.getAbsolutePath()));
                result.putBoolean("cleanupComplete",complete);result.putBoolean("evidenceSaved",reportFile!=null);
                if(failure!=null){String text=trace(failure);result.putString("failure",text.substring(0,Math.min(16384,text.length())));}
                runner.finish(failure==null && complete?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
            }
        }
    }
}
