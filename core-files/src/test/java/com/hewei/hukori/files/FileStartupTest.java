package com.hewei.hukori.files;

import org.junit.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class FileStartupTest {
    private FileManager manager;
    @After public void close() throws Exception { if(manager!=null){manager.close();assertTrue(manager.awaitClosed(10000));} }
    private Process worker() throws IOException {return new ProcessBuilder(System.getProperty("hukori.files.worker")).start();}
    @Test public void pipeFailureRetainsLateRootStderrAndActualExitCode() throws Exception {
        manager=new FileManager(()->new ProcessBuilder("sh","-c","exec 0<&-; sleep 0.12; printf 'su: permission denied' >&2; exit 23").start(),p->true,true);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertEquals(FileStartupException.Stage.HANDSHAKE,error.stage);
        assertTrue(error.getMessage(),error.getMessage().contains("su: permission denied"));
        assertTrue(error.getMessage(),error.getMessage().contains("exit=23"));assertNotNull(error.getCause());
    }
    @Test public void launchErrorPreservesOriginalCauseAndStage() {
        IOException cause=new IOException("cannot execute configured Root command");
        manager=new FileManager(()->{throw cause;},p->true,true);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertEquals(FileStartupException.Stage.ROOT_LAUNCH,error.stage);assertSame(cause,error.getCause());
    }
    private Process hello(int protocol,int uid) throws IOException {
        String script="import sys,struct\n"+
                "n=struct.unpack('>I',sys.stdin.buffer.read(4))[0]\n"+
                "b=sys.stdin.buffer.read(n);i=struct.unpack('>Q',b[:8])[0]\n"+
                "sys.stdout.buffer.write(struct.pack('>IQIIIQ',28,i,0,"+protocol+","+uid+",123));sys.stdout.buffer.flush()\n"+
                "sys.stdin.buffer.read()\n";
        return new ProcessBuilder("python3","-c",script).start();
    }
    @Test public void wrongProtocolHasDistinctHandshakeDiagnostic() {
        manager=new FileManager(()->hello(1,0),p->true,true);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertEquals(FileStartupException.Stage.HANDSHAKE,error.stage);assertTrue(error.getMessage().contains("protocol mismatch: 1"));
    }
    @Test public void nonRootHelloReportsActualUid() {
        manager=new FileManager(()->hello(FileWire.VERSION,1000),p->true,true);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertEquals(FileStartupException.Stage.ROOT_IDENTITY,error.stage);assertTrue(error.getMessage().contains("uid=1000"));
    }
    @Test public void deadlineDoesNotPublishLateWorkerOrReleaseSourceBeforeExit() throws Exception {
        CountDownLatch entered=new CountDownLatch(1),allow=new CountDownLatch(1);AtomicBoolean sourceClosed=new AtomicBoolean();
        AtomicReference<Process> process=new AtomicReference<>();
        manager=new FileManager(new FileManager.Launcher(){
            public Process start() throws IOException {
                entered.countDown();try{if(!allow.await(3,TimeUnit.SECONDS))throw new IOException("test latch timeout");}catch(InterruptedException e){throw new IOException(e);}
                Process p=worker();process.set(p);return p;
            }
            public void close(){sourceClosed.set(true);}
        },p->true,false,30000,100);
        try {
            FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
            assertTrue(entered.await(1,TimeUnit.SECONDS));assertEquals(FileStartupException.Stage.STARTUP_TIMEOUT,error.stage);
            manager.close();assertFalse(manager.awaitClosed(10));assertFalse(sourceClosed.get());
        } finally {allow.countDown();}
        assertTrue(manager.awaitClosed(10000));assertTrue(sourceClosed.get());assertFalse(process.get().isAlive());
    }
    @Test public void bootstrapCleanupFailureCannotPublishUsableWorker() throws Exception {
        AtomicInteger releases=new AtomicInteger();
        manager=new FileManager(new FileManager.Launcher(){
            public Process start() throws IOException {return worker();}
            public void releaseBootstrap(Process p) throws IOException {releases.incrementAndGet();throw new IOException("fixture unlink denied");}
        },p->true,false);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertEquals(FileStartupException.Stage.IMAGE_PREPARE,error.stage);assertEquals(1,releases.get());
    }
    @Test public void stderrCaptureIsBounded() {
        manager=new FileManager(()->new ProcessBuilder("python3","-c","import sys;sys.stderr.write('D'*100000);sys.stderr.flush();sys.exit(37)").start(),p->true,true);
        FileStartupException error=assertThrows(FileStartupException.class,()->manager.open(FileCancellation.NONE));
        assertTrue(error.getMessage().length()<6500);assertTrue(error.getMessage().contains("exit=37"));
    }
}
