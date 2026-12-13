package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class HukoriScreenshotLegacyContractsTest {
    private val windows="com.hewei.hukori.ipc.HukoriWindowCapture"
    private val commits="com.hewei.hukori.ipc.HukoriSurfaceCommit"
    private val handles="com.hewei.hukori.ipc.HukoriSurfaceHandles"
    private val legacy="com.hewei.hukori.screenshot.LegacyScreenshotCapture"
    private val targets="com.hewei.hukori.screenshot.ScreenshotCaptureTarget"
    private fun HukoriScreenshotPlatformFixture.target(token:Any?=null,root:Any?=null,excluded:List<Any> = emptyList(),buffer:Any?=null,
        width:Int=0,height:Int=0,rotation:Int=1,sourceWidth:Int=1080,sourceHeight:Int=1920):Any =
        new(targets,token,root,excluded,buffer,0,width,height,rotation,sourceWidth,sourceHeight)

    @Test fun oldCaptureUsesTheRequestedDisplayAllLayersRotationAndOriginalFailure() {
        for(version in listOf(26,27,28))HukoriScreenshotPlatformFixture(version).use { f ->
            val adapter=f.call(f.companion(legacy),"prepare",f.loader)!!
            val caps=f.call(adapter,"getCapabilities") as ScreenshotCapabilities
            val policy=if(version<28)ScreenshotProtection.THROW_EXCEPTION else ScreenshotProtection.CAPTURE
            val spec=ScreenshotSpec(displayId="7",secureContent=policy,scaleX="0.5",scaleY="0.5")
            val access=f.new("com.hewei.hukori.hook.ScreenshotPlatformAccess",f.loader)
            val target=f.call(access,"target",spec,caps)!!
            val token=f.call(target,"getToken")!!
            assertEquals(7L,f.get(token,"id"))
            val rect=ScreenshotRect(10,20,210,420)
            val result=f.call(adapter,"capture",target,rect,spec)!!
            val source=f.type("android.view.SurfaceControl")
            val args=source.getField("lastCapture").get(null) as Array<*>
            assertSame(token,args[0]);assertEquals(100,args[2]);assertEquals(200,args[3])
            assertEquals(true,args[6]);assertEquals(false,args[7]);assertEquals(3,args[8])
            val expectedCrop=if(version<28)listOf(1500,10,1900,210) else listOf(20,10,420,210)
            assertEquals(expectedCrop,listOf("left","top","right","bottom").map { f.get(args[1]!!,it) })
            val buffer=f.call(result,"getGraphicBuffer")!!
            val bitmap=f.call(f.companion(legacy),"decode",result)!!
            assertEquals(100,f.get(bitmap,"width"));assertEquals(200,f.get(bitmap,"height"))
            val bitmapClass=f.type("android.graphics.Bitmap")
            assertEquals(1,bitmapClass.getField("legacyWraps").getInt(null))
            assertEquals(true,f.get(bitmapClass.getField("hardware").get(null),"recycled"))
            f.call(result,"close");assertEquals(1,f.get(buffer,"destroyed"));f.call(target,"close")
            source.getField("failCapture").setBoolean(null,true)
            val failure=assertThrows(Throwable::class.java) { f.call(adapter,"capture",target,rect,spec) }
            assertEquals("submitted-capture-failure",failure.cause?.message ?: failure.message)
            assertEquals(2,source.getField("captures").getInt(null)) // No retry or layer-capture substitute.
            val levels=f.call(access,"levels") as List<*>
            assertTrue(levels.filterIsInstance<DialogWindowLevel>().any { it.type==2010 && it.available && it.layer==26 })
            assertThrows(IllegalStateException::class.java) { f.call(access,"token",99) }
        }
    }

    @Test fun oldAndPieCropsFollowTheirOwnFrameworkMappingInAllOrientations() {
        // Asymmetric, offset rectangles expose mirroring errors that full-screen crops hide.
        val oldCrops=listOf(listOf(10,20,210,420),listOf(660,10,1060,210),
            listOf(870,1500,1070,1900),listOf(20,1710,420,1910))
        val pieCrops=listOf(listOf(10,20,210,420),listOf(20,10,420,210),
            listOf(10,20,210,420),listOf(20,10,420,210))
        for(version in listOf(26,27,28))HukoriScreenshotPlatformFixture(version).use { f ->
            val adapter=f.call(f.companion(legacy),"prepare",f.loader)!!
            val spec=ScreenshotSpec(secureContent=if(version<28)ScreenshotProtection.THROW_EXCEPTION else ScreenshotProtection.CAPTURE)
            val source=f.type("android.view.SurfaceControl")
            for(rotation in 0..3) {
                val wide=rotation%2!=0
                val target=f.target(f.new("android.os.Binder",7L),rotation=rotation,
                    sourceWidth=if(wide)1920 else 1080,sourceHeight=if(wide)1080 else 1920)
                val result=f.call(adapter,"capture",target,ScreenshotRect(10,20,210,420),spec)!!
                val args=source.getField("lastCapture").get(null) as Array<*>
                assertEquals(listOf(0,3,2,1)[rotation],args[8])
                assertEquals("version=$version rotation=$rotation",(if(version<28)oldCrops else pieCrops)[rotation],
                    listOf("left","top","right","bottom").map { f.get(args[1]!!,it) })
                assertEquals(200,args[2]);assertEquals(400,args[3])
                f.call(result,"close");f.call(target,"close")
            }
        }
    }

    @Test fun oldPoliciesRejectOnlyUnrepresentableChoicesBeforeCallingCapture() {
        for(version in listOf(26,27,28,29))HukoriScreenshotPlatformFixture(version).use { f ->
            val adapter=f.call(f.companion(legacy),"prepare",f.loader)!!
            val caps=f.call(adapter,"getCapabilities") as ScreenshotCapabilities
            assertEquals(version>=28,ScreenshotFeature.SECURE_CAPTURE in caps.features)
            assertEquals(version<28,ScreenshotFeature.SECURE_THROW in caps.features)
            assertFalse(ScreenshotFeature.EXCLUDE_LAYERS in caps.features)
            if(version<29)for(policy in listOf(ScreenshotProtection.DEFAULT,ScreenshotProtection.REDACT)) {
                val rejection=assertThrows(IllegalArgumentException::class.java) { caps.validate(ScreenshotSpec(secureContent=policy)) }
                assertEquals(caps.unsupportedSecurePolicies[policy],rejection.message)
            }
            val policy=if(version<28)ScreenshotProtection.THROW_EXCEPTION else ScreenshotProtection.CAPTURE
            caps.validate(ScreenshotSpec(secureContent=policy))
            if(version>=29)caps.validate(ScreenshotSpec(secureContent=ScreenshotProtection.REDACT))
            assertThrows(IllegalArgumentException::class.java) {
                f.call(adapter,"capture",f.target(f.new("android.os.Binder",7L)),ScreenshotRect(0,0,10,10),
                    ScreenshotSpec(secureContent=policy,excludeLayers=setOf(ScreenshotLayer.STATUS_BAR)))
            }
            assertEquals(0,f.type("android.view.SurfaceControl").getField("captures").getInt(null))
        }
    }

    @Test fun readbackSelectsTheActualBitmapMethodAndRecyclesOnFailure() {
        for(version in listOf(26,28,29))HukoriScreenshotPlatformFixture(version).use { f ->
            val companion=f.companion(legacy)
            val buffer=f.new("android.graphics.GraphicBuffer",100,200)
            val target=f.target(buffer=buffer,width=100,height=200)
            f.call(companion,"decode",target)
            val bitmap=f.type("android.graphics.Bitmap")
            assertEquals(1,bitmap.getField(if(version<29)"legacyWraps" else "modernWraps").getInt(null))
            f.set(buffer,"usage",16384)
            assertThrows(IllegalStateException::class.java) { f.call(companion,"decode",target) }
            f.set(buffer,"usage",0);f.set(buffer,"width",101)
            assertThrows(IllegalStateException::class.java) { f.call(companion,"decode",target) }
            f.set(buffer,"width",100);bitmap.getField("failCopy").setBoolean(null,true)
            assertThrows(Throwable::class.java) { f.call(companion,"decode",target) }
            assertEquals(true,f.get(bitmap.getField("hardware").get(null),"recycled"))
            f.call(target,"close");assertEquals(1,f.get(buffer,"destroyed"))
        }
    }

    @Test fun sharedDialogCreationMetadataKeepsEachKindAndWindowType() {
        // O r34 (Pixel 2 branch) has the same window metadata as O MR1 / P.
        for(version in listOf(26,27,28))HukoriScreenshotPlatformFixture(version, creationMetadata=true).use { f ->
            val access=f.singleton(windows)
            assertEquals(true,f.call(access,"getDialogSurfaceAvailable"))
            for((index,kind) in DialogKind.entries.withIndex()) {
                val style=DialogStyle(windowType=listOf(2002,2003,2008,2010,2038)[index],capture=DialogCapture.SURFACE)
                val spec=DialogCapabilities.default(kind).copy(style=style)
                val parsed=DialogCapabilities.parse(ScriptNode(provider=DialogCapabilities.provider(kind),configuration=DialogCapabilities.config(spec)))
                assertEquals(kind,parsed.kind);assertEquals(style,parsed.style)
                val host=f.new("android.content.Context")
                val params=f.new("android.view.WindowManager\$LayoutParams")
                f.set(params,"type",style.windowType);f.set(params,"privateFlags",64)
                assertEquals(false,f.call(access,"prepareDialog",host,params)) // No modern root/callback required.
                assertEquals(style.windowType,f.get(params,"type"));assertEquals(0x00100040,f.get(params,"privateFlags"))
                val replacement=f.new("android.view.WindowManager\$LayoutParams")
                f.set(replacement,"privateFlags",f.get(params,"privateFlags"))
                val view=f.new("android.view.View");f.set(view,"params",replacement)
                assertEquals(true,f.call(access,"hasCreationExclusion",view))
            }
            f.call(access,"requireScreenshotWindow",0,false)
            assertThrows(IllegalStateException::class.java) { f.call(access,"requireScreenshotWindow",1,false) }
            assertThrows(IllegalStateException::class.java) { f.call(access,"requireScreenshotWindow",0,true) }
            val noPermission=f.new("android.content.Context");f.set(noPermission,"permission",-1)
            assertThrows(IllegalStateException::class.java) { f.call(access,"prepareDialog",noPermission,f.new("android.view.WindowManager\$LayoutParams")) }
        }
    }

    @Test fun missingOrPartialWindowContractsAreNotAcceptedByVersionOrFlagName() {
        for(f in listOf(HukoriScreenshotPlatformFixture(26),HukoriScreenshotPlatformFixture(28,nativeMetadata=false)))f.use {
            val access=f.singleton(windows)
            assertEquals(false,f.call(access,"getDialogSurfaceAvailable"))
            assertThrows(IllegalStateException::class.java) { f.call(access,"requireScreenshotWindow",0,false) }
            // The ordinary backend is still prepared despite the missing window exclusion path.
            assertNotNull(f.call(f.companion(legacy),"prepare",f.loader))
        }
        HukoriScreenshotPlatformFixture(29,creationMetadata=false).use { f ->
            val access=f.singleton(windows)
            f.call(access,"requireScreenshotWindow",7,true)
            val params=f.new("android.view.WindowManager\$LayoutParams")
            assertEquals(true,f.call(access,"prepareDialog",f.new("android.content.Context"),params))
            assertEquals(0,f.get(params,"privateFlags"))
            val view=f.new("android.view.View")
            val surface=f.call(access,"surface",view)!!
            val transaction=f.new("android.view.SurfaceControl\$Transaction")
            f.call(access,"skipScreenshot",transaction,surface)
            assertEquals(1,f.get(transaction,"skips"));assertEquals(0,f.get(transaction,"applications"));assertEquals(0,f.get(transaction,"closes"))
        }
    }

    @Test fun handlesCopyWithoutTransferAndKeepFailedReleasesOwned() {
        for(version in listOf(28,29))HukoriScreenshotPlatformFixture(version).use { f ->
            val access=f.singleton(handles);val source=f.new("android.view.SurfaceControl")
            val original=f.call(source,"nativeId")
            val copy=f.call(access,"copy",source)!!
            assertEquals(original,f.call(source,"nativeId"));assertEquals(0,f.type("android.view.SurfaceControl").getField("transfers").getInt(null))
            assertEquals(original,f.call(copy,"nativeId"))
            assertEquals(if(version>=29)1 else 0,f.type("android.view.SurfaceControl").getField("copies").getInt(null))
            assertEquals(if(version>=29)0 else 1,f.type("android.os.Parcel").getField("obtained").getInt(null))
            assertEquals(0,f.type("android.os.Parcel").getField("outstanding").getInt(null))
            val buffer=f.new("android.graphics.GraphicBuffer",10,20)
            val target=f.target(root=copy,buffer=buffer,width=10,height=20)
            val bundle=f.call(target,"bundle")!!
            assertSame(copy,f.call(bundle,"getParcelable","root"))
            f.set(copy,"failRelease",true)
            assertThrows(Throwable::class.java) { f.call(target,"close") }
            assertEquals(1,f.get(buffer,"destroyed")) // Failure of one handle does not skip other cleanup.
            f.set(copy,"failRelease",false);f.call(target,"close");f.call(target,"close")
            assertEquals(2,f.get(copy,"releases"));assertEquals(1,f.get(buffer,"destroyed"))
            assertEquals(original,f.call(source,"nativeId"));assertEquals(0,f.get(source,"releases"))
        }
        HukoriScreenshotPlatformFixture(26).use { f ->
            assertThrows(IllegalStateException::class.java) { f.call(f.singleton(handles),"requireCopyContract") }
            f.call(f.target(),"bundle") // No handle prerequisite for plain capture.
        }
    }

    @Test fun surfaceCompletionWaitsForCommitAndCloseWithOneDelivery() {
        for(version in listOf(28,31))HukoriScreenshotPlatformFixture(version).use { f ->
            val api=f.singleton(commits);val ui=f.new("android.os.Handler")
            val results=ArrayList<Result<Unit>>()
            val completion:(Result<Unit>)->Unit={results.add(it)}
            val tx=f.call(api,"create")!!
            val surface=f.new("android.view.SurfaceControl")
            f.call(api,"hide",tx,surface);f.call(api,"show",tx,surface)
            assertEquals(1,f.get(tx,"hides"));assertEquals(1,f.get(tx,"shows"))
            assertSame(surface,f.get(tx,"hiddenSurface"));assertSame(surface,f.get(tx,"shownSurface"))
            assertEquals(0,f.get(tx,"applications"));assertEquals(0,f.get(tx,"closes"))
            f.set(tx,"onClose",Runnable { f.call(ui,"drain");assertTrue(results.isEmpty()) })
            f.call(api,"apply",tx,Executor(Runnable::run),ui,completion)
            assertTrue(results.isEmpty());assertEquals(1,f.get(tx,"closes"))
            if(version>=31) { f.call(ui,"drain");assertTrue(results.isEmpty());f.call(tx,"commit");f.call(tx,"commit") }
            else assertEquals(true,f.get(tx,"sync"))
            f.call(ui,"drain");assertEquals(1,results.size);assertTrue(results.single().isSuccess)
            if(version>=31) {
                results.clear();val early=f.call(api,"create")!!;f.set(early,"earlyCommit",true)
                f.set(early,"onClose",Runnable { f.call(ui,"drain");assertTrue(results.isEmpty()) })
                f.call(api,"apply",early,Executor(Runnable::run),ui,completion)
                f.call(ui,"drain");assertEquals(1,results.size);assertTrue(results.single().isSuccess)
            }
        }
    }

    @Test fun surfaceApplyAndExecutorFailuresCloseOnceAndNeverReportSuccess() {
        HukoriScreenshotPlatformFixture(28).use { f ->
            val api=f.singleton(commits);val ui=f.new("android.os.Handler")
            for(rejected in listOf(false,true)) {
                val tx=f.call(api,"create")!!;f.set(tx,"failApply",!rejected)
                val results=ArrayList<Result<Unit>>();val completion:(Result<Unit>)->Unit={results.add(it)}
                val executor=if(rejected)Executor { throw RejectedExecutionException("not-entered") } else Executor(Runnable::run)
                f.call(api,"apply",tx,executor,ui,completion);f.call(ui,"drain")
                assertEquals(1,f.get(tx,"closes"));assertEquals(if(rejected)0 else 1,f.get(tx,"applications"))
                assertEquals(1,results.size);assertTrue(results.single().isFailure)
            }
            val tx=f.call(api,"create")!!;f.set(tx,"failClose",true)
            val results=ArrayList<Result<Unit>>();val completion:(Result<Unit>)->Unit={results.add(it)}
            f.call(api,"apply",tx,Executor(Runnable::run),ui,completion);f.call(ui,"drain")
            assertEquals(1,f.get(tx,"closes"));assertTrue(results.single().isFailure)
            assertEquals(true,f.call(api,"getHasUnreleased"))
            var retired=0
            val whenRetired:()->Unit={retired++}
            f.call(api,"whenReleased",whenRetired)
            assertEquals(0,retired)
            assertThrows(Throwable::class.java) { f.call(api,"retryFailedCloses") }
            assertEquals(0,retired)
            assertThrows(IllegalStateException::class.java) { f.call(api,"create") }
            f.set(tx,"failClose",false);f.call(api,"retryFailedCloses")
            assertEquals(false,f.call(api,"getHasUnreleased"));assertEquals(1,retired)
            f.call(api,"retryFailedCloses");assertEquals(3,f.get(tx,"closes"));assertEquals(1,retired)
            val next=f.call(api,"create")!!
            results.clear()
            f.call(api,"apply",next,Executor { it.run();throw RejectedExecutionException("after-entry") },ui,completion)
            f.call(ui,"drain");assertEquals(1,f.get(next,"closes"));assertTrue(results.single().isSuccess)
        }
    }

    @Test fun legacyWindowBarrierDoesNotTouchGlobalTransactionsOrModernRoots() {
        HukoriScreenshotPlatformFixture(27).use { f ->
            val windows=f.singleton(windows);val view=f.new("android.view.View")
            f.call(windows,"prepareScreenshotWindow",f.new("android.content.Context"),f.get(view,"params"))
            val barrier=f.singleton("com.hewei.hukori.screenshot.SurfaceCommitBarrier")
            val ui=f.new("android.os.Handler");val results=ArrayList<Result<Unit>>()
            val completion:(Result<Unit>)->Unit={results.add(it)}
            f.call(barrier,"hide",listOf(view),Executor { error("Excluded windows need no transaction") },ui,completion)
            assertTrue(results.isEmpty());f.call(ui,"drain");assertTrue(results.single().isSuccess)
        }
    }
}
