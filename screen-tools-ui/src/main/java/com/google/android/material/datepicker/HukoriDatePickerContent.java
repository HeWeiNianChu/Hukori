/*
 * Copyright 2019 The Android Open Source Project
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.material.datepicker;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.drawable.StateListDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.core.view.ViewCompat;
import com.google.android.material.R;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.internal.CheckableImageButton;
import com.google.android.material.internal.ManufacturerUtils;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.textfield.TextInputLayout;
import java.text.SimpleDateFormat;

/** Material 1.13.0's calendar/year/text modes, owned by a Hukori window, without Fragment. */
public final class HukoriDatePickerContent implements AutoCloseable {
  public interface Listener { void selected(long utcDate); void cancelled(); }
  private final Context context;
  private final SingleDateSelector selector = new SingleDateSelector();
  private final CalendarConstraints constraints;
  private final ViewGroup root;
  private final ViewGroup frame;
  private final TextView header;
  private final Button confirm;
  private final CheckableImageButton toggle;
  private final int theme;
  private final boolean fullscreen;
  private Listener listener;
  private HukoriCalendarController<Long> calendar;
  private boolean closed;
  private boolean textMode;
  private EditText input;
  private DateFormatTextWatcher watcher;
  private View validationView;
  private Runnable validation;
  private Runnable showKeyboard;
  private int inputGeneration;

