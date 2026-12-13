package com.hewei.hukori.validation;

import android.inputmethodservice.InputMethodService;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

/** Test-only docked IME: supplies real window insets without reading or sending input. */
public final class HukoriLayoutIme extends InputMethodService {
    @Override public boolean onEvaluateFullscreenMode() { return false; }
    @Override public View onCreateInputView() {
        TextView panel = new TextView(this);
        panel.setText("应弦布局测试键盘");
        panel.setTextSize(18);
        panel.setGravity(Gravity.CENTER);
        panel.setTextColor(0xff202020);
        panel.setBackgroundColor(0xffdddddd);
        panel.setHeight(Math.round(240 * getResources().getDisplayMetrics().density));
        return panel;
    }
}
