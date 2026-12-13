package com.hewei.hukori.target;

import android.app.*;
import android.os.*;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.*;
import java.util.*;

/** Short lived UI inspection driver for the already-open framework manager. No settings shortcuts. */
public final class UiDriver extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle arguments){super.onCreate(arguments);args=arguments;start();}
    private List<AccessibilityNodeInfo> nodes(AccessibilityNodeInfo root){List<AccessibilityNodeInfo> out=new ArrayList<>();if(root!=null){out.add(root);for(int i=0;i<root.getChildCount();i++)out.addAll(nodes(root.getChild(i)));}return out;}
    @Override public void onStart(){Bundle result=new Bundle();try{
        Thread.sleep(1500);
        List<AccessibilityNodeInfo> all=nodes(getUiAutomation().getRootInActiveWindow());String action=args.getString("action","dump"),text=args.getString("text","");
        if(!action.equals("dump")){
            AccessibilityNodeInfo target=null;
            for(AccessibilityNodeInfo n:all){if(action.equals("set")&&n.isEditable() || action.equals("click")&&(text.contentEquals(n.getText()==null?"":n.getText())||text.contentEquals(n.getContentDescription()==null?"":n.getContentDescription()))){target=n;break;}}
            if(target==null)throw new IllegalStateException("node missing: "+action+" "+text);
            if(action.equals("set")){Bundle value=new Bundle();value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text);if(!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,value))throw new IllegalStateException("set failed");}
            else{while(!target.isClickable()&&target.getParent()!=null)target=target.getParent();if(!target.performAction(AccessibilityNodeInfo.ACTION_CLICK))throw new IllegalStateException("click failed");}
            Thread.sleep(1500);all=nodes(getUiAutomation().getRootInActiveWindow());
        }
        JSONArray dump=new JSONArray();for(AccessibilityNodeInfo n:all){android.graphics.Rect rect=new android.graphics.Rect();n.getBoundsInScreen(rect);dump.put(new JSONObject().put("text",n.getText()).put("desc",n.getContentDescription()).put("editable",n.isEditable()).put("clickable",n.isClickable()).put("checked",n.isChecked()).put("bounds",rect.toShortString()));}
        result.putString("stream",dump.toString());finish(Activity.RESULT_OK,result);
    }catch(Throwable e){result.putString("error",android.util.Log.getStackTraceString(e));finish(Activity.RESULT_CANCELED,result);}}
}
