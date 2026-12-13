package com.hewei.hukori.validation;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import com.hewei.hukori.ipc.IHukoriStore;
import com.hewei.hukori.ipc.Protocol;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static com.hewei.hukori.validation.CapabilityStoreWire.*;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.*;

/** Own random actions/rules and a test receiver; never enrolls an admin or submits bad passwords. */
final class CapabilityBroadcastSystemChecks {
    static final String SCOPE = "owned-broadcast-v1";
    static final int CASE_COUNT = 8;
    final Run r;
    final int user = Process.myUid() / 100000;
    final String prefix, action;
    final Map<String, byte[]> definitions = new LinkedHashMap<>();
    final Set<String> pendingMutations = new LinkedHashSet<>();
    final Set<String> observed = new LinkedHashSet<>();
    final JSONArray mutations = new JSONArray();
    IHukoriStore store;
    String barrierExecution;
    BroadcastReceiver readyReceiver;

    CapabilityBroadcastSystemChecks(Run run) {
        r = run;
        prefix = "hukori-broadcast-" + r.runId;
        action = "com.hewei.hukori.OWNED_" + r.runId;
    }
    Writer request(String operation) {
        return new Writer().number(1, 1).text(2, operation).number(3, user);
    }
    Message query(Writer request) throws Exception {
        Message reply = decode(store.request(request.build()));
        check(reply.number(1) == 1 && reply.number(15) == 3, "Wrong store protocol");
        return reply;
    }
    void success(Message reply) throws Exception {
        check(reply.text(2).isEmpty(), "Store operation failed: " + reply.text(2) + ": " + reply.text(3));
    }
    void state() throws Exception {
        r.report.put("broadcastOwnedState", object("prefix", prefix, "actions", action,
            "remainingDefinitions", new JSONArray(definitions.keySet()),
            "uncertainMutations", new JSONArray(pendingMutations), "mutations", mutations,
            "readyReceiverOwned", readyReceiver != null, "barrierExecution", barrierExecution == null ? JSONObject.NULL : barrierExecution));
        r.save();
    }
    JSONObject spec(String mode, String value) throws Exception {
        return object("provider", "system.broadcast", "broadcast", object("mode", mode,
            "receiverActions", new JSONArray().put(value), "actions", new JSONArray().put(value)));
    }
    byte[] rule(String id, boolean enabled, JSONObject... specs) {
        String[] configurations = new String[specs.length];
        for (int i = 0; i < specs.length; i++) configurations[i] = specs[i].toString();
        return CapabilityBroadcastRule.encode(prefix, id, enabled, configurations);
    }
    void verifyOwned(String id, byte[] payload) throws Exception {
        Message actual = decode(payload), card = actual.message(2);
        check(id.startsWith(prefix + ".") && id.equals(card.text(1)) && id.equals(card.text(2)) &&
            prefix.equals(card.text(3)) && card.number(11) == 0 && actual.number(11) == 1,
            "Owned definition identity changed; preserve it");
        Message expected = decode(definitions.get(id));
        check(actual.repeatedBytes(7).isEmpty() && actual.repeatedBytes(8).size() == 1 &&
            actual.repeatedBytes(9).size() == expected.repeatedBytes(9).size(), "Owned body structure changed");
        Message node = decode(actual.repeatedBytes(8).get(0)), original = decode(expected.repeatedBytes(8).get(0));
        check(node.text(1).equals(original.text(1)) && node.text(14).equals(original.text(14)) &&
            node.text(10).equals(original.text(10)) && node.number(4) == 1 &&
            subset(new JSONObject(node.text(15)), new JSONObject(original.text(15))), "Owned action body changed");
        for (int i = 0; i < actual.repeatedBytes(9).size(); i++) {
            Message a = decode(actual.repeatedBytes(9).get(i)), b = decode(expected.repeatedBytes(9).get(i));
            check(a.text(1).equals(b.text(1)) && a.number(2) == 1 &&
                subset(new JSONObject(a.text(3)), new JSONObject(b.text(3))), "Owned trigger body changed");
        }
    }
    boolean subset(Object actual, Object expected) throws Exception {
        if (expected instanceof JSONObject) {
            if (!(actual instanceof JSONObject)) return false;
            java.util.Iterator<String> keys = ((JSONObject) expected).keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (!((JSONObject) actual).has(key) || !subset(((JSONObject) actual).get(key), ((JSONObject) expected).get(key))) return false;
            }
            return true;
        }
        if (expected instanceof JSONArray) {
            if (!(actual instanceof JSONArray) || ((JSONArray) actual).length() != ((JSONArray) expected).length()) return false;
            for (int i = 0; i < ((JSONArray) expected).length(); i++)
                if (!subset(((JSONArray) actual).get(i), ((JSONArray) expected).get(i))) return false;
            return true;
        }
        return expected.equals(actual);
    }
    void commit(String label, byte[] bytes) throws Exception {
        String id = prefix + "." + label;
        Message current = query(request("rule").text(5, id));
        if (definitions.containsKey(id)) { success(current); verifyOwned(id, current.bytes(7)); }
        else check("not_found".equals(current.text(2)), "Owned ID already exists");
        Message status = query(request("status")); success(status);
        Writer mutation = new Writer().number(1, status.number(4)).text(6, UUID.randomUUID().toString());
        if (bytes == null) mutation.text(3, id); else mutation.bytes(2, bytes);
        pendingMutations.add(id); state();
        Message reply = query(request("commit").bytes(6, mutation.build()));
        r.report.put("broadcastLastStoreReply", object("id", id, "deleting", bytes == null,
            "error", reply.text(2), "message", reply.text(3), "generation", reply.number(4)));
        r.save();
        success(reply);
        Message done = reply.message(6);
        check(done.number(3) == 1 && done.number(2) > status.number(4) &&
            done.repeatedBytes(4).size() == 1 && id.equals(textBytes(done.repeatedBytes(4).get(0))),
            "Single-ID durable commit was not acknowledged");
        pendingMutations.remove(id);
        if (bytes == null) definitions.remove(id); else definitions.put(id, bytes);
        mutations.put(object("id", id, "deleted", bytes == null, "generation", done.number(2))); state();
        readyBarrier();
    }
    void put(String label, boolean enabled, JSONObject... specs) throws Exception {
        commit(label, rule(prefix + "." + label, enabled, specs));
    }
    void stopBarrier() throws Exception {
        Throwable failure = null;
        if (barrierExecution != null) {
            try {
                if (r.ownedExecutions.containsKey(barrierExecution)) {
                    r.remote.cancel(barrierExecution);
                    r.ownedTerminal(barrierExecution);
                }
                barrierExecution = null;
            } catch (Throwable error) { failure = error; }
        }
        if (readyReceiver != null) {
            try {
                r.context.unregisterReceiver(readyReceiver);
                readyReceiver = null;
            } catch (Throwable error) {
                if (failure == null) failure = error; else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw new IllegalStateException("Broadcast readiness cleanup failed", failure);
    }
    void readyBarrier() throws Exception {
        stopBarrier();
        // Keep this impossible wait alive during sends: closing it would enqueue another
        // plan revision and could discard the very occurrence under test. A public, own
        // ready broadcast is sent only after the source-preparation future completes.
        String readyAction = action + ".ready." + UUID.randomUUID();
        CountDownLatch ready = new CountDownLatch(1);
        readyReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (readyAction.equals(intent.getAction())) ready.countDown();
            }
        };
        if (Build.VERSION.SDK_INT >= 33) r.context.registerReceiver(readyReceiver, new IntentFilter(readyAction), Context.RECEIVER_EXPORTED);
        else r.context.registerReceiver(readyReceiver, new IntentFilter(readyAction));
        JSONObject impossible = object("provider", "system.broadcast", "textMatchers", object("action",
            object("patterns", new JSONArray().put(action + ".never1").put(action + ".never2"),
                "mode", "EXACT", "combination", "ALL")));
        String signal = "context.sendBroadcast(new android.content.Intent('" + readyAction +
            "').setPackage('com.hewei.hukori')); false";
        JSONObject wait = object("condition", object("id", UUID.randomUUID().toString(),
            "node", r.expression("capReadyCondition", signal)), "timeoutMs", "30000", "wakeEvents",
            array(object("id", UUID.randomUUID().toString(), "spec", impossible)));
        JSONObject node = node("flow.wait_until", "capReady", "spec", wait).put("timeoutMs", 30000);
        barrierExecution = r.submitOwned(r.ownedRule("broadcast-ready-" + UUID.randomUUID(), array(node), new JSONArray()));
        state();
        check(ready.await(10, TimeUnit.SECONDS), "Broadcast sources were not prepared");
        r.context.unregisterReceiver(readyReceiver);
        readyReceiver = null;
        state();
    }
    void send(Intent intent) throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        int[] result = new int[1]; String[] data = new String[1]; boolean[] intact = new boolean[1];
        BroadcastReceiver end = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent delivered) {
                result[0] = getResultCode(); data[0] = getResultData();
                Bundle extras = getResultExtras(false);
                intact[0] = extras != null && "unchanged".equals(extras.getString("owned"));
                completed.countDown();
            }
        };
        Bundle extras = new Bundle(); extras.putString("owned", "unchanged");
        r.context.sendOrderedBroadcast(intent, null, end, new Handler(Looper.getMainLooper()), 71, "unchanged", extras);
        check(completed.await(10, TimeUnit.SECONDS), "Ordered broadcast did not complete");
        check(result[0] == 71 && "unchanged".equals(data[0]) && intact[0], "Ordered result changed");
    }
    JSONArray collect() throws Exception {
        JSONArray found = new JSONArray(), records = new JSONArray(r.remote.getRecords());
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            String ruleId = record.getString("ruleId"), id = record.getString("id");
            if (!ruleId.startsWith(prefix + ".") || observed.contains(id)) continue;
            check(definitions.containsKey(ruleId), "Deleted owned rule executed");
            r.ownedExecutions.put(id, ruleId);
            JSONObject terminal = r.ownedTerminal(id);
            check("SUCCESS".equals(terminal.getString("status")), "Broadcast action failed");
            JSONObject event = terminal.getJSONObject("triggerEvent");
            check("system.broadcast".equals(event.getString("provider")) && event.getInt("userId") == user,
                "Wrong event origin");
            String mode = event.getJSONObject("values").getString("broadcastMode");
            check(mode.equals(r.output(terminal, "capBroadcast")), "Stage output differs from capture");
            observed.add(id); found.put(terminal);
        }
        return found;
    }
    JSONArray expect(int count) throws Exception {
        JSONArray result = new JSONArray();
        long deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(10);
        while (result.length() < count) {
            JSONArray next = collect();
            for (int i = 0; i < next.length(); i++) result.put(next.getJSONObject(i));
            if (result.length() >= count) break;
            long left = deadline - SystemClock.elapsedRealtimeNanos();
            check(left > 0 && r.events.poll(left, TimeUnit.NANOSECONDS) != null, "Missing broadcast execution");
        }
        // A bounded negative-observation window, awakened only by real execution notifications.
        long quietEnd = SystemClock.elapsedRealtimeNanos() + TimeUnit.MILLISECONDS.toNanos(500);
        int reads = 0;
        while (true) {
            check(++reads <= 128, "Execution notification budget exceeded");
            JSONArray extra = collect();
            for (int i = 0; i < extra.length(); i++) result.put(extra.getJSONObject(i));
            long left = quietEnd - SystemClock.elapsedRealtimeNanos();
            if (left <= 0 || r.events.poll(left, TimeUnit.NANOSECONDS) == null) break;
        }
        check(result.length() == count, "Unexpected/duplicate broadcasts: expected " + count + ", found " + result.length());
        return result;
    }
    Intent explicit() {
        return new Intent(action).setComponent(new ComponentName(r.runner.getContext().getPackageName(),
            CapabilityBroadcastTargetReceiver.class.getName()));
    }
    void run() throws Exception {
        Bundle bridge = r.context.getContentResolver().call(Uri.parse("content://com.hewei.hukori.bridge"), Protocol.CONNECT, null, null);
        check(bridge != null && bridge.getBinder(Protocol.STORE_BINDER) != null, "Store Binder missing");
        store = IHukoriStore.Stub.asInterface(bridge.getBinder(Protocol.STORE_BINDER));
        check(store.getTransportVersion() == 3, "Wrong store transport");
        r.report.put("broadcastBefore", r.identity());
        if ("true".equals(r.arguments.getString("broadcastArtBenchmark"))) {
            r.report.put("broadcastArtBenchmark", BroadcastArtChecks.run());
            r.save();
        }
        JSONObject ordinary = spec("RECEIVER", action), high = spec("PRIVILEGED", action);
        put("receiver", false, ordinary, ordinary);
        send(new Intent(action)); r.controlRow("broadcast-disabled", object("records", expect(0)));
        put("receiver", true, ordinary, ordinary);
        send(new Intent(action)); JSONArray merged = expect(1);
        check(merged.getJSONObject(0).getJSONObject("triggerEvent").getJSONArray("triggerIds").length() == 2, "Same-rule triggers lost");
        r.controlRow("broadcast-ordinary-dedup", object("records", merged));
        put("high", true, high);
        send(new Intent(action)); r.controlRow("broadcast-two-stages", object("records", expect(2)));
        send(explicit()); JSONArray directed = expect(1);
        check("PRIVILEGED".equals(directed.getJSONObject(0).getJSONObject("triggerEvent").getJSONObject("values").getString("broadcastMode")), "Explicit broadcast reached ordinary receiver");
        r.controlRow("broadcast-explicit-target", object("records", directed));
        JSONObject extra = spec("RECEIVER", action); extra.getJSONObject("broadcast").put("extras", object("owned", "match"));
        put("receiver", true, extra, extra);
        send(new Intent(action).putExtra("owned", "miss")); expect(1);
        send(new Intent(action).putExtra("owned", "match")); r.controlRow("broadcast-extras", object("records", expect(2)));
        JSONObject data = spec("RECEIVER", action + ".data");
        data.getJSONObject("broadcast").put("schemes", new JSONArray().put("hukori-owned"))
            .put("categories", new JSONArray().put("hukori.owned.category"));
        put("data", true, data);
        send(new Intent(action + ".data")); expect(0);
        send(new Intent(action + ".data", Uri.parse("hukori-owned:item")).addCategory("hukori.owned.category"));
        r.controlRow("broadcast-data-filter", object("records", expect(1)));
        commit("high", null); send(explicit()); expect(0);
        send(new Intent(action).putExtra("owned", "match")); r.controlRow("broadcast-high-retirement", object("records", expect(1)));
        cleanup(); send(new Intent(action).putExtra("owned", "match")); send(explicit());
        r.controlRow("broadcast-last-owner-cleanup", object("records", expect(0), "runtime", r.identity()));
    }
    void reconcileAbsentMutations() throws Exception {
        for (String id : new ArrayList<>(pendingMutations)) {
            // A returned error does not prove the transaction was rejected before writing.
            // Only an exact-ID absence clears uncertainty; an existing body is preserved.
            Message current = query(request("rule").text(5, id));
            r.report.put("broadcastMutationReconciliation", object("id", id,
                "error", current.text(2), "message", current.text(3)));
            if ("not_found".equals(current.text(2))) {
                pendingMutations.remove(id);
                definitions.remove(id);
            }
            state();
        }
    }
    void cleanup() throws Exception {
        Throwable failure = null;
        try { reconcileAbsentMutations(); }
        catch (Throwable error) { failure = error; }
        for (String id : new ArrayList<>(definitions.keySet())) {
            if (pendingMutations.contains(id)) continue;
            try { commit(id.substring(prefix.length() + 1), null); }
            catch (Throwable error) {
                if (failure == null) failure = error; else failure.addSuppressed(error);
            }
        }
        // A failed store request must not strand the independent ready receiver/wait.
        try { stopBarrier(); }
        catch (Throwable error) {
            if (failure == null) failure = error; else failure.addSuppressed(error);
        }
        try { reconcileAbsentMutations(); }
        catch (Throwable error) {
            if (failure == null) failure = error; else failure.addSuppressed(error);
        }
        state();
        check(pendingMutations.isEmpty(), "Uncertain owned mutations retained for reconciliation");
        if (failure != null) throw new IllegalStateException("Owned broadcast cleanup failed", failure);
    }
    boolean cleaned() { return definitions.isEmpty() && pendingMutations.isEmpty() && barrierExecution == null && readyReceiver == null; }
}
