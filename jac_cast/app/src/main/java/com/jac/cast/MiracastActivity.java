package com.jac.cast;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Fullscreen no-title-bar punch-through surface for native Realtek Miracast (TvServer VO plane).
 * Displays a small top-center loading indicator while connecting, which auto-hides once the
 * Miracast video stream starts.
 */
public class MiracastActivity extends Activity {
    private static final String TAG = "JAC_MIRACAST";
    private static final String WFD_READY_FILE = "/data/local/tmp/jac_wfd_ready";
    private static final int[] ASPECT_MODES = {10, 12, 6, 7};
    private int aspectIdx = 0;
    private Object tvManager;

    private LinearLayout loadingPill;
    private final Handler handler = new Handler();
    private long waitStartMs = 0;

    private final Runnable pollStreamRunnable = new Runnable() {
        @Override
        public void run() {
            if (loadingPill == null || loadingPill.getVisibility() != View.VISIBLE) return;
            long now = System.currentTimeMillis();
            if (new File(WFD_READY_FILE).exists()) {
                loadingPill.setVisibility(View.GONE);
                return;
            }
            if (now - waitStartMs >= 35000) {
                loadingPill.setVisibility(View.GONE);
                return;
            }
            handler.postDelayed(this, 250);
        }
    };

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        sv.setKeepScreenOn(true);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Small translucent loading pill at top-center while connecting
        loadingPill = new LinearLayout(this);
        loadingPill.setOrientation(LinearLayout.HORIZONTAL);
        loadingPill.setGravity(Gravity.CENTER_VERTICAL);
        loadingPill.setPadding(dp(14), dp(8), dp(16), dp(8));

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xC0121822);
        pillBg.setCornerRadius(dp(20));
        pillBg.setStroke(dp(1), 0x44FFFFFF);
        loadingPill.setBackgroundDrawable(pillBg);

        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminate(true);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        spinLp.rightMargin = dp(10);
        loadingPill.addView(spinner, spinLp);

        TextView label = new TextView(this);
        label.setText("Connecting...");
        label.setTextColor(Color.WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        loadingPill.addView(label);

        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        pillLp.topMargin = dp(18);
        root.addView(loadingPill, pillLp);

        setContentView(root);

        try {
            tvManager = getSystemService("tv");
        } catch (Throwable t) {
            Log.w(TAG, "TvManager unavailable: " + t.getMessage());
        }

        showLoadingIndicator();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        showLoadingIndicator();
    }

    private void showLoadingIndicator() {
        handler.removeCallbacks(pollStreamRunnable);
        waitStartMs = System.currentTimeMillis();
        if (loadingPill != null) {
            loadingPill.setVisibility(View.VISIBLE);
        }
        handler.postDelayed(pollStreamRunnable, 250);
    }

    @Override
    protected void onResume() {
        super.onResume();
        configureTvPlayback(ASPECT_MODES[aspectIdx]);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(pollStreamRunnable);
        super.onDestroy();
    }

    private void configureTvPlayback(int aspectRatio) {
        if (tvManager == null) return;
        invokeTv("setSourceAndDisplayWindow",
                new Class<?>[]{int.class, int.class, int.class, int.class, int.class},
                24, 0, 0, 1920, 1080);
        invokeTv("setDisplayWindow",
                new Class<?>[]{int.class, int.class, int.class, int.class},
                0, 0, 1920, 1080);
        invokeTv("setAndroidMode", new Class<?>[]{int.class}, 0);
        invokeTv("setMute", new Class<?>[]{boolean.class}, false);
        invokeTv("setAspectRatio", new Class<?>[]{int.class}, aspectRatio);
    }

    private void invokeTv(String name, Class<?>[] types, Object... args) {
        try {
            Method m = tvManager.getClass().getMethod(name, types);
            m.invoke(tvManager, args);
        } catch (Throwable t) {
            Log.w(TAG, "TvManager." + name + " failed: " + t.getMessage());
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            aspectIdx = (aspectIdx + (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : ASPECT_MODES.length - 1)) % ASPECT_MODES.length;
            int mode = ASPECT_MODES[aspectIdx];
            invokeTv("setAspectRatio", new Class<?>[]{int.class}, mode);
            Toast.makeText(this, "Aspect ratio mode: " + mode, Toast.LENGTH_SHORT).show();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
