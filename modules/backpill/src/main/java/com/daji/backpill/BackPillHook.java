package com.daji.backpill;

import android.app.ActivityManager;
import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 状态栏左上角「上一个 App」小胶囊（HyperOS 3 / Android 16）。
 *
 * 行为：
 *   · 每 600ms 看一下 ActivityTaskManager 的最近任务列表（排除桌面/输入法/SystemUI 等）。
 *   · 如果当前前台 App 和「上一次的前台 App」不一样（说明发生了切换），
 *     就在状态栏左上角浮出一个胶囊：`‹ 上一个App的名字`。
 *   · 点击胶囊 → 回到那个上一个 App（launch 它的任务/Intent），然后胶囊消失。
 *   · 胶囊显示 6 秒后自动淡出。
 *
 * 实现：SystemUI 进程内自己 addView 一个 TYPE_STATUS_BAR_SUB_PANEL 的悬浮窗，
 * 绕开不了的话用 TYPE_PHONE。不修改系统任何布局。
 */
public class BackPillHook implements IXposedHookLoadPackage {

    private static final String TAG = "BackPill";
    private static final String TARGET = "com.android.systemui";

    static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET.equals(lpparam.packageName)) return;
        log("loaded in " + lpparam.packageName);
        try {
            Pill.getInstance().start();
        } catch (Throwable t) {
            log("start err: " + t);
        }
    }

    // ------------------------------------------------------------------

    static final class Pill {
        private static Pill sInstance;

        static synchronized Pill getInstance() {
            if (sInstance == null) sInstance = new Pill();
            return sInstance;
        }

        private Handler handler;
        private Context ctx;
        private WindowManager wm;
        private View view;
        private WindowManager.LayoutParams lp;
        private TextView label;
        private ImageView icon;
        private boolean added;
        private boolean started;

        private String lastPkg = null;
        private String pillPkg = null;
        private String pillName = null;
        private long pillShownAt = 0;
        private static final long SHOW_MS = 10000;

        private static final String[] IGNORE = new String[]{
                "com.android.systemui", "com.miui.home", "com.android.launcher",
                "com.android.inputmethod", "com.sohu.inputmethod.sogou",
                "com.baidu.input_mi", "com.iflytek.inputmethod",
                "com.miui.securitycenter", "com.android.settings",
                "com.miui.securitycenter.remote", "android"
        };

        synchronized void start() {
            if (started) return;
            started = true;
            handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    try { tick(); } catch (Throwable t) { log("tick err: " + t); }
                    handler.postDelayed(this, 800);
                }
            }, 2000);
            log("pill started");
        }

        private boolean ignored(String pkg) {
            if (pkg == null || pkg.isEmpty()) return true;
            for (String p : IGNORE) {
                if (pkg.equals(p)) return true;
            }
            return false;
        }

        private void tick() {
            if (ctx == null) {
                ctx = AndroidAppHelper.currentApplication();
                if (ctx == null) return;
                wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            }
            // 只取前台 pkg 做比较：不做 label / PackageManager 查询（在切换发生时才查）
            String fgPkg = null;
            List<ActivityManager.RunningTaskInfo> tasks = runningTasks();
            if (tasks == null) return;
            for (ActivityManager.RunningTaskInfo t : tasks) {
                if (t == null) continue;
                CharSequence cs = t.baseActivity == null ? null : t.baseActivity.getPackageName();
                if (cs == null) continue;
                String pkg = cs.toString();
                if (ignored(pkg)) continue;
                fgPkg = pkg;
                break;
            }
            if (fgPkg == null) return;

            if (lastPkg == null) {
                lastPkg = fgPkg;
                return;
            }
            if (!fgPkg.equals(lastPkg)) {
                // 发生了切换：被切换掉的那个就是“上一个 App”
                String oldPkg = lastPkg;
                lastPkg = fgPkg;
                if (!ignored(oldPkg)) {
                    show(oldPkg, labelOf(oldPkg));
                }
                return;
            }
            // 已显示的胶囊超时隐藏
            if (added && pillPkg != null && System.currentTimeMillis() - pillShownAt > SHOW_MS) {
                hide();
            }
        }


        private final java.util.HashMap<String, String> labelCache = new java.util.HashMap<>();
        private String labelOf(String pkg) {
            String cached = labelCache.get(pkg);
            if (cached != null) return cached;
            try {
                android.content.pm.ApplicationInfo ai =
                        ctx.getPackageManager().getApplicationInfo(pkg, 0);
                CharSequence l = ctx.getPackageManager().getApplicationLabel(ai);
                if (l != null) { String r = l.toString(); labelCache.put(pkg, r); return r; }
            } catch (Throwable ignored) {
            }
            return pkg;
        }

        /** 拿到目标 App 的图标（小尺寸） */
        private android.graphics.drawable.Drawable iconOf(String pkg) {
            try {
                android.content.pm.PackageManager pm = ctx.getPackageManager();
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                android.graphics.drawable.Drawable d = pm.getApplicationIcon(ai);
                if (d != null) return d;
            } catch (Throwable ignored) {
            }
            return null;
        }

        private List<ActivityManager.RunningTaskInfo> runningTasks() {
            try {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    List<ActivityManager.RunningTaskInfo> l = am.getRunningTasks(12);
                    if (l != null && !l.isEmpty()) return l;
                }
            } catch (Throwable ignored) {
            }
            try {
                Object atm = XposedHelpers.callStaticMethod(
                        Class.forName("android.app.ActivityTaskManager"), "getService");
                Object list = XposedHelpers.callMethod(atm, "getTasks",
                        Integer.MAX_VALUE, false, false, 0);
                if (list instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<ActivityManager.RunningTaskInfo> l = (List<ActivityManager.RunningTaskInfo>) list;
                    return l;
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        // ------------------------------------------------------------------
        private void buildView() {
            if (view != null) return;
            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            int px = dp(10), py = dp(4);
            pill.setPadding(px, py, px, py);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(0xCC1A1A1A);
            pill.setBackground(bg);

            icon = new ImageView(ctx);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            int isz = dp(16);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(isz, isz);
            ilp.rightMargin = dp(4);
            icon.setLayoutParams(ilp);
            pill.addView(icon);

            TextView arrow = new TextView(ctx);
            arrow.setText("›");
            arrow.setTextColor(0xFFFFFFFF);
            arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            arrow.setTypeface(Typeface.DEFAULT_BOLD);
            arrow.setIncludeFontPadding(false);
            pill.addView(arrow);

            label = new TextView(ctx);
            label.setTextColor(0xFFFFFFFF);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            label.setIncludeFontPadding(false);
            label.setSingleLine(true);
            label.setMaxWidth(dp(110));
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-2, -2);
            llp.leftMargin = dp(4);
            pill.addView(label, llp);

            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    log("pill click");
                    jumpBack();
                }
            });
            pill.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    log("pill longClick");
                    openSmallWindow();
                    return true;
                }
            });
            view = pill;
        }

        private void show(String pkg, String name) {
            try {
                pillPkg = pkg;
                pillName = name;
                pillShownAt = System.currentTimeMillis();
                buildView();
                label.setText(name);
                try {
                    android.graphics.drawable.Drawable d = iconOf(pkg);
                    if (d != null) {
                        icon.setImageDrawable(d);
                        icon.setVisibility(View.VISIBLE);
                    } else {
                        icon.setVisibility(View.GONE);
                    }
                } catch (Throwable t) { }
                if (!added) {
                    lp = makeParams();
                    wm.addView(view, lp);
                    added = true;
                }
                view.setVisibility(View.VISIBLE);
                view.setAlpha(1f);
                log("show pill: " + pkg);
                // 到时淡出
                handler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (added && pillPkg != null && System.currentTimeMillis() - pillShownAt >= SHOW_MS) {
                            hide();
                        }
                    }
                }, SHOW_MS);
            } catch (Throwable t) {
                log("show err: " + t);
            }
        }

        private WindowManager.LayoutParams makeParams() {
            // 状态栏那一行：右上角、时间/信号图标的左边
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    2009,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            // 状态栏窗口的坐标：mFrame 是 [0,0][1200,144]（状态栏 inset 144px），
            // 所以“和信号同一行”= 相对屏幕顶 0~144 像素之间。type=2009 窗口以屏幕顶为基准，
            // 直接用 0..144 计算即可（之前用 status_bar_height=144 却按 TOP 对齐到窗口内，才掉到了下面）。
            // 放屏幕正中央、靠右：垂直居中，横向从右边留出一点距离
            p.gravity = Gravity.CENTER_VERTICAL | Gravity.RIGHT;
            p.x = dp(12);
            p.y = 0;
            p.setTitle("BackPill");
            return p;
        }

        private void hide() {
            try {
                if (added && view != null) view.setVisibility(View.GONE);
                pillPkg = null;
                pillName = null;
            } catch (Throwable ignored) {
            }
        }

        private void jumpBack() {
            final String pkg = pillPkg;
            hide();
            if (pkg == null) return;
            log("jump back to " + pkg);
            // 最简：直接 startActivity，走系统默认切换动画
            startTarget(pkg);
        }

        private boolean launching = false;   // 防止重复启动
        private void startTarget(String pkg) {
            if (launching) return;
            launching = true;
            handler.postDelayed(new Runnable() { @Override public void run() { launching = false; } }, 500);
            try {
                Intent it = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (it == null) {
                    it = new Intent(Intent.ACTION_MAIN);
                    it.addCategory(Intent.CATEGORY_LAUNCHER);
                    it.setPackage(pkg);
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                } else {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                }
                ctx.startActivity(it);
            } catch (Throwable t) {
                log("startTarget err: " + t);
            }
        }

        private void openSmallWindow() {
            String pkg = pillPkg;
            hide();
            if (pkg == null) return;
            try {
                log("open small window: " + pkg);
                Intent it = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (it == null) {
                    it = new Intent(Intent.ACTION_MAIN);
                    it.addCategory(Intent.CATEGORY_LAUNCHER);
                    it.setPackage(pkg);
                }
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);

                android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                try {
                    // 系统常量值：WINDOWING_MODE_FREEFORM = 5
                    android.app.ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class)
                            .invoke(opts, 5);
                } catch (Throwable t) { log("setLaunchWindowingMode err: " + t); }
                try {
                    // 照抄网易云音乐小窗的实际状态（本机：mFreeFormScale=0.7，
                    // bounds=Rect(180,284 - 1380,2204) → 1200x1920 = 100%屏宽 x 73.6%屏高）
                    int sw = ctx.getResources().getDisplayMetrics().widthPixels;
                    int sh = ctx.getResources().getDisplayMetrics().heightPixels;
                    int w = sw;                          // 100% 屏宽
                    int h = Math.round(sh * 0.7362f);    // 1920 / 2608
                    int l = 0;
                    int t = Math.round(sh * 0.1089f);    // 284 / 2608
                    android.graphics.Rect bnd = new android.graphics.Rect(l, t, l + w, t + h);
                    android.app.ActivityOptions.class.getMethod("setLaunchBounds", android.graphics.Rect.class)
                            .invoke(opts, bnd);
                    log("small window bounds " + bnd);
                } catch (Throwable t) { log("setLaunchBounds err: " + t); }

                android.os.Bundle b = opts.toBundle();
                try {
                    // MIUI 小窗相关 hint（部分版本用这两个 key）
                    b.putBoolean("miui.intent.extra.FREEFORM", true);
                    b.putBoolean("freeform", true);
                } catch (Throwable ignored) { }
                ctx.startActivity(it, b);
            } catch (Throwable t) {
                log("openSmallWindow err: " + t);
                // 兜底：普通打开
                try {
                    Intent it2 = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (it2 != null) {
                        it2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(it2);
                    }
                } catch (Throwable ignored) { }
            }
        }

        /** 取系统屏幕圆角半径（优先用 WindowInsets.getRoundedCorner）；拿不到就用 fallback */
        private float getScreenCornerRadius(int sw, float fallback) {
            try {
                android.view.WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
                android.view.RoundedCorner rc = wi.getRoundedCorner(
                        android.view.RoundedCorner.POSITION_TOP_LEFT);
                if (rc != null && rc.getRadius() > 0) return rc.getRadius();
            } catch (Throwable ignored) { }
            return fallback;
        }

        private int dp(float v) {
            return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                    ctx.getResources().getDisplayMetrics());
        }
    }
}
