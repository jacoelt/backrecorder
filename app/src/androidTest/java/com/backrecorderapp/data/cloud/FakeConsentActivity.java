package com.backrecorderapp.data.cloud;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Google's consent screen with a user who approves at once.
 *
 * <p>Java on purpose: it runs in the test APK's own process, which has no Kotlin standard library
 * because the build leaves out of that APK whatever the app's already carries.
 */
public class FakeConsentActivity extends Activity {

    static final String EXTRA_APPROVED = "approved";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_APPROVED, true));
        finish();
    }
}
