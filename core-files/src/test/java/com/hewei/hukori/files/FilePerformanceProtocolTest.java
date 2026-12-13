package com.hewei.hukori.files;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

/** Real-worker correctness and request-count regressions; no wall-clock assertions. */
public class FilePerformanceProtocolTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();
    private FileManager manager;
    private final ByteArrayOutputStream requests=new ByteArrayOutputStream();
    @Before public void setup() {
        manager=new FileManager(()->new RecordingProcess(new ProcessBuilder(System.getProperty("hukori.files.worker")).start()),p->true,false);
    }
    @After public void cleanup() throws Exception {manager.close();assertTrue(manager.awaitClosed(10000));}
    private final class RecordingProcess extends Process {
        final Process delegate;final OutputStream output;
        RecordingProcess(Process delegate){this.delegate=delegate;output=new FilterOutputStream(delegate.getOutputStream()){
            public void write(int b)throws IOException{synchronized(requests){requests.write(b);}out.write(b);}
            public void write(byte[] b,int o,int n)throws IOException{synchronized(requests){requests.write(b,o,n);}out.write(b,o,n);}
        };}
        public OutputStream getOutputStream(){return output;}
        public InputStream getInputStream(){return delegate.getInputStream();}
        public InputStream getErrorStream(){return delegate.getErrorStream();}
        public int waitFor()throws InterruptedException{return delegate.waitFor();}
        public boolean waitFor(long n,TimeUnit unit)throws InterruptedException{return delegate.waitFor(n,unit);}
        public int exitValue(){return delegate.exitValue();}
        public void destroy(){delegate.destroy();}
        public boolean isAlive(){return delegate.isAlive();}
    }
    private List<Integer> operations()throws IOException {
        byte[] snapshot;synchronized(requests){snapshot=requests.toByteArray();}
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(snapshot));List<Integer> ops=new ArrayList<>();
        while(in.available()!=0){int size=in.readInt();assertTrue(size>=20);in.readLong();in.readLong();ops.add(in.readInt());in.skipNBytes(size-20);}
        return ops;
    }
    @Test public void lazyFirstCallCombinesAdmissionAndPreservesMissingFileSemantics()throws Exception {
        File missing=new File(folder.getRoot(),"missing");
        try(FileSession s=manager.openLazy(FileCancellation.NONE)){
            assertEquals(0,s.stat(missing)[0]);assertTrue(s.create(missing));assertTrue(s.stat(missing)[0]!=0);
        }
        manager.close();assertTrue(manager.awaitClosed(10000));List<Integer> ops=operations();
        assertFalse(ops.contains(FileWire.BEGIN));assertTrue(ops.contains(FileWire.BEGIN_WITH|FileWire.STAT));
        assertTrue(ops.contains(FileWire.CREATE));
    }
    @Test public void unusedLazySessionDoesNotAllocateAnOwnerAndCanBeClosedTwice()throws Exception {
        FileSession s=manager.openLazy(FileCancellation.NONE);s.close();s.close();
        try(FileSession next=manager.openLazy(FileCancellation.NONE)){assertTrue(next.stat(folder.getRoot())[0]!=0);}
        manager.close();assertTrue(manager.awaitClosed(10000));
        assertEquals(1,operations().stream().filter(op->(op&FileWire.BEGIN_WITH)!=0).count());
    }
    @Test public void directoryEndClosesHandlesWithoutEmptyPageOrCloseRequests()throws Exception {
        File dir=folder.newFolder("items");
        for(int i=0;i<256;i++)Files.write(new File(dir,"item"+i).toPath(),new byte[]{1});
        try(FileSession s=manager.openLazy(FileCancellation.NONE)){
            assertEquals(256,new HashSet<>(Arrays.asList(s.list(dir))).size());
            for(int i=0;i<80;i++)assertEquals(256,s.list(dir).length);
        }
        manager.close();assertTrue(manager.awaitClosed(10000));List<Integer> ops=operations();
        assertEquals(81,ops.stream().filter(op->(op&~FileWire.BEGIN_WITH)==FileWire.LIST_OPEN).count());
        assertEquals(81,ops.stream().filter(op->op==FileWire.LIST_NEXT).count());
        assertFalse(ops.contains(FileWire.CLOSE));
    }
    @Test public void emptyAndBoundaryDirectoriesHaveCompleteResults()throws Exception {
        try(FileSession s=manager.openLazy(FileCancellation.NONE)){
            for(int count:new int[]{0,1,127,128,129,300}){
                File dir=folder.newFolder("n"+count);Set<String> expected=new HashSet<>();
                for(int i=0;i<count;i++){String name="条目-"+i;expected.add(name);Files.write(new File(dir,name).toPath(),new byte[0]);}
                assertEquals(expected,new HashSet<>(Arrays.asList(s.list(dir))));
            }
        }
    }
    @Test public void dualInterfaceFilterReceivesARealFileForNameOnlyResults()throws Exception {
        File dir=folder.newFolder("dual-filter");Files.write(new File(dir,"entry").toPath(),new byte[]{1});
        class Both implements FilenameFilter,FileFilter {
            int names,files;
            public boolean accept(File parent,String name){assertEquals(dir,parent);names++;return true;}
            public boolean accept(File child){assertNotNull(child);assertEquals(dir,child.getParentFile());files++;return true;}
        }
        Both filter=new Both();
        try(FileBridge bridge=new FileBridge(manager,FileCancellation.NONE)) {
            Object result=bridge.invoke(File.class.getMethod("list",FilenameFilter.class),dir,new Object[]{filter},new Object());
            assertArrayEquals(new String[]{"entry"},(String[])result);assertEquals(1,filter.names);assertEquals(1,filter.files);
        }
    }

    @Test public void concurrentLazyRequestsShareOneAdmission()throws Exception {
        ExecutorService threads=Executors.newFixedThreadPool(4);CountDownLatch gate=new CountDownLatch(1);
        try(FileSession s=manager.openLazy(FileCancellation.NONE)){
            List<Future<Long>> calls=new ArrayList<>();for(int i=0;i<4;i++)calls.add(threads.submit(()->{gate.await();return s.stat(folder.getRoot())[0];}));
            gate.countDown();for(Future<Long> call:calls)assertTrue(call.get(5,TimeUnit.SECONDS)!=0);
        }finally{threads.shutdownNow();assertTrue(threads.awaitTermination(5,TimeUnit.SECONDS));}
        manager.close();assertTrue(manager.awaitClosed(10000));
        assertEquals(1,operations().stream().filter(op->(op&FileWire.BEGIN_WITH)!=0).count());
    }
    @Test public void lazyOwnerLimitRefusalAllowsNextExplicitCallWithoutReplaying()throws Exception {
        List<FileSession> admitted=new ArrayList<>();File target=new File(folder.getRoot(),"rejected-create");
        try(FileSession lazy=manager.openLazy(FileCancellation.NONE)) {
            for(int i=0;i<64;i++)admitted.add(manager.open(FileCancellation.NONE));
            try { lazy.create(target);fail("Owner admission should fail"); }
            catch(FileWire.FileError expected){assertEquals(16,expected.errno);}
            assertFalse(target.exists());
            // Owners 2 and 4 share a native lane. This stat acknowledges retirement
            // of owner 2 before the next explicit call, without a timing assumption.
            admitted.get(0).close();admitted.get(2).stat(folder.getRoot());
            assertTrue(lazy.stat(folder.getRoot())[0]!=0);assertFalse(target.exists());
            assertTrue(lazy.create(target));
        }finally{for(FileSession session:admitted)session.close();}
    }

    @Test public void recycledSmallWritesPreserveAppendOverwriteAndCallerArray()throws Exception {
        File file=folder.newFile("small-write-reuse");byte[] block=new byte[4096];new Random(4089).nextBytes(block);
        byte[] expected=block.clone();
        try(FileSession session=manager.openLazy(FileCancellation.NONE)) {
            long handle=session.open(file,true,true);
            for(int i=0;i<100;i++){session.write(handle,block,0,block.length);assertArrayEquals(expected,block);}
            session.closeHandle(handle);
            byte[] result=Files.readAllBytes(file.toPath());assertEquals(100*block.length,result.length);
            for(int i=0;i<100;i++)assertArrayEquals(expected,Arrays.copyOfRange(result,i*block.length,(i+1)*block.length));
            handle=session.open(file,true,false);Arrays.fill(block,(byte)71);session.write(handle,block,0,block.length);session.closeHandle(handle);
            assertArrayEquals(block,Files.readAllBytes(file.toPath()));
        }
    }

    @Test public void frameBoundariesAndHighOwnerIdsPreserveOffsetWrites()throws Exception {
        File file=folder.newFile("frame-boundaries");long owner=0x1020304050607080L;
        FileWorker worker=new FileWorker(new ProcessBuilder(System.getProperty("hukori.files.worker")).start());
        byte[] bytes=new byte[FileWire.CHUNK+9];new Random(9081).nextBytes(bytes);
        ByteArrayOutputStream expected=new ByteArrayOutputStream();
        try {
            try(FileReply reply=worker.request(owner,FileWire.BEGIN,o->{},FileCancellation.NONE)){}
            long handle;
            try(FileReply reply=worker.request(owner,FileWire.OPEN,o->{FileWire.string(o,file.getPath());o.writeInt(1);},FileCancellation.NONE)){handle=reply.readLong();}
            for(int size:new int[]{1,223,224,225,4095,4096,4097,65536,FileWire.CHUNK}) {
                try(FileReply reply=worker.request(owner,FileWire.WRITE,o->{o.writeLong(handle);o.writeInt(size);o.write(bytes,3,size);},
                        FileCancellation.NONE,size+32,4)) {assertEquals(size,reply.readInt());assertEquals(0,reply.available());}
                expected.write(bytes,3,size);
            }
            try(FileReply reply=worker.request(owner,FileWire.CLOSE,o->o.writeLong(handle),FileCancellation.NONE)){}
            assertArrayEquals(expected.toByteArray(),Files.readAllBytes(file.toPath()));
            try(FileReply reply=worker.request(owner,FileWire.END,o->{},FileCancellation.NONE)){}
        }finally{worker.close();assertTrue(worker.awaitClosed(10000));}
        assertEquals(0,worker.reservedBytes());
    }

    @Test public void concurrentWriteAndCloseRepliesRetireTheirOwnReservations()throws Exception {
        ExecutorService threads=Executors.newFixedThreadPool(4);CountDownLatch gate=new CountDownLatch(1);
        List<Future<?>> calls=new ArrayList<>();
        try {
            for(int task=0;task<4;task++) {
                File file=new File(folder.getRoot(),"empty-replies-"+task);
                calls.add(threads.submit(()->{
                    gate.await();byte[] bytes=new byte[]{11,22,33};
                    for(int i=0;i<24;i++)try(FileSession session=manager.openLazy(FileCancellation.NONE)) {
                        long handle=session.open(file,true,false);session.write(handle,bytes,0,bytes.length);session.closeHandle(handle);
                        assertEquals(3,session.stat(file)[1]);
                    }
                    assertArrayEquals(bytes,Files.readAllBytes(file.toPath()));return null;
                }));
            }
            gate.countDown();for(Future<?> call:calls)call.get(20,TimeUnit.SECONDS);
        }finally{threads.shutdownNow();assertTrue(threads.awaitTermination(5,TimeUnit.SECONDS));}
        manager.close();assertTrue(manager.awaitClosed(10000));
    }

    @Test public void retainedTransferBuffersNeverOverwriteHeldRepliesOrStarveCleanup()throws Exception {
        File file=folder.newFile("chunks");byte[] content=new byte[3*FileWire.CHUNK+19];new Random(119).nextBytes(content);Files.write(file.toPath(),content);
        FileWorker worker=new FileWorker(new ProcessBuilder(System.getProperty("hukori.files.worker")).start());
        try {
            try(FileReply reply=worker.request(9,FileWire.BEGIN,o->{},FileCancellation.NONE)){}
            long handle;try(FileReply reply=worker.request(9,FileWire.OPEN,o->{FileWire.string(o,file.getPath());o.writeInt(0);},FileCancellation.NONE)){handle=reply.readLong();}
            try(FileReply held=worker.send(9,FileWire.READ,o->{o.writeLong(handle);o.writeInt(FileWire.CHUNK);}).get(5,TimeUnit.SECONDS)) {
                for(int block=1;block<3;block++) {
                    try(FileReply reply=worker.send(9,FileWire.READ,o->{o.writeLong(handle);o.writeInt(FileWire.CHUNK);}).get(5,TimeUnit.SECONDS)) {
                        assertEquals(FileWire.CHUNK,reply.readInt());byte[] actual=new byte[FileWire.CHUNK];reply.readFully(actual);
                        assertArrayEquals(Arrays.copyOfRange(content,block*FileWire.CHUNK,(block+1)*FileWire.CHUNK),actual);
                    }
                }
                assertEquals(FileWire.CHUNK,held.readInt());byte[] actual=new byte[FileWire.CHUNK];held.readFully(actual);
                assertArrayEquals(Arrays.copyOf(content,FileWire.CHUNK),actual);
                assertTrue(worker.reservedBytes()<=FileWire.IN_FLIGHT_BYTES);
                try(FileReply reply=worker.send(9,FileWire.CANCEL,o->{}).get(5,TimeUnit.SECONDS)){}
            }
        }finally{worker.close();assertTrue(worker.awaitClosed(10000));}
        assertEquals(0,worker.reservedBytes());
    }

}
