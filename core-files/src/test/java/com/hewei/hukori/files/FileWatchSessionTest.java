package com.hewei.hukori.files;

import org.junit.Test;
import static org.junit.Assert.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class FileWatchSessionTest {
    private FileManager.Launcher launcher() {
        return new FileManager.Launcher(){public Process start() throws IOException {
            return new ProcessBuilder(System.getProperty("hukori.files.worker"),"--watch").start();
        }};
    }
    private FileWatchSession.Event take(BlockingQueue<FileWatchSession.Event> queue,int kind,String path) throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        for(;;){long left=until-System.nanoTime();assertTrue("event deadline",left>0);
            FileWatchSession.Event e=queue.poll(left,TimeUnit.NANOSECONDS);assertNotNull("missing event "+kind+" "+path,e);
            if(e.kind==kind&&e.path.equals(path))return e;
        }
    }
    @Test public void actualKernelWriteCloseMoveAndDelete() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-test-");Path from=root.resolve("draft"),to=root.resolve("ready");
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();List<String> failures=new CopyOnWriteArrayList<>();
        FileWatchSession session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,false)),false,events::add,failures::add);
        try {
            try(OutputStream out=Files.newOutputStream(from)) {
                out.write(1);assertEquals(0,take(events,1,from.toString()).proof);
            }
            assertEquals(1,take(events,5,from.toString()).proof);
            Files.move(from,to);
            FileWatchSession.Event moved=take(events,3,to.toString());
            assertEquals(from.toString(),moved.oldPath);assertEquals(2,moved.proof);assertTrue(moved.cookie>0);
            Files.delete(to);take(events,4,to.toString());assertTrue(failures.toString(),failures.isEmpty());
        } finally {session.close();assertTrue(session.isTerminated());Files.deleteIfExists(from);Files.deleteIfExists(to);Files.delete(root);}
    }
    @Test public void externalMoveDoesNotClaimWriteCompletionWhileHandleRemainsOpen() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-move-");Path outside=Files.createTempDirectory("hukori-watch-source-");
        Path from=outside.resolve("draft"),to=root.resolve("file");BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        FileWatchSession session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,false)),false,events::add,s->{});
        try {
            try(OutputStream out=Files.newOutputStream(from)) {
                out.write(1);Files.move(from,to);FileWatchSession.Event e=take(events,3,to.toString());assertEquals(3,e.proof);assertEquals("",e.oldPath);
                out.write(2);
            }
            assertEquals(1,take(events,5,to.toString()).proof);
        } finally {session.close();Files.deleteIfExists(from);Files.deleteIfExists(to);Files.delete(root);Files.delete(outside);}
    }
    private long watchCount(Process process) throws Exception {
        try(var infos=Files.list(Path.of("/proc",Long.toString(process.pid()),"fdinfo"))) {
            long count=0;
            for(Path info:infos.toList())for(String line:Files.readAllLines(info))if(line.startsWith("inotify wd:"))count++;
            return count;
        }
    }
    @Test public void movedOpenInodeClosesOnceAndReleasesItsSupplementalWatch() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-inode-");
        Path watched=Files.createDirectory(root.resolve("watched")),outside=Files.createDirectory(root.resolve("outside"));
        Path source=outside.resolve("source"),destination=watched.resolve("destination"),renamed=watched.resolve("renamed");
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();List<Process> children=new ArrayList<>();
        List<String> failures=new CopyOnWriteArrayList<>();
        FileManager.Launcher owned=()->{Process child=launcher().start();children.add(child);return child;};
        FileWatchSession session=FileWatchSession.open(owned,List.of(new FileWatchSession.Watch(watched.toString(),true,false)),false,events::add,failures::add);
        try {
            Process worker=children.get(0);long baseline=watchCount(worker);
            try(OutputStream writer=Files.newOutputStream(source)) {
                writer.write(1);Files.move(source,destination);assertEquals(3,take(events,3,destination.toString()).proof);
                assertEquals(baseline+1,watchCount(worker));
                Files.move(destination,renamed);take(events,3,renamed.toString());
                assertEquals(baseline+1,watchCount(worker));writer.write(2);
            }
            assertEquals(1,take(events,5,renamed.toString()).proof);assertEquals(baseline,watchCount(worker));
            long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(150);
            for(;;){long left=end-System.nanoTime();if(left<=0)break;
                FileWatchSession.Event event=events.poll(left,TimeUnit.NANOSECONDS);if(event==null)break;
                assertFalse("directory and inode must not duplicate CLOSE_WRITE",event.kind==5&&event.path.equals(renamed.toString()));
            }
            Files.write(renamed,new byte[]{3});assertEquals(1,take(events,5,renamed.toString()).proof);
            assertTrue(failures.toString(),failures.isEmpty());
        } finally {
            session.close();assertTrue(session.isTerminated());
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    @Test public void pendingInodeWatchRetiresOnMoveOutAndDoesNotFollowSymlinks() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-inode-retire-");
        Path watched=Files.createDirectory(root.resolve("watched")),outside=Files.createDirectory(root.resolve("outside"));
        Path source=outside.resolve("source"),destination=watched.resolve("destination");
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();List<Process> children=new ArrayList<>();
        List<String> failures=new CopyOnWriteArrayList<>();
        FileManager.Launcher owned=()->{Process child=launcher().start();children.add(child);return child;};
        FileWatchSession session=FileWatchSession.open(owned,List.of(new FileWatchSession.Watch(watched.toString(),true,false)),false,events::add,failures::add);
        try {
            Process worker=children.get(0);long baseline=watchCount(worker);
            try(OutputStream writer=Files.newOutputStream(source)) {
                writer.write(1);Files.move(source,destination);take(events,3,destination.toString());
                assertEquals(baseline+1,watchCount(worker));Files.move(destination,source);
                take(events,3,destination.toString());assertEquals(baseline,watchCount(worker));writer.write(2);
            }
            assertNull("moved-out close is outside the subscription",events.poll(150,TimeUnit.MILLISECONDS));
            Path link=outside.resolve("link");Files.createSymbolicLink(link,source);Files.move(link,destination);
            assertEquals(3,take(events,3,destination.toString()).proof);assertEquals(baseline,watchCount(worker));
            Files.write(source,new byte[]{3});assertNull("must not watch the symlink target",events.poll(150,TimeUnit.MILLISECONDS));
            assertTrue(failures.toString(),failures.isEmpty());
        } finally {
            session.close();assertTrue(session.isTerminated());
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    @Test public void exactFileSurvivesAtomicReplacementAndLastOwnerExits() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-replace-");Path target=root.resolve("target"),temp=root.resolve("temp");
        Files.write(target,new byte[]{0});BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        FileWatchSession session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(target.toString(),false,false)),false,events::add,s->{});
        try {
            Files.write(temp,new byte[]{1});Files.move(temp,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            assertEquals(2,take(events,3,target.toString()).proof);
            Files.write(target,new byte[]{2});take(events,5,target.toString());
        } finally {session.close();session.close();assertTrue(session.isTerminated());Files.deleteIfExists(temp);Files.deleteIfExists(target);Files.delete(root);}
    }
    @Test public void recursiveNewDirectoryAndRenameKeepRealPathWithoutHistoricalReplay() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-tree-");
        Path first=Files.createDirectory(root.resolve("first")), moved=root.resolve("moved");
        Files.write(first.resolve("existing"),new byte[]{0});
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        List<String> failures=new CopyOnWriteArrayList<>();
        FileWatchSession session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,true)),false,events::add,failures::add);
        try {
            assertTrue("startup must not replay existing files",events.isEmpty());
            Path sub=Files.createDirectory(first.resolve("sub"));take(events,1,sub.toString());
            Path file=sub.resolve("file");Files.write(file,new byte[]{1});take(events,5,file.toString());
            Files.move(first,moved);take(events,3,moved.toString());
            file=moved.resolve("sub/file");Files.write(file,new byte[]{2});take(events,5,file.toString());
            Files.delete(file);take(events,4,file.toString());
            assertTrue(failures.toString(),failures.isEmpty());
        } finally {
            session.close();assertTrue(session.isTerminated());
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    @Test public void deletionAndRecreationOfWatchRootRearmsFromAncestorEvents() throws Exception {
        Path parent=Files.createTempDirectory("hukori-watch-recreate-");Path root=Files.createDirectory(parent.resolve("root"));
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        FileWatchSession session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,true)),false,events::add,s->{});
        try {
            Files.delete(root);take(events,4,root.toString());
            Files.createDirectory(root);take(events,1,root.toString());
            Path file=root.resolve("new");Files.write(file,new byte[]{1});take(events,5,file.toString());Files.delete(file);
        } finally {session.close();Files.delete(root);Files.delete(parent);}
    }
    @Test public void traversableUnreadableAncestorDoesNotRejectAccessibleRoot() throws Exception {
        Path ancestor=Files.createTempDirectory("hukori-watch-permission-");
        Path parent=Files.createDirectory(ancestor.resolve("parent"));
        Path root=Files.createDirectory(parent.resolve("root"));
        var permissions=Files.getPosixFilePermissions(ancestor);
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        List<String> failures=new CopyOnWriteArrayList<>();FileWatchSession session=null;
        try {
            Files.setPosixFilePermissions(ancestor,java.nio.file.attribute.PosixFilePermissions.fromString("--x------"));
            org.junit.Assume.assumeFalse("requires a user subject to directory read permissions",Files.isReadable(ancestor));
            session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,true)),false,events::add,failures::add);
            Path file=root.resolve("file");Files.write(file,new byte[]{1});take(events,5,file.toString());
            Files.delete(file);take(events,4,file.toString());
            Files.delete(root);take(events,4,root.toString());
            Files.createDirectory(root);take(events,1,root.toString());
            Files.write(file,new byte[]{2});take(events,5,file.toString());Files.delete(file);
            assertTrue(failures.toString(),failures.isEmpty());
        } finally {
            if(session!=null){session.close();assertTrue(session.isTerminated());}
            Files.setPosixFilePermissions(ancestor,permissions);
            try(var paths=Files.walk(ancestor)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    @Test public void unreadableRequiredParentStillRejectsStartup() throws Exception {
        Path parent=Files.createTempDirectory("hukori-watch-required-parent-");
        Path root=Files.createDirectory(parent.resolve("root"));var permissions=Files.getPosixFilePermissions(parent);
        FileWatchSession session=null;
        try {
            Files.setPosixFilePermissions(parent,java.nio.file.attribute.PosixFilePermissions.fromString("--x------"));
            org.junit.Assume.assumeFalse("requires a user subject to directory read permissions",Files.isReadable(parent));
            try {
                session=FileWatchSession.open(launcher(),List.of(new FileWatchSession.Watch(root.toString(),true,false)),false,e->{},s->{});
                fail("cannot claim replacement coverage without a readable parent");
            } catch(FileWatchSession.StartupException expected) {
                session=expected.retainedSession();assertNull("failed child must exit",session);
            }
        } finally {
            if(session!=null)session.close();Files.setPosixFilePermissions(parent,permissions);
            Files.delete(root);Files.delete(parent);
        }
    }
    @Test public void failedBootstrapReleaseNeverPublishesProvisionalEvents() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-bootstrap-");Path file=root.resolve("provisional");
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        List<Process> owned=new ArrayList<>();
        FileManager.Launcher launcher=new FileManager.Launcher() {
            boolean first=true;
            public Process start() throws IOException {
                Process process=new ProcessBuilder(System.getProperty("hukori.files.worker"),"--watch").start();
                owned.add(process);return process;
            }
            public void releaseBootstrap(Process process) {
                if(first){first=false;try {Files.write(file,new byte[]{1});}catch(IOException error){throw new UncheckedIOException(error);}
                    try { assertNull("no provisional event during bootstrap",events.poll(200,TimeUnit.MILLISECONDS)); }
                    catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException(error);}
                    throw new IllegalStateException("bootstrap release fixture");}
            }
        };
        try {
            try {
                FileWatchSession.open(launcher,List.of(new FileWatchSession.Watch(root.toString(),true,false)),false,events::add,s->{});
                fail("bootstrap failure must reject startup");
            } catch(FileWatchSession.StartupException failure) {
                assertNull(failure.retainedSession());
                assertEquals("bootstrap release fixture",failure.getCause().getMessage());
            }
            assertTrue("failed startup must not publish",events.isEmpty());
            assertTrue("owned child must exit",owned.stream().noneMatch(Process::isAlive));
        } finally {Files.deleteIfExists(file);Files.delete(root);}
    }
    @Test public void startupDeadlineDuringBootstrapRejectsReadyChild() throws Exception {
        Path root=Files.createTempDirectory("hukori-watch-deadline-");Path file=root.resolve("provisional");
        BlockingQueue<FileWatchSession.Event> events=new LinkedBlockingQueue<>();
        List<Process> owned=new ArrayList<>();
        FileManager.Launcher launcher=new FileManager.Launcher() {
            boolean first=true;
            public Process start() throws IOException {
                Process child=new ProcessBuilder(System.getProperty("hukori.files.worker"),"--watch").start();
                owned.add(child);return child;
            }
            public void releaseBootstrap(Process child) throws IOException {
                if(!first)return;first=false;
                Files.write(file,new byte[]{1});
                try {
                    // Keep ownership provisional until the real startup deadline exits this child.
                    assertTrue("startup deadline must retire its child",child.waitFor(20,TimeUnit.SECONDS));
                } catch(InterruptedException error) {Thread.currentThread().interrupt();throw new IOException(error);}
            }
        };
        FileWatchSession retained=null;
        try {
            try {
                retained=FileWatchSession.open(launcher,List.of(new FileWatchSession.Watch(root.toString(),true,false)),false,events::add,s->{});
                fail("expired bootstrap handoff must reject startup even after native READY");
            } catch(FileWatchSession.StartupException failure) {
                retained=failure.retainedSession();
                assertEquals("File watch startup timed out",failure.getCause().getMessage());
                assertNull("deadline cleanup must finish",retained);
            }
            assertTrue("expired startup must not publish provisional events",events.isEmpty());
            assertTrue("owned child must really exit",owned.stream().noneMatch(Process::isAlive));
        } finally {
            if(retained!=null)retained.close();
            Files.deleteIfExists(file);Files.delete(root);
        }
    }
    @Test public void failedStartupRetainsCleanupOwnerUntilLauncherActuallyCloses() throws Exception {
        FileManager.Launcher launcher=new FileManager.Launcher() {
            int attempts;
            public Process start() throws IOException { return new ProcessBuilder(System.getProperty("hukori.files.worker"),"--watch").start(); }
            public void close() { if(attempts++==0)throw new IllegalStateException("owned cleanup fixture"); }
        };
        // Native validation rejects this path; the launcher deliberately fails its first close.
        try {
            FileWatchSession.open(launcher,List.of(new FileWatchSession.Watch("/tmp/../hukori-invalid",true,false)),false,e->{},s->{});
            fail("invalid path must fail startup");
        } catch(FileWatchSession.StartupException failure) {
            assertNotNull("failed cleanup must retain its owner",failure.retainedSession());
            failure.retainedSession().close();assertTrue(failure.retainedSession().isTerminated());
        }
    }

}