  public HukoriDatePickerContent(Context owner, CharSequence title, long selected, Listener listener) {
    theme = selector.getDefaultThemeResId(owner);
    context = new ContextThemeWrapper(owner, theme);
    this.listener = listener;
    selector.setSelection(selected);
    constraints = new CalendarConstraints.Builder().setOpenAt(selected).build();
    fullscreen = MaterialDatePicker.isFullscreen(context);
    root = (ViewGroup) LayoutInflater.from(context).inflate(
        fullscreen ? R.layout.mtrl_picker_fullscreen : R.layout.mtrl_picker_dialog, null, false);
    frame = root.findViewById(R.id.mtrl_calendar_frame);
    View pane = fullscreen ? frame : root.findViewById(R.id.mtrl_calendar_main_pane);
    Resources r = context.getResources();
    int days = Month.current().daysInWeek;
    int width = 2 * r.getDimensionPixelOffset(R.dimen.mtrl_calendar_content_padding)
        + days * r.getDimensionPixelSize(R.dimen.mtrl_calendar_day_width)
        + (days - 1) * r.getDimensionPixelOffset(R.dimen.mtrl_calendar_month_horizontal_padding);
    pane.setLayoutParams(new LinearLayout.LayoutParams(width,
        fullscreen ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT));
    MaterialShapeDrawable background = new MaterialShapeDrawable(context, null,
        R.attr.materialCalendarStyle, R.style.Widget_MaterialComponents_MaterialCalendar);
    TypedArray a = context.obtainStyledAttributes(null, R.styleable.MaterialCalendar,
        R.attr.materialCalendarStyle, R.style.Widget_MaterialComponents_MaterialCalendar);
    try { background.setFillColor(ColorStateList.valueOf(a.getColor(R.styleable.MaterialCalendar_backgroundTint, 0))); }
    finally { a.recycle(); }
    background.initializeElevationOverlay(context);
    root.setBackground(background);
    header = root.findViewById(R.id.mtrl_picker_header_selection_text);
    header.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    ((TextView) root.findViewById(R.id.mtrl_picker_title_text)).setText(title);
    confirm = root.findViewById(R.id.confirm_button);
    confirm.setOnClickListener(v -> {
      Long result = selector.getSelection();
      if (!closed && result != null && listener != null) this.listener.selected(result);
    });
    root.findViewById(R.id.cancel_button).setOnClickListener(v -> {
      if (!closed && this.listener != null) this.listener.cancelled();
    });
    toggle = root.findViewById(R.id.mtrl_picker_header_toggle);
    StateListDrawable icons = new StateListDrawable();
    icons.addState(new int[] {android.R.attr.state_checked}, AppCompatResources.getDrawable(context, R.drawable.material_ic_calendar_black_24dp));
    icons.addState(new int[] {}, AppCompatResources.getDrawable(context, R.drawable.material_ic_edit_black_24dp));
    toggle.setImageDrawable(icons);
    ViewCompat.setAccessibilityDelegate(toggle, null);
    toggle.setOnClickListener(v -> { if (!closed) { textMode = !textMode; showMode(); } });
    showMode();
  }
  public View getView() { return root; }
  public boolean isFullscreen() { return fullscreen; }
  private void header() {
    if (closed) return;
    header.setText(selector.getSelectionDisplayString(context));
    header.setContentDescription(selector.getSelectionContentDescription(context));
    confirm.setEnabled(selector.isSelectionComplete());
  }
  private void showMode() {
    clearMode();
    toggle.setChecked(textMode);
    toggle.setContentDescription(context.getString(textMode ? R.string.mtrl_picker_toggle_to_calendar_input_mode : R.string.mtrl_picker_toggle_to_text_input_mode));
    if (textMode) showInput();
    else {
      calendar = new HukoriCalendarController<>(context, selector, constraints, theme);
      calendar.addOnSelectionChangedListener(new OnSelectionChangedListener<Long>() {
        @Override public void onSelectionChanged(Long selected) { header(); }
      });
      frame.addView(calendar.createView(frame));
    }
    header();
  }
  private void showInput() {
    final int generation = inputGeneration;
    View view = LayoutInflater.from(context).inflate(R.layout.mtrl_picker_text_input_date, frame, false);
    TextInputLayout layout = view.findViewById(R.id.mtrl_picker_text_input_date);
    input = layout.getEditText();
    final EditText field = input;
    Integer hint = MaterialColors.getColorOrNull(context, R.attr.colorOnSurfaceVariant);
    if (hint != null) field.setHintTextColor(hint);
    if (ManufacturerUtils.isDateInputKeyboardMissingSeparatorCharacters()) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    SimpleDateFormat format = UtcDates.getDefaultTextInputFormat();
    String pattern = UtcDates.getDefaultTextInputHint(context.getResources(), format);
    layout.setPlaceholderText(pattern);
    Long selected = selector.getSelection();
    if (selected != null) field.setText(format.format(selected));
    watcher = new DateFormatTextWatcher(pattern, format, layout, constraints) {
      private boolean active() { return !closed && inputGeneration == generation; }
      @Override void onValidDate(Long day) {
        if (active()) { selector.setSelection(day); header(); }
      }
      @Override void onInvalidDate() { if (active()) confirm.setEnabled(false); }
      @Override public void runValidation(View target, Runnable work) {
        if (!active()) return;
        if (validationView != null && validation != null) validationView.removeCallbacks(validation);
        validationView = target;
        validation = work;
        target.post(work);
      }
    };
    field.addTextChangedListener(watcher);
    frame.addView(view);
    if (!DateSelector.isTouchExplorationEnabled(context)) {
      showKeyboard = () -> {
        if (!closed && generation == inputGeneration && field.isAttachedToWindow()) {
          field.requestFocus();
          InputMethodManager ime = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
          if (ime != null) ime.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
        }
      };
      field.post(showKeyboard);
    }
  }
  private void clearMode() {
    inputGeneration++;
    if (validationView != null && validation != null) validationView.removeCallbacks(validation);
    validationView = null; validation = null;
    if (input != null) {
      if (showKeyboard != null) input.removeCallbacks(showKeyboard);
      if (watcher != null) input.removeTextChangedListener(watcher);
      if (input.hasFocus() && input.getWindowToken() != null) {
        InputMethodManager ime = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(input.getWindowToken(), 0);
      }
      input.clearFocus();
    }
    input = null; watcher = null; showKeyboard = null;
    if (calendar != null) { calendar.close(); calendar = null; }
    frame.removeAllViews();
  }
  @Override public void close() {
    closed = true;
    listener = null;
    clearMode();
    toggle.setOnClickListener(null);
    confirm.setOnClickListener(null);
    root.findViewById(R.id.cancel_button).setOnClickListener(null);
  }
}
