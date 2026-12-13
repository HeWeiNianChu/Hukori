package com.hewei.hukori.sql;

import android.content.*;
import android.os.*;
import android.system.Os;
import android.system.OsConstants;
import com.hewei.hukori.ipc.IHukoriSql;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.*;

/**
 * Framed socket transport: completion and cancellation are event-driven, never
 * polled.
 */
final class SqlTransport implements AutoCloseable {
  private final Context context;
  private final Binder owner = new Binder();
  private final ConcurrentHashMap<Long, CompletableFuture<Object>> pending =
      new ConcurrentHashMap<>();
  private final AtomicLong sequence = new AtomicLong();
  private final AtomicBoolean cancelling = new AtomicBoolean();
  private final ScheduledThreadPoolExecutor deadlines =
      new ScheduledThreadPoolExecutor(2, r -> {
        Thread t = new Thread(r, "hukori-sql-deadline");
        t.setDaemon(true);
        return t;
      });
  private final CompletableFuture<IHukoriSql> ready = new CompletableFuture<>();
  private ParcelFileDescriptor socket;
  private DataInputStream input;
  private DataOutputStream output;
  private volatile boolean closed;
  private boolean binaryRows;
  private boolean bound;
  private final ServiceConnection connection = new ServiceConnection() {
    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
      ready.complete(IHukoriSql.Stub.asInterface(binder));
    }
    @Override
    public void onServiceDisconnected(ComponentName name) {
      fail(new IOException("Database worker disconnected"));
    }
    @Override
    public void onBindingDied(ComponentName name) {
      fail(new IOException("Database binding died"));
    }
    @Override
    public void onNullBinding(ComponentName name) {
      ready.completeExceptionally(
          new IOException("Database service unavailable"));
    }
  };
  SqlTransport(Context original, int user, String packageName, boolean root,
               String su, SqlCancellation cancellation) throws Exception {
    if (Looper.myLooper() == Looper.getMainLooper())
      throw new IllegalStateException(
          "SQL operations must run on a worker thread");
    Context ctx = original;
    if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) {
      UserHandle handle =
          (UserHandle)UserHandle.class.getMethod("of", int.class)
              .invoke(null, user);
      ctx = (Context)Context.class
                .getMethod("createContextAsUser", UserHandle.class, int.class)
                .invoke(original, handle, 0);
    }
    context = ctx;
    deadlines.setRemoveOnCancelPolicy(true);
    try {
      Intent intent = new Intent().setComponent(
          new ComponentName(packageName, "com.hewei.hukori.sql.SqlService"));
      bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
      if (!bound)
        throw new IOException("Database service is unavailable");
      long remaining =
          cancellation.deadlineNanos() == Long.MAX_VALUE
              ? TimeUnit.SECONDS.toNanos(15)
              : Math.min(TimeUnit.SECONDS.toNanos(15),
                         cancellation.deadlineNanos() - System.nanoTime());
      try (AutoCloseable listener = cancellation.onCancel(
               ()
                   -> ready.completeExceptionally(
                       new CancellationException("SQL binding cancelled")))) {
        cancellation.check();
        IHukoriSql service =
            ready.get(Math.max(1, remaining), TimeUnit.NANOSECONDS);
        socket = service.connect(owner, root, su);
        input = new DataInputStream(new BufferedInputStream(
            new ParcelFileDescriptor.AutoCloseInputStream(socket)));
        output = new DataOutputStream(new BufferedOutputStream(
            new ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.dup(socket.getFileDescriptor()))));
      }
      Thread reader = new Thread(this::read, "hukori-sql-replies");
      reader.setDaemon(true);
      reader.start();
      // No database operation has been submitted when negotiating old workers.
      try {
        Object reply = request(new JSONObject().put("op", "hello"), cancellation, false);
        binaryRows = reply instanceof java.util.Map &&
            Long.valueOf(2).equals(((java.util.Map<?, ?>)reply).get("rows")) &&
            !Boolean.getBoolean("hukori.sql.jsonOnly");
      } catch (SqlException oldWorker) {
        if (oldWorker.code != 1 || closed || !"SQL session belongs to another execution or is closed".equals(oldWorker.getMessage()) && !"Unknown SQL operation".equals(oldWorker.getMessage()) && !"No value for db".equals(oldWorker.getMessage())) throw oldWorker;
      }
    } catch (Exception e) {
      close();
      throw e;
    }
  }
  private void read() {
    try {
      while (!closed) {
        int length = input.readInt();
        if (length < 0) {
          if (length == Integer.MIN_VALUE) throw new IOException("Invalid SQL frame length");
          SqlRows.Reply reply = SqlRows.read(input, -length);
          CompletableFuture<Object> future = pending.remove(reply.id);
          if (future != null) future.complete(reply.value);
          continue;
        }
        JSONObject response = SqlWire.readJson(input, length);
        CompletableFuture<Object> future =
            pending.remove(response.getLong("id"));
        if (future != null) {
          if (response.has("error"))
            future.completeExceptionally(new SqlException(
                response.optInt("code", 1), response.getString("error")));
          else
            future.complete(SqlWire.decode(response.opt("result")));
        }
      }
    } catch (Exception e) {
      fail(e);
    }
  }
  Object request(JSONObject message, SqlCancellation cancellation,
                 boolean write) {
    cancellation.check();
    try { if (binaryRows) message.put("wire", 2); }
    catch (JSONException e) { throw new IllegalArgumentException(e); }
    if (closed)
      throw new SqlException(1, "SQL execution is closed");
    if (pending.size() >= 32)
      throw new SqlException(5, "SQL request queue is full");
    long id = sequence.incrementAndGet();
    CompletableFuture<Object> future = new CompletableFuture<>();
    pending.put(id, future);
    ScheduledFuture<?> deadline = null;
    AutoCloseable listener = null;
    boolean sent = false;
    try {
      message.put("id", id);
      cancellation.check();
      SqlWire.write(output, message);
      sent = true;
      listener = cancellation.onCancel(() -> cancel(id));
      long at = cancellation.deadlineNanos();
      if (at != Long.MAX_VALUE)
        deadline = deadlines.schedule(()
                                          -> cancel(id),
                                      Math.max(0, at - System.nanoTime()),
                                      TimeUnit.NANOSECONDS);
      Object value = future.get();
      cancellation.check();
      return value;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      cancel(id);
      throw new SqlException(9, "SQL execution interrupted", write && sent);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof SqlException) {
        SqlException error = (SqlException)cause;
        if (write && sent && error.code == 9)
          throw new SqlException(error.code, error.getMessage(), true);
        throw error;
      }
      throw new SqlException(1, "Database worker disconnected", write && sent);
    } catch (RuntimeException e) {
      if (write && sent && e instanceof CancellationException)
        throw new SqlException(
            9,
            "SQL execution cancelled; write outcome may already be committed",
            true);
      throw e;
    } catch (Exception e) {
      throw new SqlException(1, "SQL transport failed", write && sent);
    } finally {
      pending.remove(id);
      if (deadline != null)
        deadline.cancel(false);
      if (listener != null)
        try {
          listener.close();
        } catch (Exception ignored) {
        }
    }
  }
  private void cancel(long id) {
    if (closed || !cancelling.compareAndSet(false, true))
      return;
    try {
      // One-shot escape for an unresponsive startup/transport (for example a
      // pending su prompt). A second timer thread can shut down a blocked
      // socket writer.
      deadlines.schedule(() -> {
        CompletableFuture<Object> future = pending.get(id);
        if (future != null && !future.isDone())
          fail(new SqlException(
              9, "SQL cancellation was not acknowledged; worker disconnected"));
      }, 1, TimeUnit.SECONDS);
      if (!closed && output != null)
        SqlWire.write(output,
                      new JSONObject().put("op", "cancel").put("id", id));
    } catch (Exception e) {
      fail(e);
    }
  }
  private void fail(Throwable error) {
    ready.completeExceptionally(error);
    for (CompletableFuture<Object> future : pending.values())
      future.completeExceptionally(error);
    pending.clear();
    close();
  }
  @Override
  public synchronized void close() {
    if (closed)
      return;
    closed = true;
    deadlines.shutdownNow();
    if (socket != null)
      try {
        Os.shutdown(socket.getFileDescriptor(), OsConstants.SHUT_RDWR);
      } catch (Exception ignored) {
      }
    if (socket != null)
      try {
        socket.close();
      } catch (IOException ignored) {
      }
    if (output != null)
      try {
        output.close();
      } catch (IOException ignored) {
      }
    if (bound) {
      bound = false;
      try {
        context.unbindService(connection);
      } catch (Exception ignored) {
      }
    }
    for (CompletableFuture<Object> future : pending.values())
      future.completeExceptionally(new IOException("SQL execution closed"));
    pending.clear();
  }
}
