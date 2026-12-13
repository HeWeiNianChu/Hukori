package com.hewei.hukori.hook

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider

/** Versioned AOSP-shaped boundaries; production adapter bytecode is loaded unchanged.
 * Native capture/commit effects are controlled receipts, not evidence of a device/GPU result. */
internal class HukoriScreenshotPlatformFixture(
    val version: Int,
    private val creationMetadata: Boolean = version >= 27,
    private val nativeMetadata: Boolean = true,
    private val modernCapture: Boolean = false,
    private val synchronousCapture: Boolean = false,
    private val policyCapture: Boolean = false,
) : AutoCloseable {
    private val root = Files.createTempDirectory("hukori-screenshot-contract-").toFile()
    private val modern = version >= 29
    private val committed = version >= 31
    private val parcelable = version >= 28
    val loader: ClassLoader
    init {
        val source = linkedMapOf<String, String>()
        fun java(name: String, body: String) { source[name] = "package ${name.substringBeforeLast('.')};\n$body" }
        java("android.os.Parcelable", "public interface Parcelable { void writeToParcel(Parcel p,int flags); interface Creator<T> { T createFromParcel(Parcel p); T[] newArray(int size); } }")
        java("android.os.Parcel", """
            public class Parcel {
                private final java.util.ArrayList<Long> data=new java.util.ArrayList<>(); private int position;
                public static int outstanding,obtained; public static Parcel obtain(){outstanding++;obtained++;return new Parcel();}
                public void writeLong(long value){data.add(value);} public long readLong(){return data.get(position++);}
                public void setDataPosition(int position){this.position=position;} public void recycle(){outstanding--;}
            }
        """)
        java("android.os.IBinder", "public interface IBinder {}")
        java("android.os.Binder", "public class Binder implements IBinder { public final long id; public Binder(long id){this.id=id;} }")
        java("android.os.Process", "public class Process { public static int myUid(){return 1000;} }")
        java("android.os.Looper", "public class Looper { private static final Looper CURRENT=new Looper(); public static Looper myLooper(){return CURRENT;} }")
        java("android.os.Handler", """
            public class Handler {
                public final java.util.ArrayDeque<Runnable> queue=new java.util.ArrayDeque<>();
                public Handler(){} public Handler(Looper looper){} public boolean post(Runnable r){queue.add(r);return true;}
                public Looper getLooper(){return Looper.myLooper();} public void drain(){while(!queue.isEmpty())queue.remove().run();}
            }
        """)
        java("android.os.Bundle", """
            public class Bundle {
                private final java.util.Map<String,Object> data=new java.util.HashMap<>();
                public void putBinder(String k,IBinder v){data.put(k,v);} public IBinder getBinder(String k){return (IBinder)data.get(k);}
                public void putInt(String k,int v){data.put(k,v);} public int getInt(String k){return (Integer)data.getOrDefault(k,0);}
                public void putParcelable(String k,Parcelable v){data.put(k,v);} public <T extends Parcelable> T getParcelable(String k){return (T)data.get(k);}
                public void putParcelableArrayList(String k,java.util.ArrayList<? extends Parcelable> v){data.put(k,v);}
                public <T extends Parcelable> java.util.ArrayList<T> getParcelableArrayList(String k){return (java.util.ArrayList<T>)data.get(k);}
                public void setClassLoader(ClassLoader value){}
            }
        """)
        java("android.util.Log", "public class Log { public static int e(String t,String m){return 0;} public static int e(String t,String m,Throwable e){return 0;} }")
        java("android.util.SparseArray", "public class SparseArray<T> { private final java.util.Map<Integer,T> data=new java.util.HashMap<>(); public T get(int key){return data.get(key);} public void put(int key,T value){data.put(key,value);} }")
        java("android.content.pm.PackageManager", "public class PackageManager { public static final int PERMISSION_GRANTED=0; }")
        java("android.content.Context", """
            public class Context {
                public int permission=0; public final android.view.Display display=new android.view.Display();
                public final android.view.WindowManager windows=new android.view.WindowManager(){public android.view.Display getDefaultDisplay(){return display;}};
                public int checkSelfPermission(String p){return permission;}
                public <T> T getSystemService(Class<T> type){return type.cast(windows);}
            }
        """)
        java("android.view.Display", "public class Display { public int id; public int getDisplayId(){return id;} }")
        java("android.view.ViewGroup", "public class ViewGroup { public static class LayoutParams {} }")
        java("android.view.WindowManager", """
            public interface WindowManager {
                Display getDefaultDisplay();
                public static class LayoutParams extends ViewGroup.LayoutParams {
                    public int privateFlags; public int type=2010; private CharSequence title="HukoriScreenshot";
                    public CharSequence getTitle(){return title;} public void setTitle(CharSequence value){title=value;}
                    ${if (creationMetadata) "public static final int PRIVATE_FLAG_IS_ROUNDED_CORNERS_OVERLAY=0x00100000;" else ""}
                }
            }
        """)
        java("android.view.View", """
            public class View {
                public ViewGroup.LayoutParams params=new WindowManager.LayoutParams(); public boolean attached=true;
                public ViewRootImpl root=new ViewRootImpl(); public ViewRootImpl getViewRootImpl(){return root;}
                public ViewGroup.LayoutParams getLayoutParams(){return params;} public boolean isAttachedToWindow(){return attached;}
            }
        """)
        java("android.view.ViewRootImpl", """
            public class ViewRootImpl {
                ${if (modern) """
                    public final SurfaceControl surface=new SurfaceControl(); public SurfaceControl getSurfaceControl(){return surface;}
                    public interface SurfaceChangedCallback { void surfaceCreated(SurfaceControl.Transaction t); void surfaceReplaced(SurfaceControl.Transaction t); void surfaceDestroyed(); }
                    public void addSurfaceChangedCallback(SurfaceChangedCallback value){} public void removeSurfaceChangedCallback(SurfaceChangedCallback value){}
                """ else ""}
            }
        """)
        java("android.view.SurfaceSession", "public class SurfaceSession {}")
        java("android.view.Surface", "public class Surface {}")
        java("android.graphics.Rect", "public class Rect { public int left,top,right,bottom; public Rect(int l,int t,int r,int b){left=l;top=t;right=r;bottom=b;} }")
        java("android.graphics.ColorSpace", """
            public class ColorSpace {
                public enum Named { SRGB, DISPLAY_P3 } private final int id;
                private ColorSpace(int id){this.id=id;} public int getId(){return id;}
                public static ColorSpace get(Named named){return new ColorSpace(named.ordinal());}
                public boolean equals(Object other){return other instanceof ColorSpace && ((ColorSpace)other).id==id;}
            }
        """)
        java("android.graphics.GraphicBuffer", """
            public class GraphicBuffer implements android.os.Parcelable {
                public int width,height,usage,destroyed; public boolean failDestroy;
                public GraphicBuffer(int width,int height){this.width=width;this.height=height;}
                public int getWidth(){return width;} public int getHeight(){return height;} public int getUsage(){return usage;}
                public void destroy(){destroyed++;if(failDestroy)throw new IllegalStateException("destroy-failed");}
                public void writeToParcel(android.os.Parcel p,int flags){}
            }
        """)
        java("android.graphics.Bitmap", """
            public class Bitmap {
                public enum Config { ARGB_8888 } public boolean recycled; public int width,height;
                public static int legacyWraps,modernWraps; public static Bitmap hardware; public static boolean failCopy;
                private Bitmap(int w,int h){width=w;height=h;}
                ${if (modernCapture) "public static Bitmap wrapHardwareBuffer(android.hardware.HardwareBuffer b,ColorSpace s){modernWraps++;if(b.failRead)throw new IllegalStateException(\"readback-failed\");return hardware=new Bitmap(b.width,b.height);}" else ""}
                ${if (modern) """
                    public static Bitmap wrapHardwareBuffer(GraphicBuffer b,ColorSpace s){modernWraps++;return hardware=new Bitmap(b.width,b.height);}
                """ else """
                    public static Bitmap createHardwareBitmap(GraphicBuffer b){legacyWraps++;return hardware=new Bitmap(b.width,b.height);}
                """}
                public Bitmap copy(Config c,boolean mutable){if(failCopy)throw new IllegalStateException("readback-failed");return new Bitmap(width,height);}
                public void recycle(){recycled=true;}
            }
        """)
        if(modernCapture) {
            java("android.hardware.HardwareBuffer", """
                public class HardwareBuffer implements AutoCloseable {
                    public static final long USAGE_PROTECTED_CONTENT=16384L;
                    public final int width,height; public long usage; public int closes; public boolean failRead;
                    public HardwareBuffer(int w,int h){width=w;height=h;}
                    public long getUsage(){return usage;} public int getWidth(){return width;} public int getHeight(){return height;}
                    public void close(){closes++;}
                }
            """)
            java("android.window.ScreenCapture", """
                public class ScreenCapture {
                    public static String failure=""; public static boolean failRedaction,entered;
                    public static Runnable afterCallback,late; public static int setters;
                    public static final java.util.List<DisplayCaptureArgs.Builder> attempts=new java.util.ArrayList<>();
                    public static final java.util.List<android.hardware.HardwareBuffer> buffers=new java.util.ArrayList<>();
                    public static class DisplayCaptureArgs {
                        public final Builder source; DisplayCaptureArgs(Builder b){source=b;}
                        public static class Builder {
                            public final android.os.IBinder token; public android.graphics.Rect crop;
                            public int width,height,secure,protectedPolicy;
                            public Builder(android.os.IBinder t){token=t;}
                            public Builder setSourceCrop(android.graphics.Rect r){crop=r;return this;}
                            public Builder setSize(int w,int h){width=w;height=h;return this;}
                            ${if (policyCapture) """
                            public Builder setSecureContentPolicy(int s){secure=s;return this;}
                            public Builder setProtectedContentPolicy(int p){
                                setters++;if(p==1 && failure.equals("setter"))throw new IllegalStateException("protected-setter");
                                protectedPolicy=p;return this;
                            }
                            """ else """
                            public Builder setCaptureSecureLayers(boolean s){secure=s?1:0;return this;}
                            public Builder setAllowProtected(boolean p){
                                setters++;if(p && failure.equals("setter"))throw new IllegalStateException("protected-setter");
                                protectedPolicy=p?1:0;return this;
                            }
                            """}
                            public DisplayCaptureArgs build(){return new DisplayCaptureArgs(this);}
                        }
                    }
                    public static class ScreenshotHardwareBuffer {
                        final android.hardware.HardwareBuffer buffer; ScreenshotHardwareBuffer(android.hardware.HardwareBuffer b){buffer=b;}
                        public android.hardware.HardwareBuffer getHardwareBuffer(){return buffer;}
                        public android.graphics.ColorSpace getColorSpace(){return android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB);}
                    }
                    public static class ScreenCaptureListener {
                        final java.util.function.ObjIntConsumer<ScreenshotHardwareBuffer> consumer;
                        public ScreenCaptureListener(java.util.function.ObjIntConsumer<ScreenshotHardwareBuffer> c){consumer=c;}
                    }
                    ${if (synchronousCapture) """
                    public static ScreenshotHardwareBuffer captureDisplay(DisplayCaptureArgs args){
                        if(entered)throw new AssertionError("retried before submission returned");
                        entered=true;attempts.add(args.source);
                        try {
                            if(failure.equals("null"))return null; // The framework's bounded wait may expire.
                            if(failure.equals("throw"))throw new IllegalStateException("submission unknown");
                            boolean fails=args.source.protectedPolicy==1 || failRedaction;
                            android.hardware.HardwareBuffer b=new android.hardware.HardwareBuffer(args.source.width,args.source.height);
                            buffers.add(b);
                            if(fails && failure.equals("protected"))b.usage=android.hardware.HardwareBuffer.USAGE_PROTECTED_CONTENT;
                            if(fails && failure.equals("readback"))b.failRead=true;
                            return new ScreenshotHardwareBuffer(b);
                        } finally { entered=false; }
                    }
                    """ else """
                    public static ${if (policyCapture) "void" else "int"} captureDisplay(DisplayCaptureArgs args,ScreenCaptureListener listener){
                        if(entered)throw new AssertionError("retried before submission returned");
                        entered=true;attempts.add(args.source);
                        boolean fails=args.source.protectedPolicy==1 || failRedaction;
                        android.hardware.HardwareBuffer b=new android.hardware.HardwareBuffer(args.source.width,args.source.height);
                        buffers.add(b);
                        try {
                            if(fails && (failure.equals("protected") || failure.equals("deferred")))b.usage=android.hardware.HardwareBuffer.USAGE_PROTECTED_CONTENT;
                            if(fails && failure.equals("readback"))b.failRead=true;
                            if(fails && failure.startsWith("unknown")) {
                                late=()->listener.consumer.accept(new ScreenshotHardwareBuffer(b),failure.equals("unknown-success")?0:5);
                                throw new IllegalStateException("accepted, completion unknown");
                            }
                            if(fails && failure.equals("fatal"))throw new AssertionError("fatal submission");
                            if(fails && failure.equals("deferred"))late=()->listener.consumer.accept(new ScreenshotHardwareBuffer(b),0);
                            else listener.consumer.accept(new ScreenshotHardwareBuffer(b),fails && failure.equals("callback")?5:0);
                            if(afterCallback!=null)afterCallback.run();
                            ${if (policyCapture) "return;" else "return fails && failure.equals(\"rejection\")?5:0;"}
                        } finally { entered=false; }
                    }
                    """}
                }
            """)
        }
        java("android.view.SurfaceControl", """
            public class SurfaceControl ${if (parcelable) "implements android.os.Parcelable" else ""} {
                private static long next=1; private long mNativeObject=next++; public int releases; public boolean failRelease;
                public static int transfers,captures,copies; public static Object[] lastCapture; public static boolean failCapture;
                public SurfaceControl(){} public SurfaceControl(SurfaceControl from){transfers++;mNativeObject=from.mNativeObject;from.mNativeObject=0;}
                ${if (modern) "public SurfaceControl(SurfaceControl from,String callsite){copies++;mNativeObject=from.mNativeObject;}" else ""}
                public void release(){releases++;if(failRelease)throw new IllegalStateException("release-failed");mNativeObject=0;}
                public long nativeId(){return mNativeObject;}
                ${if (modern) "public boolean isValid(){return mNativeObject!=0;}" else ""}
                ${if (creationMetadata) "public static final int WINDOW_TYPE_DONT_SCREENSHOT=441731;" else ""}
                ${if (nativeMetadata) "private static native long nativeCreate(SurfaceSession s,String n,int w,int h,int format,int flags,long parent,int windowType,int ownerUid);" else ""}
                ${if (parcelable) """
                    public void writeToParcel(android.os.Parcel p,int flags){p.writeLong(mNativeObject);}
                    public static final android.os.Parcelable.Creator<SurfaceControl> CREATOR=new android.os.Parcelable.Creator<SurfaceControl>() {
                        public SurfaceControl createFromParcel(android.os.Parcel p){long handle=p.readLong();if(handle==0)throw new IllegalArgumentException("released");SurfaceControl copy=new SurfaceControl();copy.mNativeObject=handle;return copy;}
                        public SurfaceControl[] newArray(int size){return new SurfaceControl[size];}
                    };
                """ else ""}
                ${if (modern) """
                    public static android.os.IBinder getPhysicalDisplayToken(long id){return new android.os.Binder(id);}
                    public static class ScreenshotGraphicBuffer {
                        final android.graphics.GraphicBuffer buffer; ScreenshotGraphicBuffer(int w,int h){buffer=new android.graphics.GraphicBuffer(w,h);}
                        public android.graphics.GraphicBuffer getGraphicBuffer(){return buffer;}
                        public android.graphics.ColorSpace getColorSpace(){return android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB);}
                    }
                    public static ScreenshotGraphicBuffer screenshotToBuffer(android.os.IBinder t,android.graphics.Rect r,int w,int h,boolean identity,int rotation){captures++;lastCapture=new Object[]{t,r,w,h,identity,rotation};return new ScreenshotGraphicBuffer(w,h);}
                    public static ScreenshotGraphicBuffer screenshotToBufferWithSecureLayersUnsafe(android.os.IBinder t,android.graphics.Rect r,int w,int h,boolean identity,int rotation){return screenshotToBuffer(t,r,w,h,identity,rotation);}
                """ else """
                    private static android.graphics.GraphicBuffer nativeScreenshotToBuffer(android.os.IBinder t,android.graphics.Rect r,int w,int h,int min,int max,boolean all,boolean identity,int rotation){
                        captures++;lastCapture=new Object[]{t,r,w,h,min,max,all,identity,rotation};
                        if(failCapture)throw new IllegalStateException("submitted-capture-failure");return new android.graphics.GraphicBuffer(w,h);
                    }
                    ${if (parcelable) "public static android.graphics.GraphicBuffer captureLayers(android.os.IBinder t,android.graphics.Rect r,float scale){throw new AssertionError(\"must not substitute a partial layer tree\");}" else ""}
                """}
                ${if (committed) "public interface TransactionCommittedListener { void onTransactionCommitted(); }" else ""}
                ${if (parcelable) """
                    public static class Transaction {
                        public int applications,closes,hides,shows,skips; public boolean sync,failApply,failClose,earlyCommit;
                        public SurfaceControl hiddenSurface,shownSurface;
                        public Runnable onClose,onApply; ${if (committed) "private TransactionCommittedListener listener;" else ""}
                        public Transaction(){} public Transaction hide(SurfaceControl s){hides++;hiddenSurface=s;return this;}
                        public Transaction show(SurfaceControl s){shows++;shownSurface=s;return this;}
                        ${if (modern) "public Transaction setSkipScreenshot(SurfaceControl s,boolean value){if(!value)throw new AssertionError();skips++;return this;}" else ""}
                        public void apply(boolean sync){this.sync=sync;applications++;if(onApply!=null)onApply.run();if(failApply)throw new IllegalStateException("apply-failed");}
                        public void close(){closes++;if(onClose!=null)onClose.run();if(failClose)throw new IllegalStateException("close-failed");}
                        ${if (committed) """
                            public Transaction addTransactionCommittedListener(java.util.concurrent.Executor executor,TransactionCommittedListener listener){this.listener=listener;return this;}
                            public void apply(){applications++;if(earlyCommit)commit();if(onApply!=null)onApply.run();if(failApply)throw new IllegalStateException("apply-failed");}
                            public void commit(){listener.onTransactionCommitted();}
                        """ else ""}
                    }
                """ else ""}
            }
        """)
        java("android.view.DisplayInfo", """
            public class DisplayInfo { public int logicalWidth=1080,logicalHeight=1920,rotation=1;
                ${if (modern) "public DisplayAddress.Physical address=new DisplayAddress.Physical(73);" else ""}
            }
        """)
        if (modern) java("android.view.DisplayAddress", "public class DisplayAddress { public static class Physical { private long id; public Physical(long id){this.id=id;} public long getPhysicalDisplayId(){return id;} } }")
        java("android.hardware.display.DisplayManagerInternal", "public abstract class DisplayManagerInternal { public abstract android.view.DisplayInfo getDisplayInfo(int id); }")
        java("com.android.server.display.DisplayDevice", """
            public class DisplayDevice { final Object lock; final android.os.IBinder token;
                public DisplayDevice(Object lock,int id){this.lock=lock;token=new android.os.Binder(id);}
                public final android.os.IBinder getDisplayTokenLocked(){if(!Thread.holdsLock(lock))throw new AssertionError("display-lock");return token;}
            }
        """)
        java("com.android.server.display.LogicalDisplay", """
            public class LogicalDisplay { final Object lock; final DisplayDevice device;
                public LogicalDisplay(Object lock,int id){this.lock=lock;device=new DisplayDevice(lock,id);}
                public DisplayDevice getPrimaryDisplayDeviceLocked(){if(!Thread.holdsLock(lock))throw new AssertionError("display-lock");return device;}
            }
        """)
        java("com.android.server.display.DisplayManagerService", """
            public class DisplayManagerService {
                public final Object mSyncRoot=new Object(); public final android.util.SparseArray<LogicalDisplay> mLogicalDisplays=new android.util.SparseArray<>();
                public DisplayManagerService(){mLogicalDisplays.put(0,new LogicalDisplay(mSyncRoot,0));mLogicalDisplays.put(7,new LogicalDisplay(mSyncRoot,7));}
                public final class LocalService extends android.hardware.display.DisplayManagerInternal {
                    public android.view.DisplayInfo getDisplayInfo(int id){return mLogicalDisplays.get(id)!=null?new android.view.DisplayInfo():null;}
                }
                public LocalService local(){return new LocalService();}
            }
        """)
        val policyName = if (version < 28) "android.view.WindowManagerPolicy" else "com.android.server.policy.WindowManagerPolicy"
        java(policyName, "public interface WindowManagerPolicy { default int getWindowLayerFromTypeLw(int type,boolean internal){return type==2010?26:2;} }")
        java("com.android.server.wm.WindowManagerInternal", "public class WindowManagerInternal {}")
        java("com.android.server.wm.WindowManagerService", """
            public class WindowManagerService {
                public final Object ${if (modern) "mGlobalLock" else "mWindowMap"}=new Object(); public final RootWindowContainer mRoot=new RootWindowContainer();
                public final $policyName mPolicy=new $policyName(){};
                public final class LocalService extends WindowManagerInternal { public WindowManagerService owner(){return WindowManagerService.this;} } public LocalService local(){return new LocalService();}
            }
        """)
        java("com.android.server.wm.WindowContainer", """
            public class WindowContainer { public final android.view.SurfaceControl surface=new android.view.SurfaceControl();
                public android.view.SurfaceControl getSurfaceControl(){return surface;}
                public void forAllWindows(java.util.function.Consumer<Object> c,boolean top){c.accept(new WindowState());}
            }
        """)
        java("com.android.server.wm.WindowState", "public class WindowState extends WindowContainer { public android.view.WindowManager.LayoutParams mAttrs=new android.view.WindowManager.LayoutParams(); }")
        java("com.android.server.wm.RootWindowContainer", "public class RootWindowContainer { public WindowContainer getDisplayContent(int id){return new WindowContainer();} }")
        java("com.android.server.LocalServices", """
            public class LocalServices {
                public static final com.android.server.display.DisplayManagerService display=new com.android.server.display.DisplayManagerService();
                public static final com.android.server.wm.WindowManagerService window=new com.android.server.wm.WindowManagerService();
                public static <T> T getService(Class<T> type){return type.cast(type==android.hardware.display.DisplayManagerInternal.class?display.local():window.local());}
            }
        """)
        val javaFiles=source.map { (name,text) -> File(root,"src/${name.replace('.','/')}.java").apply { parentFile.mkdirs();writeText(text) } }
        val classes=File(root,"classes").apply { mkdirs() }
        val diagnostics=java.io.ByteArrayOutputStream()
        val compiler=checkNotNull(ToolProvider.getSystemJavaCompiler()) { "JDK 21 compiler required" }
        check(compiler.run(null,diagnostics,diagnostics,"-proc:none","-nowarn","-d",classes.path,*javaFiles.map { it.path }.toTypedArray())==0) { diagnostics.toString() }
        val parent=javaClass.classLoader!!
        val adapters=listOf("com.hewei.hukori.ipc.HukoriWindowCapture","com.hewei.hukori.ipc.HukoriSurfaceCommit",
            "com.hewei.hukori.ipc.HukoriSurfaceHandles","com.hewei.hukori.hook.ScreenshotPlatformAccess",
            "com.hewei.hukori.screenshot.LegacyScreenshotCapture","com.hewei.hukori.screenshot.ScreenshotCaptureTarget",
            "com.hewei.hukori.screenshot.SurfaceCommitBarrier","com.hewei.hukori.screenshot.CaptureBackend",
            "com.hewei.hukori.screenshot.CaptureAttemptFailure","com.hewei.hukori.screenshot.CaptureSubmissionUnknown")
        loader=object:URLClassLoader(arrayOf(classes.toURI().toURL()),parent) {
            override fun loadClass(name:String,resolve:Boolean):Class<*> = synchronized(this) {
                val value=findLoadedClass(name) ?: when {
                    name.startsWith("android.") || name.startsWith("com.android.server.") -> findClass(name)
                    adapters.any { name==it || name.startsWith("$it\$") } -> {
                        val bytes=parent.getResourceAsStream(name.replace('.','/')+".class")!!.use { it.readBytes() }
                        defineClass(name,bytes,0,bytes.size)
                    }
                    else -> super.loadClass(name,false)
                }
                if(resolve)resolveClass(value)
                value
            }
        }
    }
    fun type(name:String):Class<*> = loader.loadClass(name)
    fun singleton(name:String)=type(name).getField("INSTANCE").get(null)
    fun companion(name:String)=type(name).getField("Companion").get(null)
    fun new(name:String,vararg args:Any?):Any = type(name).constructors.single { it.parameterCount==args.size }.newInstance(*args)
    fun get(value:Any,name:String):Any? = value.javaClass.getField(name).get(value)
    fun set(value:Any,name:String,data:Any?) { value.javaClass.getField(name).set(value,data) }
    fun call(value:Any,name:String,vararg args:Any?):Any? = try {
        value.javaClass.methods.single { it.name==name && it.parameterCount==args.size }.invoke(value,*args)
    } catch(e:java.lang.reflect.InvocationTargetException) { throw e.targetException }
    override fun close() { (loader as URLClassLoader).close();check(root.deleteRecursively()) }
}
