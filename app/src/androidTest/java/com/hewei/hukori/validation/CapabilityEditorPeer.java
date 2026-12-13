package com.hewei.hukori.validation;

import android.app.Application;
import com.hewei.hukori.ipc.IHukoriInputPeer;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.check;

/** Binds only a reviewed fixed APK. All objects below are exclusively owned by this fixture. */
final class CapabilityEditorPeer implements AutoCloseable {
    private static final String CONNECTION="com.hewei.hukori.hook.ApplicationInputConnection";
    private static final String QUEUE="com.hewei.hukori.hook.ApplicationInputQueue";
    private static final String REPLIES="com.hewei.hukori.hook.InputReplyQueue";
    final JSONObject classes;
    final Object input,queue,replies;
    CapabilityEditorPeer(Application app,JSONObject binding,String apk) throws Exception {
        check(binding.getInt("schema")==1 && apk.equals(binding.getString("apkSha256")),"Endpoint mapping does not match fixed APK");
        classes=binding.getJSONObject("classes");
        Class<?> type=Class.forName(classes.getJSONObject(CONNECTION).getString("name"),true,app.getClassLoader());
        // Residual constructor signature is (Application); default system-UID enforcement is retained.
        input=type.getDeclaredConstructor(Application.class).newInstance(app);
        queue=field(input,CONNECTION,"queue");replies=field(queue,QUEUE,"replies");
        check(input instanceof AutoCloseable,"Production endpoint is not closeable");
    }
    Object field(Object value,String source,String name) throws Exception {
        JSONObject mapping=classes.getJSONObject(source);check(value.getClass().getName().equals(mapping.getString("name")),"Mapped object class differs");
        Field field=value.getClass().getDeclaredField(mapping.getJSONObject("fields").getJSONObject(name).getString("name"));field.setAccessible(true);return field.get(value);
    }
    IHukoriInputPeer getEndpoint() throws Exception {return (IHukoriInputPeer)field(input,CONNECTION,"endpoint");}
    boolean closeAndAwait() throws Exception {
        CompletableFuture<?> drained=(CompletableFuture<?>)field(queue,QUEUE,"drained");
        ExecutorService replyWorker=(ExecutorService)field(replies,REPLIES,"executor");
        ExecutorService deadlines=(ExecutorService)field(queue,QUEUE,"deadlines");
        close();drained.get(10,TimeUnit.SECONDS);
        if(!replyWorker.awaitTermination(10,TimeUnit.SECONDS)||!deadlines.awaitTermination(10,TimeUnit.SECONDS))return false;
        Map<?,?> pending=(Map<?,?>)field(queue,QUEUE,"requests");
        synchronized(pending){return pending.isEmpty();}
    }
    @Override public void close() throws Exception {((AutoCloseable)input).close();}
}
