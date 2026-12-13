/*
 * Copyright 2020 The Android Open Source Project
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.material.timepicker;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStub;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.accessibility.AccessibilityEventCompat;
import com.google.android.material.R;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.resources.MaterialAttributes;
import com.google.android.material.shape.MaterialShapeDrawable;

/** The pinned Material clock and keyboard presenters, without an Activity or Fragment. */
public final class HukoriTimePickerContent implements AutoCloseable {
  public interface Listener { void selected(int hour, int minute); void cancelled(); }
  private final Context context;
  private final ViewGroup root;
  private final TimeModel time;
  private final TimePickerView clockView;
  private final ViewStub inputStub;
  private final MaterialButton mode;
  private final int clockIcon;
  private final int keyboardIcon;
  private Listener listener;
  private TimePickerClockPresenter clock;
  private TimePickerTextInputPresenter keyboard;
  private TimePickerPresenter active;
  private boolean textMode;
  private boolean closed;

  public HukoriTimePickerContent(Context owner, CharSequence title, int hour, int minute, Listener listener) {
    TypedValue theme = MaterialAttributes.resolve(owner, R.attr.materialTimePickerTheme);
    context = new ContextThemeWrapper(owner, theme == null ? 0 : theme.resourceId);
    this.listener = listener;
    time = new TimeModel(TimeFormat.CLOCK_24H);
    time.setHourOfDay(hour); time.setMinute(minute);
    MaterialShapeDrawable background = new MaterialShapeDrawable(context, null,
        R.attr.materialTimePickerStyle, R.style.Widget_MaterialComponents_TimePicker);
    TypedArray a = context.obtainStyledAttributes(null, R.styleable.MaterialTimePicker,
        R.attr.materialTimePickerStyle, R.style.Widget_MaterialComponents_TimePicker);
    try {
      clockIcon = a.getResourceId(R.styleable.MaterialTimePicker_clockIcon, 0);
      keyboardIcon = a.getResourceId(R.styleable.MaterialTimePicker_keyboardIcon, 0);
      background.setFillColor(ColorStateList.valueOf(a.getColor(R.styleable.MaterialTimePicker_backgroundTint, 0)));
    } finally { a.recycle(); }
    background.initializeElevationOverlay(context);
    root = (ViewGroup) LayoutInflater.from(context).inflate(R.layout.material_timepicker_dialog, null, false);
    root.setBackground(background);
    clockView = root.findViewById(R.id.material_timepicker_view);
    inputStub = root.findViewById(R.id.material_textinput_timepicker);
    mode = root.findViewById(R.id.material_timepicker_mode_button);
    ((TextView) root.findViewById(R.id.header_title)).setText(title);
    clockView.setOnDoubleTapListener(() -> {
      if (!closed) { textMode = true; showMode(); keyboard.resetChecked(); }
    });
    mode.setOnClickListener(v -> { if (!closed) { textMode = !textMode; showMode(); } });
    root.findViewById(R.id.material_timepicker_ok_button).setOnClickListener(v -> {
      if (!closed && this.listener != null) this.listener.selected(time.hour, time.minute);
    });
    root.findViewById(R.id.material_timepicker_cancel_button).setOnClickListener(v -> {
      if (!closed && this.listener != null) this.listener.cancelled();
    });
    showMode();
  }
  public View getView() { return root; }
  private void showMode() {
    if (active != null) active.hide();
    if (textMode) {
      if (keyboard == null) keyboard = new TimePickerTextInputPresenter((LinearLayout) inputStub.inflate(), time);
      keyboard.clearCheck(); active = keyboard;
    } else {
      if (clock == null) clock = new TimePickerClockPresenter(clockView, time);
      active = clock;
    }
    active.show(); active.invalidate();
    mode.setIconResource(textMode ? clockIcon : keyboardIcon);
    mode.setContentDescription(context.getString(textMode ? R.string.material_timepicker_clock_mode_description : R.string.material_timepicker_text_input_mode_description));
    mode.sendAccessibilityEvent(AccessibilityEventCompat.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION);
  }
  @Override public void close() {
    if (closed) return;
    closed = true; listener = null;
    if (active != null) active.hide();
    root.clearFocus();
    clockView.setOnDoubleTapListener(null);
    mode.setOnClickListener(null);
    root.findViewById(R.id.material_timepicker_ok_button).setOnClickListener(null);
    root.findViewById(R.id.material_timepicker_cancel_button).setOnClickListener(null);
    active = null; keyboard = null; clock = null;
  }
}
