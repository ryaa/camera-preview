package com.ahm.capacitor.camera.preview;

import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A bare activity for the instrumented tests: one empty {@link FrameLayout} that takes the place of
 * the WebView's parent. No Capacitor bridge, no WebView, no AppCompat.
 *
 * <p>A test that is about touches and stacking order can ask for a "page": a view that fills the
 * parent the way the WebView does, handles every touch it is given, as the WebView does, and
 * records what it was given.
 */
public class SessionHostActivity extends Activity {

    private FrameLayout root;

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Where the system hands BACK to a callback instead of to onBackPressed().
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () ->
                backPresses++
            );
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.DKGRAY);
        setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    FrameLayout root() {
        return root;
    }

    /** The masked actions of the touch events the page was given, in order. */
    final List<Integer> pageTouches = Collections.synchronizedList(new ArrayList<Integer>());
    /** How often the page was clicked. */
    volatile int pageClicks;
    /** How often BACK reached the activity. */
    volatile int backPresses;
    private View page;

    /** @return the stand-in for the WebView, or null when the test did not ask for one */
    View page() {
        return page;
    }

    /** Main thread. Adds the stand-in for the WebView as the only child of the parent so far. */
    View addPage() {
        page = new View(this);
        page.setBackgroundColor(Color.TRANSPARENT);
        page.setOnTouchListener((view, event) -> {
            pageTouches.add(event.getActionMasked());
            // Not consumed here: the click below is what a page's own handling stands for.
            return false;
        });
        page.setOnClickListener((view) -> pageClicks++);
        root.addView(page, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return page;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Counted, not acted on: the test goes on in this activity.
        backPresses++;
    }
}
