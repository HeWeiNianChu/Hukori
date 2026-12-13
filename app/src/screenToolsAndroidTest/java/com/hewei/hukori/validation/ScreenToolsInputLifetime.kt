package com.hewei.hukori.validation

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ui.design.HukoriAppTheme
import com.hewei.hukori.ui.design.HukoriTextField
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import org.json.JSONObject

/** Synthetic shared controls in the owned Activity, never an actual privileged/system window. */
internal object ScreenToolsInputLifetime {
    fun run(f: ScreenToolsDeviceChecks.ConfigurationFixture) {
        f.startActivity(1f)
        for (host in listOf("ACTIVITY", "WRAPPED_ACTIVITY", "APPLICATION")) {
            for (overload in listOf("String", "TextFieldValue")) {
                checkCase(f, host, overload)
            }
        }
    }

    private fun checkCase(f: ScreenToolsDeviceChecks.ConfigurationFixture, host: String, overload: String) {
        f.case = "input-lifetime-$host-$overload"
        val activity = requireNotNull(f.activity)
        val context: Context = when (host) {
            "ACTIVITY" -> activity
            "WRAPPED_ACTIVITY" -> ContextWrapper(ContextWrapper(activity))
            else -> f.app
        }
        var text by mutableStateOf("123")
        var value by mutableStateOf(TextFieldValue("123"))
        var active by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        var present by mutableStateOf(true)
        var accepted = 0
        val first = FocusRequester()
        val second = FocusRequester()
        val row = JSONObject().put("case", f.case).put("host", host).put("overload", overload)
        f.ui {
            check(!activity.isChangingConfigurations)
            activity.setContent {
                HukoriAppTheme {
                    CompositionLocalProvider(LocalContext provides context, LocalHukoriContentActive provides active) {
                        Column(Modifier.fillMaxSize().padding(12.dp)) {
                            if (present) {
                                val modifier = Modifier.fillMaxWidth().focusRequester(first)
                                    .testTag("reference_input_lifetime")
                                if (overload == "String") {
                                    HukoriTextField(text, { accepted++; text = it }, modifier,
                                        label = "共享输入", enabled = enabled)
                                } else {
                                    HukoriTextField(value, { accepted++; value = it }, modifier,
                                        label = "共享输入", enabled = enabled)
                                }
                            }
                            HukoriTextField("other", {}, Modifier.fillMaxWidth().focusRequester(second), label = "焦点目标")
                        }
                    }
                }
            }
        }
        var failure: Throwable? = null
        try {
            f.frames()
            f.checkVisible()
            fun currentText() = if (overload == "String") text else value.text
            f.ui {
                first.requestFocus()
                check(f.field("lifetime").node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("abcd")))
                check(currentText() == "abcd" && accepted > 0)
            }
            f.frames()
            if (overload == "TextFieldValue") {
                f.ui { check(f.field("lifetime").node.config[SemanticsActions.SetSelection].action!!.invoke(1, 3, false)) }
                f.frames()
                f.ui { check(value.selection == TextRange(1, 3)); second.requestFocus() }
                f.frames()
                f.ui {
                    check(value.selection == TextRange(3)) { "Ordinary blur was incorrectly frozen" }
                    row.put("blurSelectionStart", value.selection.start).put("blurSelectionEnd", value.selection.end)
                }
            }
            lateinit var stale: (AnnotatedString) -> Boolean
            f.ui {
                stale = f.field("lifetime").node.config[SemanticsActions.SetText].action!!
                row.put("acceptedBeforeInactive", accepted)
                active = false
            }
            f.frames()
            f.ui {
                stale(AnnotatedString("must-not-write-inactive"))
                row.put("acceptedAfterInactive", accepted)
                check(accepted == row.getInt("acceptedBeforeInactive") && currentText() == "abcd")
                active = true
                enabled = false
            }
            f.frames()
            f.ui {
                stale(AnnotatedString("must-not-write-disabled"))
                row.put("acceptedAfterDisabled", accepted)
                check(accepted == row.getInt("acceptedBeforeInactive") && currentText() == "abcd")
                enabled = true
            }
            f.frames()
            f.ui {
                check(f.field("lifetime").node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("live")))
                check(currentText() == "live" && accepted > row.getInt("acceptedBeforeInactive"))
                stale = f.field("lifetime").node.config[SemanticsActions.SetText].action!!
                present = false
            }
            f.frames()
            f.ui {
                val before = accepted
                stale(AnnotatedString("must-not-write-disposed"))
                check(accepted == before && currentText() == "live")
                row.put("acceptedBeforeDisposedCallback", before).put("acceptedAfterDisposedCallback", accepted)
                    .put("finalText", currentText()).put("normalEditingPassed", true)
                    .put("inactiveCallbackRejected", true).put("disabledCallbackRejected", true)
                    .put("disposedCallbackRejected", true)
            }
            f.capture("retired")
            f.record(row)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            // Drops all local state and captured semantic actions; the fixture owns final Activity disposal.
            try {
                f.ui { f.render() }
                f.frames()
            } catch (cleanup: Throwable) {
                val original = failure
                if (original == null) throw cleanup else original.addSuppressed(cleanup)
            }
        }
    }
}
