package com.jac.smarthub;

import android.app.ActivityManager;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class RamManagerDialog {

    private static final Set<String> PROTECTED_PKGS = new HashSet<>(Arrays.asList(
            "android", "system",
            "com.jac.smarthub", "com.tsb.tv", "com.cvte.keyservice",
            "com.cvt.mediaboxlauncher", "com.android.settings",
            "com.android.systemui", "com.android.shell",
            "com.android.packageinstaller", "com.android.inputmethod.latin"
    ));

    private static final class ProcItem {
        final String pkg;
        final String label;
        int pssKb;
        final boolean isProtected;

        ProcItem(String pkg, String label, int pssKb, boolean isProtected) {
            this.pkg = pkg;
            this.label = label;
            this.pssKb = pssKb;
            this.isProtected = isProtected;
        }
    }

    private RamManagerDialog() {}

    public static void show(final Context ctx, final Runnable onRamChanged) {
        final float dp = ctx.getResources().getDisplayMetrics().density;
        final Handler ui = new Handler(Looper.getMainLooper());

        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(px(dp, 18), px(dp, 14), px(dp, 18), px(dp, 14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF20A1326);
        bg.setCornerRadius(px(dp, 14));
        bg.setStroke(px(dp, 2), 0xFF38BDF8);
        root.setBackground(bg);

        // Header
        TextView title = new TextView(ctx);
        title.setText("RAM Manager");
        title.setTextColor(Color.WHITE);
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        final TextView summary = new TextView(ctx);
        summary.setTextColor(0xFF38BDF8);
        summary.setTextSize(13);
        summary.setPadding(0, px(dp, 2), 0, px(dp, 10));
        root.addView(summary);

        // Scrollable Process List (D-pad & mouse friendly)
        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        final LinearLayout listContainer = new LinearLayout(ctx);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(dp, 310)));

        // Bottom Action Bar
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        actions.setPadding(0, px(dp, 12), 0, 0);
        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final Runnable[] reloadRef = new Runnable[1];
        reloadRef[0] = () -> {
            populateList(ctx, dp, summary, listContainer, () -> {
                if (onRamChanged != null) onRamChanged.run();
                ui.postDelayed(reloadRef[0], 250);
            });
            if (onRamChanged != null) onRamChanged.run();
        };

        Button btnCleanAll = makeBtn(ctx, dp, "Clean All Safe", 0xFF0284C7);
        btnCleanAll.setOnClickListener(v -> {
            int killed = killAllSafe(ctx);
            Toast.makeText(ctx, "Stopped " + killed + " background apps", Toast.LENGTH_SHORT).show();
            ui.postDelayed(reloadRef[0], 250);
        });
        actions.addView(btnCleanAll, btnParams(dp, true));

        Button btnRefresh = makeBtn(ctx, dp, "Refresh", 0xFF1E293B);
        btnRefresh.setOnClickListener(v -> reloadRef[0].run());
        actions.addView(btnRefresh, btnParams(dp, true));

        Button btnClose = makeBtn(ctx, dp, "Close", 0xFF334155);
        btnClose.setOnClickListener(v -> dialog.dismiss());
        actions.addView(btnClose, btnParams(dp, false));

        dialog.setContentView(root);
        if (dialog.getWindow() != null) {
            int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
            dialog.getWindow().setLayout((int) (screenW * 0.72f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        reloadRef[0].run();
        dialog.show();
    }

    private static void populateList(
            final Context ctx,
            final float dp,
            TextView summary,
            LinearLayout container,
            final Runnable onStopped
    ) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return;

        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        long freeMb = mi.availMem / (1024 * 1024);
        long totalMb = mi.totalMem / (1024 * 1024);

        List<ProcItem> items = readRunningProcesses(ctx, am);
        summary.setText(String.format(Locale.US,
                "Free: %d MB / %d MB   •   %d running apps", freeMb, totalMb, items.size()));

        container.removeAllViews();
        for (final ProcItem item : items) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(dp, 10), px(dp, 7), px(dp, 10), px(dp, 7));
            GradientDrawable rowBg = new GradientDrawable();
            rowBg.setColor(0xFF111C33);
            rowBg.setCornerRadius(px(dp, 8));
            rowBg.setStroke(px(dp, 1), 0x33476999);
            row.setBackground(rowBg);

            LinearLayout textCol = new LinearLayout(ctx);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView tvName = new TextView(ctx);
            tvName.setText(item.label);
            tvName.setTextColor(Color.WHITE);
            tvName.setTextSize(14);
            tvName.setTypeface(Typeface.DEFAULT_BOLD);
            tvName.setSingleLine(true);
            tvName.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(tvName);

            TextView tvPkg = new TextView(ctx);
            tvPkg.setText(item.pkg);
            tvPkg.setTextColor(0xFF94A3B8);
            tvPkg.setTextSize(11);
            tvPkg.setSingleLine(true);
            tvPkg.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(tvPkg);

            row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvMem = new TextView(ctx);
            tvMem.setText(String.format(Locale.US, "%.1f MB", item.pssKb / 1024f));
            tvMem.setTextColor(item.pssKb > 35 * 1024 ? 0xFFF87171 : 0xFF38BDF8);
            tvMem.setTextSize(13);
            tvMem.setTypeface(Typeface.DEFAULT_BOLD);
            tvMem.setPadding(px(dp, 8), 0, px(dp, 10), 0);
            row.addView(tvMem);

            if (item.isProtected) {
                TextView lock = new TextView(ctx);
                lock.setText("System");
                lock.setTextColor(0xFF64748B);
                lock.setTextSize(12);
                lock.setPadding(px(dp, 10), px(dp, 4), px(dp, 10), px(dp, 4));
                row.addView(lock);
            } else {
                Button btnInfo = makeBtn(ctx, dp, "Info", 0xFF334155);
                btnInfo.setOnClickListener(v -> {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", item.pkg, null));
                    try { ctx.startActivity(i); } catch (Exception ignored) {}
                });
                row.addView(btnInfo, btnParams(dp, true));

                Button btnStop = makeBtn(ctx, dp, "Stop", 0xFFB91C1C);
                btnStop.setOnClickListener(v -> {
                    am.killBackgroundProcesses(item.pkg);
                    Toast.makeText(ctx, "Stopped " + item.label, Toast.LENGTH_SHORT).show();
                    onStopped.run();
                });
                row.addView(btnStop, btnParams(dp, false));
            }

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = px(dp, 6);
            container.addView(row, rowLp);
        }
    }

    private static List<ProcItem> readRunningProcesses(Context ctx, ActivityManager am) {
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null || procs.isEmpty()) return Collections.emptyList();

        int[] pids = new int[procs.size()];
        for (int i = 0; i < procs.size(); i++) {
            pids[i] = procs.get(i).pid;
        }
        Debug.MemoryInfo[] memInfos = am.getProcessMemoryInfo(pids);
        PackageManager pm = ctx.getPackageManager();

        Map<String, ProcItem> byPkg = new LinkedHashMap<>();
        for (int i = 0; i < procs.size(); i++) {
            ActivityManager.RunningAppProcessInfo p = procs.get(i);
            String pkg = (p.pkgList != null && p.pkgList.length > 0) ? p.pkgList[0] : p.processName;
            int pssKb = (memInfos != null && i < memInfos.length) ? memInfos[i].getTotalPss() : 0;

            ProcItem existing = byPkg.get(pkg);
            if (existing != null) {
                existing.pssKb += pssKb;
            } else {
                String label = pkg;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    CharSequence cs = pm.getApplicationLabel(ai);
                    if (cs != null && cs.length() > 0) label = cs.toString();
                } catch (Exception ignored) {}
                byPkg.put(pkg, new ProcItem(pkg, label, pssKb, isProtected(pkg)));
            }
        }

        List<ProcItem> result = new ArrayList<>(byPkg.values());
        Collections.sort(result, (a, b) -> Integer.compare(b.pssKb, a.pssKb));
        return result;
    }

    private static int killAllSafe(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return 0;
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null) return 0;

        Set<String> killed = new HashSet<>();
        for (ActivityManager.RunningAppProcessInfo proc : procs) {
            if (proc.pkgList == null) continue;
            for (String pkg : proc.pkgList) {
                if (!isProtected(pkg) && killed.add(pkg)) {
                    am.killBackgroundProcesses(pkg);
                }
            }
        }
        return killed.size();
    }

    private static boolean isProtected(String pkg) {
        if (pkg == null) return true;
        return PROTECTED_PKGS.contains(pkg)
                || pkg.startsWith("com.tsb.")
                || pkg.startsWith("com.cvte.")
                || pkg.startsWith("com.android.providers.");
    }

    private static Button makeBtn(Context ctx, float dp, String text, int color) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setPadding(px(dp, 12), 0, px(dp, 12), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);

        StateListDrawable sld = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(color);
        focused.setCornerRadius(px(dp, 7));
        focused.setStroke(px(dp, 2), 0xFF7DD3FC);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(color);
        normal.setCornerRadius(px(dp, 7));
        normal.setStroke(px(dp, 1), 0x33476999);

        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        b.setBackground(sld);
        return b;
    }

    private static LinearLayout.LayoutParams btnParams(float dp, boolean rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, px(dp, 32));
        if (rightMargin) lp.rightMargin = px(dp, 6);
        return lp;
    }

    private static int px(float dp, int v) {
        return Math.round(v * dp);
    }
}
