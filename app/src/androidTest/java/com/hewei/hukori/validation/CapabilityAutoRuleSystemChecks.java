package com.hewei.hukori.validation;

import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import com.hewei.hukori.ipc.IHukoriStore;
import com.hewei.hukori.ipc.IHukoriStoreListener;
import com.hewei.hukori.ipc.IHukoriExternalReceipt;
import com.hewei.hukori.ipc.Protocol;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.*;
import static com.hewei.hukori.validation.CapabilityStoreWire.*;

/** Uses one owned definition and authenticated normal endpoints; never replaces a user snapshot. */
final class CapabilityAutoRuleSystemChecks {
    static final String SCOPE="owned-auto-rule-v1";
    final Run r;
    final String ruleId, tag, triggerId;
    final int user=Process.myUid()/100000;
    final JSONArray mutations=new JSONArray(), reads=new JSONArray(), receipts=new JSONArray();
    final ArrayBlockingQueue<Long> storeEvents=new ArrayBlockingQueue<>(32);
    final List<Receipt> pendingReceipts=new ArrayList<>();
    IHukoriStore store;
    boolean listenerAttempted, listenerRemoved, created, deleted, mutationUnknown;
    String mutationKind="";
    volatile boolean storeOverflow;
    byte[] ruleBytes;
    final IHukoriStoreListener storeListener=new IHukoriStoreListener.Stub() {
        @Override public void onStoreChanged(int changedUser,long revision) {
            if(changedUser==user && !storeEvents.offer(revision))storeOverflow=true;
        }
    };
    CapabilityAutoRuleSystemChecks(Run r) {
        this.r=r;ruleId="hukori-capability-auto-"+r.runId;tag=ruleId;triggerId="hukori-trigger-"+r.runId;
    }
    Writer request(String operation) {return new Writer().number(1,1).text(2,operation).number(3,user);}
    Message query(Writer request) throws Exception {
        Message reply=decode(store.request(request.build()));check(reply.number(1)==1 && reply.number(15)==3,"Wrong store protocol");return reply;
    }
    void success(Message reply) throws Exception {check(reply.text(2).isEmpty(),"Store failed: "+reply.text(2)+" / "+reply.text(3));}
    void state() throws Exception {
        r.report.put("ownedAutoRule",object("ruleId",ruleId,"triggerId",triggerId,"tag",tag,"userId",user,
            "created",created,"deleted",deleted,"mutationUnknown",mutationUnknown,"mutationKind",mutationKind,
            "storeListenerAttempted",listenerAttempted,"storeListenerRemoved",listenerRemoved,"storeOverflow",storeOverflow,
            "pendingReceipts",pendingReceipts.size(),"mutations",mutations,"reads",reads,"receipts",receipts));r.save();
    }
    byte[] encodeNode(JSONObject node) throws Exception {
        Writer w=new Writer().text(1,node.getString("id")).number(2,0).number(4,1).number(6,node.getLong("timeoutMs"))
            .text(10,node.getString("outputKey")).text(14,node.getString("provider"))
            .text(15,node.getJSONObject("configuration").toString());return w.build();
    }
    byte[] makeRule() throws Exception {
        byte[] card=new Writer().text(1,ruleId).text(2,ruleId).text(3,"Owned bounded system acceptance")
            .number(10,0).number(11,0).text(12,"Owned bounded system acceptance").text(13,"external.call").number(14,2).build();
        byte[] trigger=new Writer().text(1,triggerId).number(2,1).text(3,object("provider","external.call",
            "configuration",object("tag",tag)).toString()).build();
        return new Writer().number(1,2).bytes(2,card).bytes(8,encodeNode(r.delay(15000)))
            .bytes(8,encodeNode(r.marker("owned-auto-completed"))).bytes(9,trigger).number(10,1).number(11,1).build();
    }
    boolean sameConfiguration(String actual,String expected) throws Exception {
        JSONObject a=new JSONObject(actual),b=new JSONObject(expected);
        if(a.length()!=b.length())return false;
        java.util.Iterator<String> keys=b.keys();
        while(keys.hasNext()){String key=keys.next();if(!a.has(key)||!a.get(key).equals(b.get(key)))return false;}
        return true;
    }
    void ownership(byte[] payload,Boolean enabled) throws Exception {
        Message rule=decode(payload),card=rule.message(2),original=decode(ruleBytes);
        check(ruleId.equals(card.text(1)) && ruleId.equals(card.text(2)) && card.number(11)==0 && rule.number(11)==1 && rule.number(10)==1 && rule.repeatedBytes(3).isEmpty() && rule.repeatedBytes(4).isEmpty() &&
            rule.repeatedBytes(5).isEmpty() && rule.repeatedBytes(12).isEmpty(),
            "Owned rule identity changed");
        check(enabled==null || card.number(10)==(enabled?1:0),"Stored enable state differs");
        // Compare semantic node/trigger bodies: server canonicalization may add defaults.
        List<byte[]> actions=rule.repeatedBytes(8),expected=original.repeatedBytes(8);
        check(actions.size()==2 && rule.repeatedBytes(7).isEmpty(),"Owned action/condition set changed");
        for(int i=0;i<2;i++) {
            Message a=decode(actions.get(i)),b=decode(expected.get(i));
            check(a.text(1).equals(b.text(1)) && a.text(14).equals(b.text(14)) && a.text(10).equals(b.text(10)) && a.number(4)==1 &&
                a.number(6)==b.number(6) && sameConfiguration(a.text(15),b.text(15)),"Owned node changed");
        }
        List<byte[]> triggers=rule.repeatedBytes(9);check(triggers.size()==1,"Owned triggers changed");
        Message trigger=decode(triggers.get(0));JSONObject spec=new JSONObject(trigger.text(3));
        check(triggerId.equals(trigger.text(1)) && trigger.number(2)==1 && "external.call".equals(spec.getString("provider")) &&
            tag.equals(spec.getJSONObject("configuration").getString("tag")),"Owned trigger changed");
    }
    Message readRule(Boolean enabled,boolean absent) throws Exception {
        Message reply=query(request("rule").text(5,ruleId));
        JSONObject evidence=object("error",reply.text(2),"generation",reply.number(4),"expectedAbsent",absent,
            "expectedEnabled",enabled==null?JSONObject.NULL:enabled,"atNanos",SystemClock.elapsedRealtimeNanos());
        reads.put(evidence);state();
        if(absent)check("not_found".equals(reply.text(2)),"Owned ID already exists or was not deleted");
        else {
            success(reply);byte[] payload=reply.bytes(7);check(payload.length>0 && reply.number(8)==payload.length,"Incomplete owned rule read");
            ownership(payload,enabled);evidence.put("verifiedIdentity",true).put("enabled",decode(payload).message(2).number(10)==1);
        }
        state();return reply;
    }
    Message status() throws Exception {
        Message reply=query(request("status"));success(reply);
        check(reply.number(11)==0 && !reply.text(12).isEmpty() && !"pending".equals(reply.text(12)),"Store is not writable");return reply;
    }
    Message commit(boolean remove,long expected) throws Exception {
        String requestId=UUID.randomUUID().toString();Writer mutation=new Writer().number(1,expected).text(6,requestId);
        if(remove)mutation.text(3,ruleId);else mutation.bytes(2,ruleBytes);
        mutationUnknown=true;mutationKind=remove?"delete":"create";state();
        Message reply=query(request("commit").bytes(6,mutation.build()));
        // Even a malformed acknowledgement leaves uncertainty until exact-ID reconciliation.
        success(reply);Message commit=reply.message(6);List<byte[]> affected=commit.repeatedBytes(4);
        check(commit.number(3)==1 && commit.number(2)>expected && reply.number(4)==commit.number(2) && affected.size()==1 &&
            ruleId.equals(textBytes(affected.get(0))),"Unconfirmed single-ID durable commit");
        mutationUnknown=false;if(remove)deleted=true;else created=true;
        mutations.put(object("kind",mutationKind,"requestId",requestId,"expectedGeneration",expected,"generation",commit.number(2),
            "durable",true,"affectedIds",new JSONArray().put(ruleId),"commitId",commit.text(1)));state();return reply;
    }
    void storeEvent(long expected) throws Exception {
        long end=SystemClock.elapsedRealtimeNanos()+TimeUnit.SECONDS.toNanos(5);
        while(true) {
            check(!storeOverflow,"Store event overflow");long left=end-SystemClock.elapsedRealtimeNanos();
            check(left>0,"Missing commit notification");Long revision=storeEvents.poll(left,TimeUnit.NANOSECONDS);
            check(revision!=null,"Missing commit notification");if(revision>=expected)return;
        }
    }
    JSONObject switchRule(String operation,boolean enabled) throws Exception {
        JSONObject record=r.oneOwned("auto-"+operation+"-"+UUID.randomUUID(),array(
            node("system.rule.enabled.set","capSwitch","ruleId",ruleId,"operation",operation),
            r.expression("capSwitchEnabled","capSwitch['enabled']"),r.expression("capSwitchSaved","capSwitch['status'] == 'SAVED'"),
            r.expression("capSwitchId","capSwitch['ruleId']")),new JSONArray(),"SUCCESS");
        check(Boolean.toString(enabled).equals(r.output(record,"capSwitchEnabled")) && "true".equals(r.output(record,"capSwitchSaved")) &&
            ruleId.equals(r.output(record,"capSwitchId")),"Wrong switch result");
        Message read=readRule(enabled,false);storeEvent(read.number(4));return record;
    }
    final class Receipt extends IHukoriExternalReceipt.Stub {
        final String id="hukori-auto-event-"+UUID.randomUUID();
        final ArrayBlockingQueue<String> queue=new ArrayBlockingQueue<>(32);
        final JSONObject evidence;final JSONArray history=new JSONArray();
        volatile boolean overflow;JSONObject latest;boolean complete;String execution;
        Receipt(String label) throws Exception {evidence=object("label",label,"id",id,"history",history);receipts.put(evidence);}
        @Override public void onChanged(String raw) {
            if(raw==null || raw.length()>65536 || !queue.offer(raw))overflow=true;
        }
        void next(long deadline) throws Exception {
            check(!overflow && history.length()<64,"Receipt budget exceeded");long left=deadline-SystemClock.elapsedRealtimeNanos();
            check(left>0,"Missing external terminal notification");String raw=queue.poll(left,TimeUnit.NANOSECONDS);
            check(raw!=null,"Missing external terminal notification");JSONObject value=new JSONObject(raw);
            check(id.equals(value.getString("id")),"Wrong receipt identity");
            if(latest!=null)check(value.getLong("revision")>latest.getLong("revision"),"Receipt revision did not advance");
            latest=value;history.put(value);JSONArray executions=value.getJSONArray("executions");check(executions.length()<=1,"Unowned external match");
            for(int i=0;i<executions.length();i++)check(ruleId.equals(executions.getJSONObject(i).getString("ruleId")),"Unowned matched rule");
            complete=value.getBoolean("complete");
            if(complete) {
                for(int i=0;i<executions.length();i++)check(executions.getJSONObject(i).getBoolean("retired"),"Receipt completed before retirement");
                pendingReceipts.remove(this);
            }
            state();check(value.isNull("error"),"External ingress error: "+value.optString("error"));
        }
        JSONObject admitted() throws Exception {
            long end=SystemClock.elapsedRealtimeNanos()+TimeUnit.SECONDS.toNanos(10);
            while(latest==null || latest.getJSONArray("executions").length()==0) {
                check(!complete,"Enabled rule was not admitted");next(end);
            }
            JSONObject value=latest.getJSONArray("executions").getJSONObject(0);execution=value.getString("id");
            // Validate actual record identity before gaining cancellation ownership.
            JSONArray records=new JSONArray(r.remote.getExecutionRecords(new String[]{execution}));
            check(records.length()==1 && execution.equals(records.getJSONObject(0).getString("id")) &&
                ruleId.equals(records.getJSONObject(0).getString("ruleId")),"Unconfirmed owned external execution");
            r.ownedExecutions.put(execution,ruleId);r.runningOwned(execution);state();return value;
        }
        JSONObject finish(boolean expectedExecution) throws Exception {
            long end=SystemClock.elapsedRealtimeNanos()+TimeUnit.SECONDS.toNanos(35);
            while(!complete)next(end);
            JSONArray executions=latest.getJSONArray("executions");check(executions.length()==(expectedExecution?1:0),"Wrong external admission count");
            if(expectedExecution)check("SUCCESS".equals(executions.getJSONObject(0).getString("status")),"External instance did not succeed");
            return latest;
        }
    }
    Receipt event(String label) throws Exception {
        Receipt receipt=new Receipt(label);pendingReceipts.add(receipt);state();
        JSONObject event=object("id",receipt.id,"provider","external.call","userId",user,"timestamp",System.currentTimeMillis(),
            "capturedNanos",SystemClock.elapsedRealtimeNanos(),"values",object("callTag",tag,"callParams",object(),"sourceAppPkg",r.context.getPackageName()));
        receipt.evidence.put("submittedAtNanos",SystemClock.elapsedRealtimeNanos());state();
        r.remote.submitExternal(event.toString(),receipt);receipt.evidence.put("submissionReturned",true);state();return receipt;
    }
    JSONObject completed(Receipt receipt) throws Exception {
        JSONObject end=receipt.finish(true),record=r.ownedTerminal(receipt.execution);
        check("SUCCESS".equals(record.getString("status")) && "owned-auto-completed".equals(r.output(record,"capOwned")),"Owned marker missing");
        return object("receipt",end,"record",record);
    }
    void run() throws Exception {
        ruleBytes=makeRule();state();
        // One initialization read after runtime identity and execution-listener setup. No timed store polling.
        Bundle reply=r.context.getContentResolver().call(Uri.parse("content://com.hewei.hukori.bridge"),Protocol.CONNECT,null,null);
        IBinder binder=reply==null?null:reply.getBinder(Protocol.STORE_BINDER);check(binder!=null,"Store Binder absent at initialization");
        store=IHukoriStore.Stub.asInterface(binder);check(store.getTransportVersion()==3,"Wrong store transport");
        listenerAttempted=true;store.registerListener(storeListener);readRule(null,true);
        Message made=commit(false,status().number(4));storeEvent(made.number(4));readRule(false,false);
        r.controlRow("owned-rule-created-durable",object("ruleId",ruleId,"generation",made.number(4)));
        r.controlRow("disabled-event-no-admission",object("receipt",event("disabled-initial").finish(false)));
        JSONObject enabled=switchRule("ENABLE",true);Receipt first=event("enabled-first");JSONObject firstAdmission=first.admitted();
        r.controlRow("enable-saved-and-admitted",object("record",enabled,"admission",firstAdmission));
        JSONObject disabled=switchRule("DISABLE",false);JSONObject stillRunning=r.runningOwned(first.execution);
        r.controlRow("disable-blocks-new-admission",object("record",disabled,"inflight",stillRunning,"receipt",event("disabled-new").finish(false)));
        r.controlRow("disable-preserves-inflight-completion",completed(first));
        JSONObject reenabled=switchRule("ENABLE",true);Receipt second=event("reenabled");second.admitted();
        r.controlRow("reenable-admits-and-retires",completed(second).put("switchRecord",reenabled));
        JSONObject off=switchRule("TOGGLE",false),blocked=event("toggle-disabled").finish(false),on=switchRule("TOGGLE",true);
        Receipt third=event("toggle-enabled");third.admitted();
        r.controlRow("toggle-persists-both-directions",completed(third).put("offRecord",off).put("blockedReceipt",blocked).put("onRecord",on));
        readRule(true,false);commit(true,status().number(4));readRule(null,true);
        r.controlRow("owned-rule-deleted",object("ruleId",ruleId,"absent",true));state();
    }
    void cleanup() throws Exception {
        Throwable failure=null;
        for(Receipt receipt:new ArrayList<>(pendingReceipts))try {
            // Known owned executions are cancelled by Run before this cleanup. Wait for real retirement.
            long end=SystemClock.elapsedRealtimeNanos()+TimeUnit.SECONDS.toNanos(35);
            while(!receipt.complete)receipt.next(end);
        } catch(Throwable e){failure=e;r.report.put("autoReceiptCleanupError",e.toString());}
        try {
            if(store!=null && (created || mutationUnknown) && !deleted) {
                if(mutationUnknown) {
                    Message current=query(request("rule").text(5,ruleId));
                    if("not_found".equals(current.text(2))){
                        r.report.put("autoMutationReconciliation",object("operation",mutationKind,"ruleId",ruleId,"error",current.text(2),"absent",true));
                        mutationUnknown=false;deleted=true;
                    }
                    else {success(current);ownership(current.bytes(7),null);throw new IllegalStateException("Unknown mutation retained; no blind delete retry");}
                } else {readRule(null,false);commit(true,status().number(4));readRule(null,true);}
            }
        }catch(Throwable e){if(failure==null)failure=e;else failure.addSuppressed(e);r.report.put("autoDefinitionCleanupError",e.toString());}
        if(listenerAttempted)try{store.unregisterListener(storeListener);listenerRemoved=true;}
        catch(Throwable e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        state();if(failure!=null)throw new IllegalStateException("Owned auto-rule cleanup incomplete",failure);
    }
    boolean cleaned(){return !mutationUnknown && (!created || deleted) && pendingReceipts.isEmpty() && (!listenerAttempted || listenerRemoved);}
}
