package com.hewei.hukori.files;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

/** Integration tests against the real native executable and inherited binary pipes. */
public class FileManagerTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private final List<Process> processes = new CopyOnWriteArrayList<>();
    private FileManager manager;
    private File root;
    @Before public void setup() {
        root = folder.getRoot();
        manager = new FileManager(this::launch, p -> p.startsWith(root.getAbsolutePath()), false);
    }
    private Process launch() throws IOException {
        Process p = new ProcessBuilder(System.getProperty("hukori.files.worker")).start(); processes.add(p); return p;
    }
    @After public void cleanup() throws Exception {
        manager.close(); assertTrue("owned launch/pipe/worker threads must exit", manager.awaitClosed(10000));
        for (Process p : processes) assertFalse("native process leaked", p.isAlive());
    }
    private FileSession session() throws IOException { return manager.open(FileCancellation.NONE); }
    private FileBridge bridge() { return new FileBridge(manager, FileCancellation.NONE); }
    private File file(String name) { return new File(root, name); }
    private Object call(FileBridge b, File f, String name, Class<?>[] types, Object... args) throws Exception {
        return b.invoke(File.class.getMethod(name, types), f, args, new Object());
    }
    private Object create(FileBridge b, Class<?> type, Class<?>[] types, Object... args) throws Exception {
        return b.construct(type.getConstructor(types), args, new Object());
    }
    @Test public void noFileOperationDoesNotLaunchOrAllocateNativeOwners() throws Exception {
        try (FileBridge b = bridge()) { Object untouched=new Object(); assertSame(untouched,b.invoke(File.class.getMethod("getPath"),file("x"),new Object[0],untouched)); }
        assertEquals(0, processes.size());
    }
    @Test public void listingIsPagedAndFiltersPreserveLogicalFilePaths() throws Exception {
        for (int i=0;i<300;i++) Files.writeString(file("item"+i).toPath(), "x");
        assertTrue(file("directory").mkdir());
        try (FileBridge b = bridge()) {
            File[] listed = (File[]) call(b, root, "listFiles", new Class[]{FileFilter.class}, (FileFilter) f -> f.getName().startsWith("item"));
            assertEquals(300, listed.length);
            assertEquals(root, listed[0].getParentFile());
            String[] names = (String[]) call(b, root, "list", new Class[]{FilenameFilter.class}, (FilenameFilter)(dir,name) -> name.equals("item7"));
            assertArrayEquals(new String[]{"item7"}, names);
            assertNull(call(b, file("missing"), "listFiles", new Class[0]));
        }
    }
    @Test public void attributesAndMutationsMatchActualFilesystem() throws Exception {
        try (FileSession s = session()) {
            File dir=file("parent/child"), f=new File(dir,"a");
            assertTrue(s.mkdirs(dir)); assertFalse(s.mkdirs(dir)); assertTrue(s.create(f)); assertFalse(s.create(f));
            assertEquals(0100000, s.stat(f)[0]&0170000); assertEquals(0040000,s.stat(dir)[0]&0170000);
            assertTrue(s.access(f,4)); assertTrue(s.mtime(f,1234567890000L)); assertEquals(1234567890000L,s.stat(f)[2]);
            assertTrue(s.chmod(f,0200,false)); assertFalse(Files.getPosixFilePermissions(f.toPath()).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            assertTrue(s.chmod(f,0200,true)); assertTrue(s.space(f,0)>0);
            assertEquals(f.getCanonicalPath(),s.canonical(new File(dir,"../child/a")));
            assertTrue(s.rename(f,new File(dir,"b"))); assertFalse(s.delete(dir)); assertTrue(s.delete(new File(dir,"b"))); assertTrue(s.delete(dir));
        }
    }
    @Test public void binaryStreamsOverwriteAppendCopyAndClose() throws Exception {
        byte[] bytes=new byte[200003];new Random(42).nextBytes(bytes);
        try (FileBridge b=bridge()) {
            File f=file("源 ' $ file");
            try(OutputStream out=(OutputStream)create(b,FileOutputStream.class,new Class[]{File.class},f)){out.write(bytes);}
            try(OutputStream out=(OutputStream)create(b,FileOutputStream.class,new Class[]{File.class,boolean.class},f,true)){out.write(0xFF);}
            ByteArrayOutputStream actual=new ByteArrayOutputStream();
            try(InputStream in=(InputStream)create(b,FileInputStream.class,new Class[]{String.class},f.toString())){
                assertEquals(bytes.length+1,in.available()); byte[] chunk=new byte[90001];int n;
                while((n=in.read(chunk))!=-1)actual.write(chunk,0,n);
                assertEquals(-1,in.read());
            }
            assertArrayEquals(bytes,Arrays.copyOf(actual.toByteArray(),bytes.length));assertEquals(255,actual.toByteArray()[bytes.length]&255);
            try(InputStream in=(InputStream)create(b,FileInputStream.class,new Class[]{File.class},f);
                OutputStream out=(OutputStream)create(b,FileOutputStream.class,new Class[]{File.class},file("copy"))){
                byte[] chunk=new byte[65536];int n;while((n=in.read(chunk))!=-1)out.write(chunk,0,n);
            }
            assertArrayEquals(actual.toByteArray(),Files.readAllBytes(file("copy").toPath()));
            try(OutputStream out=(OutputStream)create(b,FileOutputStream.class,new Class[]{File.class},f)){out.write(7);}
            assertArrayEquals(new byte[]{7},Files.readAllBytes(f.toPath()));
        }
        assertEquals(1,processes.size());
    }
    @Test public void characterAndBufferedWrappersUseRemoteIO() throws Exception {
        try(FileBridge b=bridge()) {
            try(Writer writer=new BufferedWriter((Writer)create(b,FileWriter.class,new Class[]{File.class},file("unicode")))) {
                writer.append("你好").append(' ').write("héllo\n第二行");
            }
            try(BufferedReader reader=new BufferedReader((Reader)create(b,FileReader.class,new Class[]{File.class},file("unicode")))) {
                assertEquals("你好 héllo",reader.readLine());assertEquals("第二行",reader.readLine());assertNull(reader.readLine());
            }
            try(Writer writer=(Writer)create(b,FileWriter.class,new Class[]{File.class,boolean.class},file("unicode"),true)){writer.write("+");writer.flush();}
        }
        assertEquals("你好 héllo\n第二行+",Files.readString(file("unicode").toPath()));
    }
    @Test public void bulkReadAndCharBufferNeverUseDummyDescriptor() throws Exception {
        Files.writeString(file("bulk").toPath(),"abcdef");
        try(FileBridge b=bridge()) {
            try(InputStream in=(InputStream)create(b,FileInputStream.class,new Class[]{File.class},file("bulk"))){
                assertArrayEquals(new byte[]{'a','b'},in.readNBytes(2));assertArrayEquals(new byte[]{'c','d','e','f'},in.readAllBytes());
            }
            try(Reader in=(Reader)create(b,FileReader.class,new Class[]{File.class},file("bulk"))){
                java.nio.CharBuffer buffer=java.nio.CharBuffer.allocate(6);assertEquals(6,in.read(buffer));buffer.flip();assertEquals("abcdef",buffer.toString());
            }
            try(InputStream in=(InputStream)create(b,FileInputStream.class,new Class[]{File.class},file("bulk"))){
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();assertEquals(6,in.transferTo(bytes));assertEquals("abcdef",bytes.toString("UTF-8"));
            }
        }
    }
    @Test public void streamCannotBeUsedAfterItsExecutionEnds() throws Exception {
        FileBridge b=bridge();OutputStream out=(OutputStream)create(b,FileOutputStream.class,new Class[]{File.class},file("closed"));
        out.write(1);b.close();assertThrows(IOException.class,()->out.write(2));out.close();
        assertArrayEquals(new byte[]{1},Files.readAllBytes(file("closed").toPath()));
    }
    @Test public void closedHandleAndCrossOwnerHandleAreRejected() throws Exception {
        try(FileSession a=session();FileSession b=session()) {
            long h=a.open(file("owned"),true,false);
            assertThrows(IOException.class,()->b.write(h,new byte[]{1},0,1));
            a.closeHandle(h);assertThrows(IOException.class,()->a.write(h,new byte[]{1},0,1));
        }
    }
    @Test public void noDescriptorExportAndNonRegularFilesFailBeforeTruncation() throws Exception {
        try(FileBridge b=bridge()) {
            FileOutputStream out=(FileOutputStream)create(b,FileOutputStream.class,new Class[]{File.class},file("plain"));
            assertThrows(UnsupportedOperationException.class,()->b.invoke(FileOutputStream.class.getMethod("getFD"),out,new Object[0],null));
            assertThrows(UnsupportedOperationException.class,out::getChannel);out.close();
            assertThrows(FileNotFoundException.class,()->create(b,FileInputStream.class,new Class[]{File.class},root));
            Process fifo=new ProcessBuilder("mkfifo",file("fifo").toString()).start();assertEquals(0,fifo.waitFor());
            assertThrows(FileNotFoundException.class,()->create(b,FileInputStream.class,new Class[]{File.class},file("fifo")));
        }
    }
    @Test public void boundedHandlesAreReclaimedAfterExecution() throws Exception {
        try(FileSession s=session()) {
            for(int i=0;i<64;i++)s.open(file("leak"),true,true);
            assertThrows(IOException.class,()->s.open(file("over"),true,true));
        }
        // New owner can operate immediately; old owner cleanup is queued ahead of subsequent frames.
        for(int run=0;run<100;run++)try(FileSession s=session()){s.open(file("leak"),true,true);}
        try(FileSession s=session()){assertTrue(s.create(file("after")));}
        Path fd=Path.of("/proc",Long.toString(processes.get(0).pid()),"fd");
        try(var entries=Files.list(fd)){assertTrue("native handles must return to baseline",entries.count()<=6);}
    }
    @Test public void sharedProcessSurvivesOtherOwnersCancellation() throws Exception {
        TestCancellation token=new TestCancellation();
        try(FileSession cancelled=manager.open(token);FileSession other=session()) {
            cancelled.open(file("abandoned"),true,false); token.cancel();
            assertThrows(IOException.class,()->cancelled.create(file("late")));
            assertTrue(other.create(file("still-live")));
        }
        assertEquals(1,processes.size());
    }
    @Test public void cancellationWhileSharedLaunchWaitsDoesNotCancelAnotherWaiter() throws Exception {
        manager.close();assertTrue(manager.awaitClosed(2000));
        CountDownLatch entered=new CountDownLatch(1),allow=new CountDownLatch(1);
        manager=new FileManager(()->{entered.countDown();try{assertTrue(allow.await(3,TimeUnit.SECONDS));}catch(InterruptedException e){throw new IOException(e);}return launch();},p->true,false);
        ExecutorService executor=Executors.newFixedThreadPool(2);TestCancellation token=new TestCancellation();
        try {
            Future<?> cancelled=executor.submit(()->{assertThrows(CancellationException.class,()->manager.open(token));});
            assertTrue(entered.await(2,TimeUnit.SECONDS));token.cancel();cancelled.get(1,TimeUnit.SECONDS);
            Future<Boolean> valid=executor.submit(()->{try(FileSession s=session()){return s.create(file("valid"));}});
            allow.countDown();assertTrue(valid.get(3,TimeUnit.SECONDS));assertEquals(1,processes.size());
        }finally{allow.countDown();executor.shutdownNow();}
    }
    @Test public void idleDeadlineReleasesProcessAndSubsequentCallStartsFreshWorker() throws Exception {
        manager.close();assertTrue(manager.awaitClosed(2000));
        manager=new FileManager(this::launch,p->true,false,30);
        try(FileSession s=session()){s.create(file("first"));}
        assertTrue(processes.get(0).waitFor(3,TimeUnit.SECONDS));
        try(FileSession s=session()){assertTrue(s.create(file("second")));}
        assertEquals(2,processes.size());
    }
    @Test public void childFailureDoesNotReplayWritesOrPoisonFutureExecution() throws Exception {
        FileSession s=session();s.create(file("once"));processes.get(0).destroyForcibly();assertTrue(processes.get(0).waitFor(2,TimeUnit.SECONDS));
        assertThrows(IOException.class,()->s.create(file("unknown")));s.close();
        try(FileSession next=session()){assertTrue(next.create(file("new-owner")));}
        assertFalse(file("unknown").exists());assertEquals(2,processes.size());
    }
    @Test public void bulkBlocksAndNativeCopyPreserveOffsetsAppendAndEof() throws Exception {
        byte[] data=new byte[FileWire.COPY_BYTES+FileWire.CHUNK+73];new Random(31).nextBytes(data);
        try(FileSession session=session()) {
            long output=session.open(file("large"),true,false);session.write(output,data,0,data.length);session.closeHandle(output);
            long input=session.open(file("large"),false,false);byte[] first=new byte[FileWire.CHUNK];
            assertEquals(FileWire.CHUNK,session.read(input,first,0,first.length));assertArrayEquals(Arrays.copyOf(data,first.length),first);
            session.closeHandle(input);
            try(RemoteStreams.Input in=new RemoteStreams.Input(session,file("large"));RemoteStreams.Output out=new RemoteStreams.Output(session,file("copy"),false)) {
                out.write(new byte[]{1,2,3});assertEquals(19,in.skip(19));
                assertEquals(data.length-19,in.transferTo(out));assertEquals(-1,in.read());assertEquals(0,in.transferTo(out));out.write(9);
            }
            byte[] copied=Files.readAllBytes(file("copy").toPath());assertEquals(data.length-19+4,copied.length);
            assertArrayEquals(Arrays.copyOfRange(data,19,data.length),Arrays.copyOfRange(copied,3,copied.length-1));
            try(RemoteStreams.Input in=new RemoteStreams.Input(session,file("large"));RemoteStreams.Output out=new RemoteStreams.Output(session,file("copy"),true)) {
                assertEquals(data.length,in.transferTo(out));
            }
            assertEquals(copied.length+data.length,file("copy").length());
            try(RemoteStreams.Input in=new RemoteStreams.Input(session,file("large"));RemoteStreams.Output out=new RemoteStreams.Output(session,file("large"),true)) {
                assertThrows(IOException.class,()->in.transferTo(out));assertEquals(data.length,file("large").length());
            }
        }
    }
    @Test public void differentOwnersTransferThroughNormalStreamPath() throws Exception {
        byte[] data=new byte[FileWire.CHUNK+7];new Random(42).nextBytes(data);Files.write(file("src").toPath(),data);
        try(FileSession a=session();FileSession b=session();RemoteStreams.Input in=new RemoteStreams.Input(a,file("src"));RemoteStreams.Output out=new RemoteStreams.Output(b,file("dst"),false)) {
            assertEquals(data.length,in.transferTo(out));
        }assertArrayEquals(data,Files.readAllBytes(file("dst").toPath()));
    }
    @Test public void completedUnreadRepliesStayWithinBudgetAndCannotStarveCleanup() throws Exception {
        FileWorker worker=new FileWorker(launch());List<FileReply> held=new ArrayList<>();
        Files.write(file("payload").toPath(),new byte[16]);
        try {
            try(FileReply r=worker.request(1,FileWire.BEGIN,o->{},FileCancellation.NONE)) {}
            long handle;
            try(FileReply r=worker.request(1,FileWire.OPEN,o->{FileWire.string(o,file("payload").getPath());o.writeInt(0);},FileCancellation.NONE)){handle=r.readLong();}
            for(int n=0;n<7;n++)held.add(worker.send(1,FileWire.READ,o->{o.writeLong(handle);o.writeInt(1);}).get(3,TimeUnit.SECONDS));
            assertTrue(worker.reservedBytes()>7*FileWire.CHUNK);assertTrue(worker.reservedBytes()<=FileWire.IN_FLIGHT_BYTES);
            ExecutionException error=assertThrows(ExecutionException.class,()->worker.send(1,FileWire.READ,o->{o.writeLong(handle);o.writeInt(1);}).get(3,TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("8 MiB"));
            try(FileReply r=worker.send(1,FileWire.CANCEL,o->{}).get(3,TimeUnit.SECONDS)) {}
        } finally {held.forEach(FileReply::close);worker.close();assertTrue(worker.awaitClosed(10000));}
        assertEquals(0,worker.reservedBytes());
    }
    @Test public void copyCancellationAcknowledgesCleanupAndOtherOwnerStillWorks() throws Exception {
        File source=file("cancel-source"),target=file("cancel-target");
        try(RandomAccessFile sparse=new RandomAccessFile(source,"rw")){sparse.setLength(32L*1024*1024);}
        FileWorker worker=new FileWorker(launch());
        try {
            for(long owner:new long[]{1,2})try(FileReply r=worker.request(owner,FileWire.BEGIN,o->{},FileCancellation.NONE)) {}
            long from,to;
            try(FileReply r=worker.request(1,FileWire.OPEN,o->{FileWire.string(o,source.getPath());o.writeInt(0);},FileCancellation.NONE)){from=r.readLong();}
            try(FileReply r=worker.request(1,FileWire.OPEN,o->{FileWire.string(o,target.getPath());o.writeInt(1);},FileCancellation.NONE)){to=r.readLong();}
            CompletableFuture<FileReply> copying=worker.send(1,FileWire.COPY,o->{o.writeLong(from);o.writeLong(to);o.writeInt(FileWire.COPY_BYTES);});
            try(FileReply r=worker.send(1,FileWire.CANCEL,o->{}).get(3,TimeUnit.SECONDS)) {}
            try { copying.get(3,TimeUnit.SECONDS).close(); }catch(ExecutionException error){assertTrue(error.getCause() instanceof FileWire.FileError);}
            long size=target.length();assertTrue(size<=FileWire.COPY_BYTES);
            try(FileReply r=worker.request(2,FileWire.STAT,o->FileWire.string(o,source.getPath()),FileCancellation.NONE)){assertTrue(r.readInt()!=0);}
            assertEquals(size,target.length());
            try(FileReply r=worker.send(2,FileWire.CANCEL,o->{}).get(3,TimeUnit.SECONDS)) {}
        }finally{worker.close();assertTrue(worker.awaitClosed(10000));}
        assertEquals(0,worker.reservedBytes());
    }
    private static final class TestCancellation implements FileCancellation {
        volatile boolean cancelled;
        final CopyOnWriteArrayList<Runnable> callbacks=new CopyOnWriteArrayList<>();
        public void check(){if(cancelled)throw new CancellationException();}
        public long deadlineNanos(){return Long.MAX_VALUE;}
        public AutoCloseable onCancel(Runnable callback){callbacks.add(callback);if(cancelled)callback.run();return ()->callbacks.remove(callback);}
        void cancel(){cancelled=true;callbacks.forEach(Runnable::run);}
    }
}
