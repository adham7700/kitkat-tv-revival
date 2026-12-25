package com.jac.smarthub;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private static final Set<String> PROTECTED_PKGS = new HashSet<>(Arrays.asList(
            "com.jac.smarthub", "com.tsb.tv", "com.cvte.keyservice",
            "com.cvt.mediaboxlauncher", "com.android.settings",
            "com.android.systemui", "com.android.shell",
            "com.android.packageinstaller", "com.android.inputmethod.latin"
    ));

    private LinearLayout homeContainer;
    private GridView allAppsGrid;
    private HubTileView navHome, navApps, navCast, tileYoutube, tileMirroring, qsWifi, qsData, qsRam, qsAdb;
    private boolean mirroringOn = true;
    private static final String WFD_FLAG_PATH = "/data/local/tmp/jac_wfd_enabled";
    private static final String DATA_PREFS = "jac_data_usage";
    private static final String KEY_MONTH = "month_key";
    private static final String KEY_MONTH_BYTES = "month_total_bytes";
    private static final String KEY_LAST_RX = "last_rx_bytes";
    private static final String WLAN_RX_PATH = "/sys/class/net/wlan0/statistics/rx_bytes";
    private final Handler statusHandler = new Handler();
    private long lastAutoReconnectMs = 0;
    private boolean receiverRegistered = false;
    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateSystemStatus();
        }
    };
    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            updateSystemStatus();
            statusHandler.postDelayed(this, 5000);
        }
    };
    private TextView topWifi;
    private final List<ResolveInfo> installedApps = new ArrayList<>();
    private float dp;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp = getResources().getDisplayMetrics().density;
        // Ensure persistent ADB-over-WiFi survives router/Wi-Fi toggles
        new Thread(() -> {
            try {
                Runtime.getRuntime().exec(new String[]{
                        "/system/xbin/su", "-c",
                        "setprop persist.adb.tcp.port 5555; setprop service.adb.tcp.port 5555"
                });
            } catch (Exception ignored) {}
        }, "jac-adb-prop").start();

        FrameLayout root = new FrameLayout(this);
        root.addView(new SceneView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout mainRow = new LinearLayout(this);
        mainRow.setOrientation(LinearLayout.HORIZONTAL);
        mainRow.setPadding(dp(18), dp(14), dp(18), dp(14));
        root.addView(mainRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. LEFT SIDEBAR
        LinearLayout sidebar = new LinearLayout(this);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        sidebar.setGravity(Gravity.CENTER_HORIZONTAL);
        sidebar.setPadding(0, 0, dp(14), 0);
        mainRow.addView(sidebar, new LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.MATCH_PARENT));

        TextView logo = new TextView(this);
        logo.setText("JAC");
        logo.setTextColor(Color.WHITE);
        logo.setTextSize(30);
        logo.setTypeface(Typeface.DEFAULT_BOLD);
        logo.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logoLp.bottomMargin = dp(20);
        sidebar.addView(logo, logoLp);

        LinearLayout navGroup = new LinearLayout(this);
        navGroup.setOrientation(LinearLayout.VERTICAL);
        navGroup.setGravity(Gravity.CENTER);
        sidebar.addView(navGroup, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        navHome = addSidebarItem(navGroup, HubTileView.ICON_HOME, "Home", v -> showHome());
        navApps = addSidebarItem(navGroup, HubTileView.ICON_APPS, "Apps", v -> showAllApps());
        addSidebarItem(navGroup, HubTileView.ICON_MOVIES, "Movies", v -> {
            Intent tc = new Intent();
            tc.setClassName("com.jac.litebrowser", "com.jac.litebrowser.TopCinemaLauncher");
            tc.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            safeStart(tc);
        });
        navCast = addSidebarItem(navGroup, HubTileView.ICON_CAST, "Cast", v -> toggleMirroring());
        addSidebarItem(navGroup, HubTileView.ICON_GEAR, "Settings", v -> safeStart(new Intent(Settings.ACTION_SETTINGS)));
        addOldLauncherBtn(navGroup);
        navHome.setActiveTab(true);

        // 2. RIGHT CONTENT COLUMN
        LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setPadding(dp(8), 0, 0, 0);
        mainRow.addView(contentCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        // Top Header (Greeting + Clock)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headLp.bottomMargin = dp(12);
        // Hero region: greeting vertically centred inside the mountain banner, status bar top-right
        FrameLayout hero = new FrameLayout(this);
        contentCol.addView(hero, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.round(getResources().getDisplayMetrics().heightPixels * 0.30f)));
        hero.addView(header, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP));

        LinearLayout greetBox = new LinearLayout(this);
        greetBox.setOrientation(LinearLayout.VERTICAL);
        hero.addView(greetBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        TextView welcome = new TextView(this);
        welcome.setText("Welcome back!");
        welcome.setTextColor(Color.WHITE);
        welcome.setTextSize(40);
        welcome.setTypeface(Typeface.DEFAULT_BOLD);
        greetBox.addView(welcome);

        TextView sub = new TextView(this);
        sub.setText("Your entertainment, all in one place.");
        sub.setTextColor(0xFFCBD5E1);
        sub.setTextSize(18);
        greetBox.addView(sub);

        View accent = new View(this);
        GradientDrawable accentGrad = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF38BDF8, 0xFF8B5CF6});
        accentGrad.setCornerRadius(dp(2));
        accent.setBackground(accentGrad);
        LinearLayout.LayoutParams accLp = new LinearLayout.LayoutParams(dp(120), dp(4));
        accLp.topMargin = dp(6);
        greetBox.addView(accent, accLp);

        // Compact TV quick-control pill bar (Volume -, Volume +, Restart, Power Off)
        LinearLayout ctrlBar = new LinearLayout(this);
        ctrlBar.setOrientation(LinearLayout.HORIZONTAL);
        ctrlBar.setGravity(Gravity.CENTER_VERTICAL);
        ctrlBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        GradientDrawable ctrlBg = new GradientDrawable();
        ctrlBg.setColor(0xCC0A1222);
        ctrlBg.setCornerRadius(dp(12));
        ctrlBg.setStroke(dp(1), 0x3338BDF8);
        ctrlBar.setBackground(ctrlBg);
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctrlLp.rightMargin = dp(12);
        header.addView(ctrlBar, ctrlLp);

        HubTileView volBtn = new HubTileView(this, HubTileView.STYLE_ICON, HubTileView.ICON_VOLUME, "", null, 0xFF1E293B, 0xFF1E293B);
        volBtn.setOnClickListener(v -> VolumePopup.show(this, v));
        LinearLayout.LayoutParams volLp = new LinearLayout.LayoutParams(dp(46), dp(40));
        volLp.rightMargin = dp(6);
        ctrlBar.addView(volBtn, volLp);
        ctrlBar.addView(makeHeaderControlBtn("\u21BB Restart", 0xFF1E3A8A, 0xFF2563EB, true, v -> confirmPowerAction(false)));
        ctrlBar.addView(makeHeaderControlBtn("\u23FB Power Off", 0xCC7F1D1D, 0xFFDC2626, false, v -> confirmPowerAction(true)));

        topWifi = new TextView(this);
        topWifi.setText("Wi-Fi");
        topWifi.setTextColor(0xFF38BDF8);
        topWifi.setTextSize(13);
        topWifi.setPadding(0, 0, dp(14), 0);
        header.addView(topWifi);

        TextClock clock = new TextClock(this);
        clock.setFormat12Hour("h:mm a");
        clock.setTextColor(Color.WHITE);
        clock.setTextSize(17);
        clock.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(clock);

        // Home Container
        homeContainer = new LinearLayout(this);
        homeContainer.setOrientation(LinearLayout.VERTICAL);
        contentCol.addView(homeContainer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        homeContainer.addView(sectionLabel("My Apps"));

        LinearLayout appsRow = new LinearLayout(this);
        appsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams appsRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        appsRowLp.bottomMargin = dp(12);
        homeContainer.addView(appsRow, appsRowLp);

        tileYoutube = addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_YOUTUBE, "YouTube", null, 0xFF1D4ED8, 0xFF0E1D3D, true,
                v -> {
                    Intent yt = new Intent();
                    yt.setClassName("com.jac.litebrowser", "com.jac.litebrowser.YouTubeLauncher");
                    yt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    safeStart(yt);
                });
        addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_CLAPPER, "TopCinema", null, 0xFF4C3592, 0xFF23164D, true,
                v -> {
                    Intent tc = new Intent();
                    tc.setClassName("com.jac.litebrowser", "com.jac.litebrowser.TopCinemaLauncher");
                    tc.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    safeStart(tc);
                });
        tileMirroring = addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_CAST, "Screen Mirroring", "ON", 0xFF0EA5E9, 0xFF0369A1, true,
                v -> toggleMirroring());
        addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_APPS, "Apps", null, 0xFF8B5CF6, 0xFF4C1D95, true,
                v -> showAllApps());
        addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_VLC, "VLC", null, 0xFFF97316, 0xFF9A3412, true,
                v -> launchFirstAvailable("org.videolan.vlc", "org.videolan.vlc.betav7neon"));
        addRowTile(appsRow, HubTileView.STYLE_APP, HubTileView.ICON_GLOBE, "ArabSeed", null, 0xFF16A34A, 0xFF065F46, false,
                v -> openUrlInBrowser("https://arabseed.repair/home/"));

        homeContainer.addView(sectionLabel("Featured"));

        LinearLayout featRow = new LinearLayout(this);
        featRow.setOrientation(LinearLayout.HORIZONTAL);
        homeContainer.addView(featRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.05f));

        addRowTile(featRow, HubTileView.STYLE_FEATURED, HubTileView.ICON_MOVIES, "FREE MOVIES", "Watch Now", 0xCC3B2414, 0xCC120C08, true,
                v -> openUrlInBrowser("https://arabseed.repair/home/"));
        addRowTile(featRow, HubTileView.STYLE_FEATURED, HubTileView.ICON_YOUTUBE, "YOUTUBE SHORTS", "Watch Now", 0xCC3B0D14, 0xCC0F080A, true,
                v -> {
                    Intent ys = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/shorts"));
                    ys.setClassName("com.jac.litebrowser", "com.jac.litebrowser.YouTubeLauncher");
                    ys.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    safeStart(ys);
                });
        addRowTile(featRow, HubTileView.STYLE_FEATURED, HubTileView.ICON_GLOBE, "MYCIMA", "Watch HD", 0xCC1E3A8A, 0xCC0B132B, true,
                v -> openUrlInBrowser("https://cima.my-cima.net/new-movies-mycima.php"));
        addRowTile(featRow, HubTileView.STYLE_FEATURED, HubTileView.ICON_USB, "USB & FILES", "Local Media", 0xCC1E293B, 0xCC0F172A, false,
                v -> launchFirstAvailable("com.rtk.mediabrowser", "com.fb.FileBrower"));

        // Optional photo artwork: drop art_*.jpg into res/drawable-nodpi (missing files are simply skipped)
        applyArt(appsRow, "art_youtube", "art_topcinema", "art_mirroring", "art_apps", "art_vlc", "art_cima4u");
        applyArt(featRow, "art_free_movies", "art_shorts", "art_faselhd", "art_usb");

        // All Apps Drawer (Hidden initially, proper D-pad GridView)
        allAppsGrid = new GridView(this);
        allAppsGrid.setNumColumns(5);
        allAppsGrid.setHorizontalSpacing(dp(8));
        allAppsGrid.setVerticalSpacing(dp(8));
        allAppsGrid.setVisibility(View.GONE);
        allAppsGrid.setSelector(makeGridSelector());
        allAppsGrid.setOnItemClickListener((parent, view, pos, id) -> {
            ResolveInfo info = installedApps.get(pos);
            Intent launch = getPackageManager().getLaunchIntentForPackage(info.activityInfo.packageName);
            if (launch != null) safeStart(launch);
        });
        contentCol.addView(allAppsGrid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Quick Settings Dock
        LinearLayout dock = new LinearLayout(this);
        GradientDrawable dockBg = new GradientDrawable();
        dockBg.setColor(0xCC0A1224);
        dockBg.setCornerRadius(dp(14));
        dockBg.setStroke(dp(1), 0x3338BDF8);
        dock.setBackground(dockBg);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(12), dp(4), dp(12), dp(4));
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        dockLp.topMargin = dp(10);
        contentCol.addView(dock, dockLp);

        TextView qsLabel = new TextView(this);
        qsLabel.setText("Quick Settings");
        qsLabel.setTextColor(0xFF94A3B8);
        qsLabel.setTextSize(15);
        qsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        qsLabel.setPadding(dp(4), 0, dp(14), 0);
        dock.addView(qsLabel);

        qsWifi = addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_WIFI, "Wi-Fi", "Checking...", 0x00000000, 0x00000000, false,
                v -> safeStart(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        addDockDivider(dock);
        qsData = addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_GLOBE, "Downloads", "0.00 GB", 0x00000000, 0x00000000, false,
                v -> showDataUsageDialog());
        addDockDivider(dock);
        addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_HDMI, "Inputs", "TV / HDMI", 0x00000000, 0x00000000, false,
                v -> launchFirstAvailable("com.tsb.tv", "com.cvt.mediaboxlauncher"));
        addDockDivider(dock);
        qsRam = addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_RAM, "Memory", "-- MB Free", 0x00000000, 0x00000000, false,
                v -> RamManagerDialog.show(this, this::updateSystemStatus));
        addDockDivider(dock);
        qsAdb = addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_WIFI, "ADB", "--:5555", 0x00000000, 0x00000000, false,
                v -> showAdbDialog());
        addDockDivider(dock);
        addRowTile(dock, HubTileView.STYLE_QUICK, HubTileView.ICON_GEAR, "Settings", "Android", 0x00000000, 0x00000000, false,
                v -> safeStart(new Intent(Settings.ACTION_SETTINGS)));

        setContentView(root);
        tileYoutube.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            registerReceiver(netReceiver, f);
            receiverRegistered = true;
        }
        updateSystemStatus();
        syncMirroringUi();
        statusHandler.removeCallbacks(statusTicker);
        statusHandler.postDelayed(statusTicker, 5000);
    }

    @Override
    protected void onPause() {
        statusHandler.removeCallbacks(statusTicker);
        if (receiverRegistered) {
            try { unregisterReceiver(netReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (allAppsGrid.getVisibility() == View.VISIBLE) {
            showHome();
        }
    }

    private HubTileView addSidebarItem(LinearLayout parent, int icon, String label, View.OnClickListener l) {
        HubTileView v = new HubTileView(this, HubTileView.STYLE_SIDEBAR, icon, label, null, 0, 0);
        v.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(78));
        lp.bottomMargin = dp(6);
        parent.addView(v, lp);
        return v;
    }

    private void addOldLauncherBtn(LinearLayout parent) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText("Old Home");
        b.setTextColor(0xFFCBD5E1);
        b.setTextSize(11);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);

        StateListDrawable sld = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0xFF0284C7);
        focused.setCornerRadius(dp(8));
        focused.setStroke(dp(2), 0xFF7DD3FC);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(0xCC111C33);
        normal.setCornerRadius(dp(8));
        normal.setStroke(dp(1), 0x33476999);

        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        b.setBackground(sld);
        b.setOnClickListener(v -> launchOldLauncher());

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        lp.topMargin = dp(4);
        parent.addView(b, lp);
    }

    private android.widget.Button makeHeaderControlBtn(String label, int normalColor, int focusColor,
                                                       boolean addRightMargin, View.OnClickListener l) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);

        StateListDrawable sld = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(focusColor);
        focused.setCornerRadius(dp(8));
        focused.setStroke(dp(2), 0xFF7DD3FC);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(normalColor);
        normal.setCornerRadius(dp(8));
        normal.setStroke(dp(1), 0x33476999);

        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        b.setBackground(sld);
        b.setOnClickListener(l);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        if (addRightMargin) lp.rightMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private void adjustTvVolume(int direction) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
            }
        } catch (Exception e) {
            Toast.makeText(this, "Volume control unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmPowerAction(final boolean powerOff) {
        new AlertDialog.Builder(this)
                .setTitle(powerOff ? "Power Off TV?" : "Restart TV?")
                .setMessage(powerOff ? "Turn off the TV now?" : "Reboot the TV now?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton(powerOff ? "Power Off" : "Restart", (d, w) -> {
                    Toast.makeText(this, powerOff ? "Powering off..." : "Restarting...", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        String lastError = null;
                        try (java.io.FileWriter fw = new java.io.FileWriter("/data/local/tmp/jac_power_cmd", false)) {
                            fw.write(powerOff ? "poweroff\n" : "reboot\n");
                            fw.flush();
                            return;
                        } catch (Exception e) {
                            lastError = "Power trigger failed: " + e.getMessage();
                        }
                        String[] suBins = new String[]{"/system/xbin/su", "/system/bin/su", "su"};
                        String[] suCmds = powerOff
                                ? new String[]{"sync; reboot -p", "sync; /system/bin/reboot -p", "sync; toolbox reboot -p"}
                                : new String[]{"sync; reboot", "sync; /system/bin/reboot", "sync; toolbox reboot"};
                        for (String suBin : suBins) {
                            for (String cmd : suCmds) {
                                try {
                                    Process p = Runtime.getRuntime().exec(new String[]{suBin, "-c", cmd});
                                    int rc = p.waitFor();
                                    if (rc == 0) return;
                                    lastError = suBin + " exit " + rc;
                                } catch (Exception e) {
                                    lastError = e.getMessage();
                                }
                            }
                        }

                        try {
                            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                            if (pm != null) {
                                if (powerOff) {
                                    Intent shutdownIntent = new Intent("android.intent.action.ACTION_REQUEST_SHUTDOWN");
                                    shutdownIntent.putExtra("android.intent.extra.KEY_CONFIRM", false);
                                    shutdownIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                    startActivity(shutdownIntent);
                                    return;
                                } else {
                                    pm.reboot(null);
                                    return;
                                }
                            }
                        } catch (SecurityException se) {
                            lastError = "Permission denied: " + se.getMessage();
                        } catch (Exception e) {
                            lastError = e.getMessage();
                        }

                        try {
                            Class<?> tvMgrCls = Class.forName("android.app.TvManager");
                            java.lang.reflect.Method getInst = tvMgrCls.getMethod("getInstance");
                            Object tvMgr = getInst.invoke(null);
                            if (tvMgr != null) {
                                for (String mName : powerOff
                                        ? new String[]{"setPowerOff", "powerOff", "standby", "setStandby"} : new String[]{"reboot", "restart", "setPowerOff"}) {
                                    try {
                                        java.lang.reflect.Method m = tvMgrCls.getMethod(mName);
                                        m.invoke(tvMgr);
                                        return;
                                    } catch (NoSuchMethodException ignored) {}
                                }
                            }
                        } catch (Exception e) {
                            if (lastError == null) lastError = e.getMessage();
                        }

                        final String reason = (lastError != null && !lastError.isEmpty())
                                ? lastError
                                : "Blocked by Android system permissions (no root/system privilege)";
                        runOnUiThread(() -> Toast.makeText(this,
                                (powerOff ? "Power off" : "Restart") + " unavailable: " + reason,
                                Toast.LENGTH_LONG).show());
                    }, "jac-power").start();
                })
                .show();
    }

    private void launchOldLauncher() {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_HOME);
        i.setPackage("com.cvt.mediaboxlauncher");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Exception e) {
            Intent fallback = new Intent();
            fallback.setClassName("com.cvt.mediaboxlauncher", "com.cvt.mediaboxlauncher.CVTLauncher");
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            safeStart(fallback);
        }
    }

    private HubTileView addRowTile(LinearLayout parent, int style, int icon, String title, String sub, int c1, int c2, boolean marginRight, View.OnClickListener l) {
        HubTileView v = new HubTileView(this, style, icon, title, sub, c1, c2);
        v.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (marginRight) lp.rightMargin = dp(8);
        parent.addView(v, lp);
        return v;
    }

    private void applyArt(LinearLayout row, String... names) {
        for (int i = 0; i < names.length && i < row.getChildCount(); i++) {
            int id = getResources().getIdentifier(names[i], "drawable", getPackageName());
            View v = row.getChildAt(i);
            if (id != 0 && v instanceof HubTileView) ((HubTileView) v).setArtwork(id);
        }
    }

    private View sectionLabel(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(24);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(tv);
        // "Lake horizon" line: bright next to the title, fading to the right
        View line = new View(this);
        line.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xAAA5C8FF, 0x44A5C8FF, 0x00A5C8FF}));
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(0, dp(2), 1f);
        ll.leftMargin = dp(14);
        ll.topMargin = dp(4);
        row.addView(line, ll);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private StateListDrawable makeGridSelector() {
        StateListDrawable sld = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0x3338BDF8);
        focused.setCornerRadius(dp(12));
        focused.setStroke(dp(3), 0xFF7DD3FC);
        sld.addState(new int[]{android.R.attr.state_selected}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        return sld;
    }

    private void showHome() {
        allAppsGrid.setVisibility(View.GONE);
        homeContainer.setVisibility(View.VISIBLE);
        navHome.setActiveTab(true);
        navApps.setActiveTab(false);
        tileYoutube.requestFocus();
    }

    private void showAllApps() {
        PackageManager pm = getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN, null);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        installedApps.clear();
        installedApps.addAll(pm.queryIntentActivities(i, 0));
        Collections.sort(installedApps, new ResolveInfo.DisplayNameComparator(pm));

        allAppsGrid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return installedApps.size(); }
            @Override public Object getItem(int pos) { return installedApps.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                TextView tv = (convertView instanceof TextView) ? (TextView) convertView : new TextView(MainActivity.this);
                ResolveInfo info = installedApps.get(pos);
                tv.setText(info.loadLabel(pm));
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(13);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setPadding(dp(10), dp(22), dp(10), dp(22));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xCC111C33);
                bg.setCornerRadius(dp(12));
                bg.setStroke(dp(1), 0x33476999);
                tv.setBackground(bg);
                return tv;
            }
        });

        homeContainer.setVisibility(View.GONE);
        allAppsGrid.setVisibility(View.VISIBLE);
        navHome.setActiveTab(false);
        navApps.setActiveTab(true);
        allAppsGrid.requestFocus();
    }

    private void refreshStatusToast() {
        updateSystemStatus();
        Toast.makeText(this, "Status refreshed", Toast.LENGTH_SHORT).show();
    }

    private void updateSystemStatus() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) {
            am.getMemoryInfo(mi);
            long freeMb = mi.availMem / (1024 * 1024);
            qsRam.setSubtitle(freeMb + " MB Free", 0xFF38BDF8);
        }

        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo wifiNet = (cm != null) ? cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI) : null;
        NetworkInfo activeNet = (cm != null) ? cm.getActiveNetworkInfo() : null;
        boolean connected = (wifiNet != null && wifiNet.isConnected()) || (activeNet != null && activeNet.isConnected());
        boolean connecting = !connected && wifiNet != null && wifiNet.isConnectedOrConnecting();

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        String wifiSub;
        int wifiColor;
        if (connected) {
            String ssid = null;
            if (wm != null) {
                try {
                    WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null && wi.getSSID() != null) {
                        String raw = wi.getSSID().replace("\"", "").trim();
                        if (!raw.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(raw) && !"0x".equalsIgnoreCase(raw)) {
                            ssid = raw;
                        }
                    }
                } catch (Exception ignored) {}
            }
            wifiSub = (ssid != null) ? ssid : "Connected";
            wifiColor = 0xFF4ADE80;
            topWifi.setText(ssid != null ? "Wi-Fi: " + ssid : "Wi-Fi ON");
            topWifi.setTextColor(0xFF4ADE80);
        } else if (connecting) {
            wifiSub = "Connecting...";
            wifiColor = 0xFFFBBF24;
            topWifi.setText("Wi-Fi Connecting...");
            topWifi.setTextColor(0xFFFBBF24);
        } else {
            wifiSub = "Offline";
            wifiColor = 0xFFF87171;
            topWifi.setText("Wi-Fi OFF");
            topWifi.setTextColor(0xFFF87171);
            // Auto-enable and reconnect Wi-Fi without user clicking (throttled to every 20s)
            long now = System.currentTimeMillis();
            if (false /* auto-reconnect disabled to stop Wi-Fi drops */) {
                lastAutoReconnectMs = now;
                try {
                    if (!wm.isWifiEnabled()) {
                        wm.setWifiEnabled(true);
                    } else {
                        wm.reconnect();
                    }
                } catch (Exception ignored) {}
            }
        }
        qsWifi.setSubtitle(wifiSub, wifiColor);

        long monthBytes = sampleAndGetMonthlyDownloadBytes();
        if (qsData != null) {
            qsData.setSubtitle(formatGbShort(monthBytes), 0xFF38BDF8);
        }

        if (qsAdb != null) {
            String ip = getLocalIpAddress();
            int adbState = getAdbTcpState();
            String sub = (ip != null ? ip + ":5555" : "No IP");
            int color = (ip == null) ? 0xFFF87171 : (adbState > 0 ? 0xFF4ADE80 : 0xFFFBBF24);
            qsAdb.setSubtitle(sub, color);
        }
    }

    private long readWlanRxBytes() {
        java.io.BufferedReader br = null;
        try {
            br = new java.io.BufferedReader(new java.io.FileReader(WLAN_RX_PATH));
            String s = br.readLine();
            if (s != null) return Long.parseLong(s.trim());
        } catch (Exception ignored) {
        } finally {
            try { if (br != null) br.close(); } catch (Exception ignored) {}
        }
        return -1L;
    }

    private String getCurrentMonthKey() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        int year = c.get(java.util.Calendar.YEAR);
        if (year < 2020) return null; // wait until NTP clock syncs
        int month = c.get(java.util.Calendar.MONTH) + 1;
        return String.format(java.util.Locale.US, "%04d-%02d", year, month);
    }

    private long sampleAndGetMonthlyDownloadBytes() {
        SharedPreferences sp = getSharedPreferences(DATA_PREFS, MODE_PRIVATE);
        long curRx = readWlanRxBytes();
        String curMonth = getCurrentMonthKey();
        String savedMonth = sp.getString(KEY_MONTH, null);
        long total = sp.getLong(KEY_MONTH_BYTES, 0L);
        long lastRx = sp.getLong(KEY_LAST_RX, -1L);

        SharedPreferences.Editor ed = sp.edit();
        if (curMonth != null && !curMonth.equals(savedMonth)) {
            // New month (1st of month rollover): reset monthly counter
            total = 0L;
            savedMonth = curMonth;
            lastRx = curRx;
            ed.putString(KEY_MONTH, savedMonth);
            ed.putLong(KEY_MONTH_BYTES, total);
            ed.putLong(KEY_LAST_RX, lastRx);
            ed.apply();
            return total;
        }

        if (curRx >= 0) {
            if (lastRx < 0) {
                lastRx = curRx;
            } else if (curRx >= lastRx) {
                total += (curRx - lastRx);
                lastRx = curRx;
            } else {
                // Interface counter reset (TV rebooted): add bytes downloaded since boot
                total += curRx;
                lastRx = curRx;
            }
            ed.putLong(KEY_MONTH_BYTES, total);
            ed.putLong(KEY_LAST_RX, lastRx);
            if (savedMonth == null && curMonth != null) {
                ed.putString(KEY_MONTH, curMonth);
            }
            ed.apply();
        }
        return total;
    }

    private String formatGbShort(long bytes) {
        double gb = bytes / (1024.0 * 1024.0 * 1024.0);
        return String.format(java.util.Locale.US, "%.2f GB", gb);
    }

    private void showDataUsageDialog() {
        long total = sampleAndGetMonthlyDownloadBytes();
        long sessionRx = Math.max(0L, readWlanRxBytes());
        double totalGb = total / (1024.0 * 1024.0 * 1024.0);
        double totalMb = total / (1024.0 * 1024.0);
        double sessionMb = sessionRx / (1024.0 * 1024.0);

        java.util.Calendar c = java.util.Calendar.getInstance();
        String monthLabel = new java.text.SimpleDateFormat("MMMM yyyy", java.util.Locale.US).format(c.getTime());
        int lastDay = c.getActualMaximum(java.util.Calendar.DAY_OF_MONTH);

        String msg = String.format(java.util.Locale.US,
                "Downloaded this month: %.2f GB (%.1f MB)\n"
                        + "Billing period: 1 - %d %s\n"
                        + "Auto-resets on the 1st of every month.\n\n"
                        + "Since last TV boot (Wi-Fi): %.1f MB\n"
                        + "(Miracast local traffic is excluded)",
                totalGb, totalMb, lastDay, monthLabel, sessionMb);

        new AlertDialog.Builder(this)
                .setTitle("Monthly Wi-Fi Downloads")
                .setMessage(msg)
                .setPositiveButton("Reset Counter", (d, w) -> {
                    long curRx = readWlanRxBytes();
                    SharedPreferences.Editor ed = getSharedPreferences(DATA_PREFS, MODE_PRIVATE).edit();
                    ed.putLong(KEY_MONTH_BYTES, 0L);
                    ed.putLong(KEY_LAST_RX, curRx);
                    String cmKey = getCurrentMonthKey();
                    if (cmKey != null) ed.putString(KEY_MONTH, cmKey);
                    ed.apply();
                    updateSystemStatus();
                    Toast.makeText(this, "Monthly download counter reset", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private String getLocalIpAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                java.net.NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int ipInt = wm.getConnectionInfo().getIpAddress();
                if (ipInt != 0) {
                    return (ipInt & 0xff) + "." + ((ipInt >> 8) & 0xff) + "."
                            + ((ipInt >> 16) & 0xff) + "." + ((ipInt >> 24) & 0xff);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String getLocalMacAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                java.net.NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                byte[] mac = iface.getHardwareAddress();
                if (mac != null && mac.length == 6) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < mac.length; i++) {
                        if (i > 0) sb.append(':');
                        sb.append(String.format("%02x", mac[i]));
                    }
                    return sb.toString();
                }
            }
        } catch (Exception ignored) {}
        return "cc:79:cf:8d:5a:b9";
    }

    /** @return 2 = PC connected, 1 = listening on :5555, 0 = not listening */
    private int getAdbTcpState() {
        int state = 0;
        String[] paths = {"/proc/net/tcp", "/proc/net/tcp6"};
        for (String path : paths) {
            java.io.BufferedReader br = null;
            try {
                br = new java.io.BufferedReader(new java.io.FileReader(path));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains(":15B3 ")) { // 5555 in hex
                        if (line.contains(" 01 ")) return 2;
                        if (line.contains(" 0A ")) state = 1;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { if (br != null) br.close(); } catch (Exception ignored) {}
            }
        }
        return state;
    }

    private void showAdbDialog() {
        updateSystemStatus();
        String ip = getLocalIpAddress();
        int adbState = getAdbTcpState();
        String statusStr = (adbState == 2) ? "CONNECTED to PC (:5555)"
                : (adbState == 1 ? "LISTENING on :5555" : "NOT listening on :5555");
        String target = (ip != null ? ip + ":5555" : "Wi-Fi offline");
        String mac = getLocalMacAddress();
        String msg = "Status: " + statusStr
                + "\nCurrent TV IP: " + target
                + "\nTV MAC: " + mac
                + "\n\nIf IP changed (DHCP), run on PC:\n"
                + "  adb connect " + target
                + "\nOr double-click reconnect_tv_adb.bat"
                + "\n(finds TV automatically by MAC).";

        new AlertDialog.Builder(this)
                .setTitle("ADB Wi-Fi Connection")
                .setMessage(msg)
                .setPositiveButton("Restart ADB :5555", (d, w) -> {
                    new Thread(() -> {
                        try {
                            Process p = Runtime.getRuntime().exec(new String[]{
                                    "su", "-c", "setprop service.adb.tcp.port 5555; stop adbd; start adbd; ping -c 1 -W 1 192.168.1.1 >/dev/null 2>&1"
                            });
                            p.waitFor();
                        } catch (Exception ignored) {}
                        runOnUiThread(() -> {
                            updateSystemStatus();
                            String newIp = getLocalIpAddress();
                            Toast.makeText(this, "ADB :5555 restarted (" + (newIp != null ? newIp : "no IP") + ")", Toast.LENGTH_LONG).show();
                        });
                    }).start();
                })
                .setNeutralButton("Wi-Fi Settings", (d, w) -> safeStart(new Intent(Settings.ACTION_WIFI_SETTINGS)))
                .setNegativeButton("Close", null)
                .show();
    }

    private void launchMirroring() {
        toggleMirroring();
    }

    private void syncMirroringUi() {
        mirroringOn = readMirroringFlag();
        if (tileMirroring != null) {
            if (mirroringOn) {
                tileMirroring.setColors(0xFF0284C7, 0xFF075985);
                tileMirroring.setSubtitle("ON", 0xFFBAE6FD);
                tileMirroring.setAlpha(1.0f);
            } else {
                tileMirroring.setColors(0xFF262D38, 0xFF151920);
                tileMirroring.setSubtitle("OFF", 0xFF64748B);
                tileMirroring.setAlpha(0.55f);
            }
        }
        if (navCast != null) {
            navCast.setAlpha(mirroringOn ? 1.0f : 0.45f);
        }
    }

    private boolean readMirroringFlag() {
        java.io.File f = new java.io.File(WFD_FLAG_PATH);
        if (!f.exists()) return true;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f))) {
            String line = br.readLine();
            return line == null || !line.trim().equals("0");
        } catch (Exception e) {
            return true;
        }
    }

    private void toggleMirroring() {
        boolean next = !mirroringOn;
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(WFD_FLAG_PATH, false)) {
            fos.write(next ? "1\n".getBytes() : "0\n".getBytes());
            fos.flush();
            mirroringOn = next;
        } catch (Exception e) {
            mirroringOn = next;
        }
        syncMirroringUi();
        Toast.makeText(this, mirroringOn ? "Mirroring ON (Win+K ready)" : "Mirroring OFF", Toast.LENGTH_SHORT).show();
    }

    private void launchFirstAvailable(String... packages) {
        PackageManager pm = getPackageManager();
        for (String pkg : packages) {
            Intent intent = pm.getLaunchIntentForPackage(pkg);
            if (intent != null) {
                safeStart(intent);
                return;
            }
        }
        Toast.makeText(this, "App not installed yet", Toast.LENGTH_SHORT).show();
    }

    private void closeRivalBeforeLaunch(boolean launchingYoutube) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (launchingYoutube) {
                sendBroadcast(new Intent("com.jac.litebrowser.ACTION_EXIT"));
                if (am != null) am.killBackgroundProcesses("com.jac.litebrowser");
            } else if (am != null) {
                String[] ytPkgs = new String[]{
                        "org.smarttube.stable",
                        "com.teamsmart.videomanager.tv",
                        "org.smarttube.beta",
                        "com.liskovsoft.smarttubetv.beta",
                        "org.schabi.newpipe",
                        "org.schabi.newpipelegacy"
                };
                for (String pkg : ytPkgs) {
                    am.killBackgroundProcesses(pkg);
                }
            }
        } catch (Exception ignored) {}
    }

    private void openUrlInBrowser(String url) {
        closeRivalBeforeLaunch(false);
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.setPackage("com.jac.litebrowser");
        try {
            startActivity(intent);
        } catch (Exception e) {
            intent.setPackage("mark.via.gp");
            try {
                startActivity(intent);
            } catch (Exception ex) {
                intent.setPackage(null);
                safeStart(intent);
            }
        }
    }

    private void safeStart(Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Cannot open target", Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int v) {
        return Math.round(v * dp);
    }

    private void addDockDivider(LinearLayout dock) {
        View div = new View(this);
        div.setBackgroundColor(0x33476999);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(36));
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        dock.addView(div, lp);
    }
}
