package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;

/** Historical 0.9.4 walkthrough; its selectors and preference restoration are obsolete. */
public final class UiReviewInstrumentation {
    public void review(Instrumentation runner) {
        Bundle result = new Bundle();
        result.putString("stream", "HUKORI_UI_REVIEW retired: use miuixMigrationCheck, uiCompletionPart or editorUiCheck in the isolated com.hewei.hukori.miuix.editorcheck package. No UI or preferences were changed.");
        runner.finish(Activity.RESULT_CANCELED, result);
    }
}
