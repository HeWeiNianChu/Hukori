package com.hewei.hukori.files;

import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.Charset;
import java.util.*;

/** Script-local adaptation. A java.io.File remains a real File with its original logical path. */
public final class FileBridge implements AutoCloseable {
    private final FileManager manager;
    private final FileCancellation cancellation;
    private FileSession session;
    private boolean closed;
    public FileBridge(FileManager manager,FileCancellation cancellation){this.manager=manager;this.cancellation=cancellation;}
    private FileSession session() throws IOException {
        if(closed)throw new IOException("File execution has ended");cancellation.check();
        if(session==null)session=manager.openLazy(cancellation);return session;
    }
    public Object construct(Constructor<?> ctor,Object[] args,Object unhandled) throws IOException {
        Class<?> type=ctor.getDeclaringClass();
        if(type!=FileInputStream.class&&type!=FileOutputStream.class&&type!=FileReader.class&&type!=FileWriter.class)return unhandled;
        if(args.length==0||args[0]==null||!(args[0] instanceof String||args[0] instanceof File))return unhandled;
        File file=args[0] instanceof File?(File)args[0]:new File((String)args[0]);if(!manager.manages(file))return unhandled;
        boolean append=false;Charset charset=Charset.defaultCharset();
        for(int i=1;i<args.length;i++){if(args[i] instanceof Boolean)append=(Boolean)args[i];else if(args[i] instanceof Charset)charset=(Charset)args[i];else throw new IOException("Unsupported file constructor overload");}
        if(type==FileInputStream.class)return new RemoteStreams.Input(session(),file);
        if(type==FileOutputStream.class)return new RemoteStreams.Output(session(),file,append);
        if(type==FileReader.class)return new RemoteStreams.Reader(session(),file,charset);
        return new RemoteStreams.Writer(session(),file,append,charset);
    }
    public Object invoke(Method method,Object target,Object[] args,Object unhandled) throws IOException {
        String name=method.getName();
        if(target instanceof RemoteStreams.Remote&&(name.equals("getFD")||name.equals("getChannel")))throw new UnsupportedOperationException("File descriptors and channels cannot be exported into the script process; use the stream API");
        if(method.getDeclaringClass()!=File.class)return unhandled;
        if(Modifier.isStatic(method.getModifiers())){
            if(name.equals("createTempFile")&&args.length==3&&args[2] instanceof File&&manager.manages((File)args[2])){
                String prefix=(String)args[0],suffix=args[1]==null?".tmp":(String)args[1];if(prefix.length()<3)throw new IllegalArgumentException("Prefix must be at least 3 characters");
                for(int i=0;i<16;i++){File f=new File((File)args[2],prefix+UUID.randomUUID()+suffix);if(session().create(f))return f;}throw new IOException("Cannot allocate unique temporary file");
            }return unhandled;
        }
        if(!(target instanceof File))return unhandled;File file=(File)target;
        boolean routed=manager.manages(file)||(name.equals("renameTo")&&args[0] instanceof File&&manager.manages((File)args[0]));
        if(!routed)return unhandled;
        switch(name){
        case "exists":return session().stat(file)[0]!=0;
        case "isFile":return (session().stat(file)[0]&0170000)==0100000;
        case "isDirectory":return (session().stat(file)[0]&0170000)==0040000;
        case "length":return session().stat(file)[1];
        case "lastModified":return session().stat(file)[2];
        case "canRead":return session().access(file,4);
        case "canWrite":return session().access(file,2);
        case "canExecute":return session().access(file,1);
        case "getCanonicalPath":return session().canonical(file);
        case "getCanonicalFile":return new File(session().canonical(file));
        case "createNewFile":return session().create(file);
        case "mkdir":return session().mkdir(file);
        case "mkdirs":return session().mkdirs(file);
        case "delete":return session().delete(file);
        case "renameTo":return session().rename(file,(File)args[0]);
        case "setLastModified":return session().mtime(file,((Number)args[0]).longValue());
        case "setReadOnly":return session().chmod(file,0222,false);
        case "setReadable":case "setWritable":case "setExecutable":{
            int bits=name.equals("setReadable")?0400:name.equals("setWritable")?0200:0100;
            if(args.length==2&&!(Boolean)args[1])bits|=bits>>3|bits>>6;
            return session().chmod(file,bits,(Boolean)args[0]);
        }
        case "getTotalSpace":return session().space(file,0);
        case "getFreeSpace":return session().space(file,1);
        case "getUsableSpace":return session().space(file,2);
        case "deleteOnExit":throw new UnsupportedOperationException("deleteOnExit is unavailable for execution-owned native files; delete explicitly");
        case "list":case "listFiles":{
            String[] names=session().list(file);if(names==null)return null;
            Object filter=args.length==0?null:args[0];boolean namesOnly=name.equals("list");
            if(namesOnly&&filter==null)return names;
            List<String> keptNames=namesOnly?new ArrayList<>(names.length):null;
            List<File> files=namesOnly?null:new ArrayList<>(names.length);
            for(String child:names){cancellation.check();
                if(filter instanceof FilenameFilter&&!((FilenameFilter)filter).accept(file,child))continue;
                File f=namesOnly&&!(filter instanceof FileFilter)?null:new File(file,child);
                if(filter instanceof FileFilter&&!((FileFilter)filter).accept(f))continue;
                if(namesOnly)keptNames.add(child);else files.add(f);
            }return namesOnly?keptNames.toArray(new String[0]):files.toArray(new File[0]);
        }
        default:return unhandled;
        }
    }
    @Override public void close(){closed=true;if(session!=null){session.close();session=null;}}
}
