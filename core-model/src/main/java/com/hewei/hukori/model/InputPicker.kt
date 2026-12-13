package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class InputPickMode { POINT, NODE, REGION, SWIPE }
@Serializable data class InputPickRequest(val mode:InputPickMode,val displayId:Int=0,val userId:Int=-1)
@Serializable data class InputPickReply(val cancelled:Boolean=false,val error:String="",val values:Map<String,JsonElement> = emptyMap())

/** Only stable selectors enter saved configuration; runtime node handles remain ephemeral. */
object InputPicker {
    fun candidates(snapshot:ScreenSnapshot,point:InputPoint):List<ScreenNode>{
        val layers=snapshot.windows.associate{it.id to it.layer}
        return snapshot.nodes.filter {n->n.visible && n.enabled && n.source!="EVENT_TEXT" && n.boundsInScreen?.let {b->point.x>=b.left&&point.x<b.right&&point.y>=b.top&&point.y<b.bottom}==true}
            .sortedWith(compareByDescending<ScreenNode>{layers[it.windowId] ?: 0}.thenByDescending{it.depth}.thenBy{it.order})
    }
    fun selection(request:InputPickRequest,snapshot:ScreenSnapshot,points:List<InputPoint>,node:ScreenNode?=null):InputPickReply {
        require(points.isNotEmpty());require(snapshot.displayId==request.displayId)
        val values=linkedMapOf<String,JsonElement>("displayId" to JsonPrimitive(request.displayId))
        fun put(key:String,value:Any)=run{values[key]=JsonPrimitive(value.toString())}
        when(request.mode){
            InputPickMode.POINT->{put("target","POINT");put("space","PIXEL");put("x",points.first().x);put("y",points.first().y)}
            InputPickMode.SWIPE->{require(points.size>=2);put("target","POINT");put("space","PIXEL");put("pathMode","POINTS");put("points","")
                put("startX",points.first().x);put("startY",points.first().y);put("endX",points.last().x);put("endY",points.last().y)}
            InputPickMode.REGION->{require(points.size>=2);val a=points.first();val b=points.last()
                require(a.x!=b.x&&a.y!=b.y){"请选择有面积的区域"}
                put("region",listOf(minOf(a.x,b.x).toInt(),minOf(a.y,b.y).toInt(),maxOf(a.x,b.x).toInt(),maxOf(a.y,b.y).toInt()).joinToString(","))}
            InputPickMode.NODE->{val n=requireNotNull(node){"此处没有可读取的控件"};require(n in snapshot.nodes)
                put("target","NODE");put("packages",n.packageName);put("viewId",n.viewId.orEmpty());put("className",n.className.orEmpty())
                put("matchText",if(n.viewId.isNullOrBlank())n.text.orEmpty()else "");put("matchTextMode","EXACT")
                put("description",if(n.viewId.isNullOrBlank())n.contentDescription.orEmpty()else "");put("descriptionMode","EXACT")
                put("matchTextCombination","ANY");put("descriptionCombination","ANY");put("nodeIndex",1);put("space","NODE_PERCENT");put("x",50);put("y",50)
                put("region",if(n.viewId.isNullOrBlank()&&n.text.isNullOrBlank()&&n.contentDescription.isNullOrBlank())n.boundsInScreen?.let{"${it.left},${it.top},${it.right},${it.bottom}"}.orEmpty()else "")
                put("targetRef","")
                val spec=InputActions.parse(InputActions.CLICK,values).target
                val index=InputTargetSelector(spec).candidates(snapshot).indexOfFirst{it.key==n.key}
                require(index>=0){"无法生成稳定的控件选择器"};put("nodeIndex",index+1)
            }
        }
        return InputPickReply(values=values)
    }
}
