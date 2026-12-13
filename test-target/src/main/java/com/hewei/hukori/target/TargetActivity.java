package com.hewei.hukori.target;
import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
public class TargetActivity extends Activity {
    private int calls;
    public int calculate(int value) { String marker = "hukori.dexkit.sample.v1"; android.util.Log.d("HukoriTarget", marker); calls++; return value + 1; }
    @Override public void onCreate(Bundle state) { super.onCreate(state); Button b = new Button(this); b.setText("调用测试方法"); b.setOnClickListener(v -> b.setText("返回 " + calculate(41) + " · 调用次数 " + calls)); setContentView(b); }
}
