package crow.system;

import android.content.Intent;
import crow.runtime.UiScope;
import crow.ui.node.CrowActivity;

/**
 * Minimal [CrowActivity] subclass for Robolectric unit tests in `crow-system` (which intentionally
 * does not apply `crow-compiler`), allowing tests to exercise the real `AndroidAppHost` permission
 * request/result bridge without adding compiler plugin configuration to `crow-system`.
 */
public class TestCrowActivity extends CrowActivity {
    public RuntimeException throwOnStartActivity;
    public java.util.function.Consumer<Intent> startActivityHook;

    @Override
    protected void Content(UiScope scope) {
        // Empty root UI for process-level permission tests.
    }

    @Override
    public void startActivity(Intent intent) {
        if (startActivityHook != null) {
            startActivityHook.accept(intent);
            return;
        }
        if (throwOnStartActivity != null) {
            throw throwOnStartActivity;
        }
        super.startActivity(intent);
    }
}
