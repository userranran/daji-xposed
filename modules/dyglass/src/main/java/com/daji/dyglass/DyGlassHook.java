package com.daji.dyglass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.Choreographer;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 抖音底部导航栏「液态玻璃」（方案 A）：
 *
 *  目标：抖音首页底部 tab 栏容器（当前版本是混淆类 X.0fOG，父类 FrameLayout，字段
 *        a:String="MainBottomTabViewNew"）。通过公共入口
 *        HomeBottomTabContainerInflateFactory.LIZ(Context) 的返回类型来解析，版本升级也稳。
 *
 *  效果：
 *   1. 底部栏根背景、DuxImageView 背景、卡片的实心底板全部清成透明；
 *   2. 容器裁成圆角并留出四周 margin，变成一块悬浮的「玻璃条」；
 *   3. 容器最底层插入 GlassView：每帧把「宿主背后已经绘制的界面」用 RenderNode 录下来，
 *      再加 RenderEffect 高斯模糊 + 轻微提亮降饱和，画回本层 —— 完全透明 + 实时模糊，
 *      像酷安液态玻璃那样能透出底下滚动的内容；
 *   4. 手指按在底栏上滑动时模糊半径加大，松手缓慢回落（动态反馈）。
 */
public class DyGlassHook implements IXposedHookLoadPackage {

    static volatile int VIDEO_W = 0, VIDEO_H = 0;
    static volatile int omCount = 0;
    static volatile int dbgTick = 0;
    static final java.util.ArrayList<View> SV_LIST = new java.util.ArrayList<>();

    static final String TAG = "DyGlass";
    static final boolean BG_PAINT_ON = false;
    static final String TARGET_PKG = "com.ss.android.ugc.aweme";

    // ---- 可调参数（dp）----
    static final int BLUR_RADIUS_DP = 26;      // 静止时模糊半径
    static final int BLUR_BOOST_DP = 14;       // 按压/滑动时额外增加的模糊
    static final int RADIUS_DP = 30;           // 玻璃条圆角
    static final int MARGIN_DP = 0;           // 玻璃条四周留边

    static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET_PKG.equals(lpparam.packageName)) return;
        log("loaded in " + lpparam.packageName);
        final ClassLoader cl = lpparam.classLoader;
        try {
            hookInflate162f();
        } catch (Throwable t) {
            log("inflate hook err: " + t);
        }
        try {
            hookBottomTabFactory(cl);
        } catch (Throwable t) {
            log("factory hook err: " + t);
        }
        try {
            hookVideoScale(cl);
        } catch (Throwable t) {
            log("video scale hook err: " + t);
        }
        try {
            hookBottomBarInflater(cl);
        } catch (Throwable t) {
            log("inflater hook err: " + t);
        }
        try {
            Class<?> container = findContainerClass(cl);
            if (container != null) {
                log("container class = " + container.getName());
                hookContainer(container);
            } else {
                log("legacy container class not found");
            }
        } catch (Throwable t) {
            log("hook err: " + t);
            XposedBridge.log(t);
        }
    }

    // =====================================================================
    // 视频画面缩放：LX/1PKV.LIZ(vw, vh, viewW, viewH, textureView, mode)
    //   mode="cover" 铺满；"contain" 留黑边。把 contain 改成 cover 实现满屏。
    // =====================================================================
    private static void hookVideoScale(ClassLoader cl) {
        try {
            final Class<?> c = XposedHelpers.findClass("X.1PKV", cl);
            Method target = null;
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals("LIZ") && Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 6
                        && m.getParameterTypes()[0] == int.class
                        && m.getParameterTypes()[5] == String.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) { log("1PKV.LIZ not found"); return; }
            log("hooked 1PKV.LIZ: " + target);
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if ((Integer) param.args[0] > 0 && (Integer) param.args[1] > 0) {
                            param.args[5] = "cover";
                        }
                    } catch (Throwable t) { }
                }
            });
        } catch (Throwable t) {
            log("1PKV not found: " + t);
        }
        try {
            final Class<?> svc = XposedHelpers.findClass("X.1PBA", cl);
            // 强制视频 SurfaceView 撑满全屏（edge-to-edge）：把 setLp 的高度改成整屏高
            XposedBridge.hookAllMethods(svc, "LJI", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        View sv = (View) param.thisObject;
                        synchronized (SV_LIST) {
                            if (!SV_LIST.contains(sv)) {
                                if (SV_LIST.size() > 8) SV_LIST.remove(0);
                                SV_LIST.add(sv);
                            }
                        }
                        ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) param.args[0];
                        if (lp != null) {
                            int sh = targetH(sv);
                            if (lp.height > 0 && lp.height < sh) {
                                log("1PBA LJI force height " + lp.height + " -> " + sh);
                                lp.height = sh;
                            }
                        }
                    } catch (Throwable t) { }
                }
            });
            XposedBridge.hookAllConstructors(svc, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View v = (View) param.thisObject;
                        synchronized (SV_LIST) {
                            if (SV_LIST.size() > 8) SV_LIST.remove(0);
                            SV_LIST.add(v);
                        }
                    } catch (Throwable t) { }
                }
            });
            XposedBridge.hookAllMethods(svc, "setWindowCrop", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        View sv = (View) param.thisObject;
                        synchronized (SV_LIST) {
                            if (!SV_LIST.contains(sv)) {
                                if (SV_LIST.size() > 8) SV_LIST.remove(0);
                                SV_LIST.add(sv);
                            }
                        }
                        expandAncestors(sv);
                        applyCover(sv);
                        Object r = param.args[0];
                        // 把 setWindowCrop 的 displayRect 扩到整个视频区高度，
                        // 否则底部 2416~2560 会被裁掉（底栏后面就是黑的）
                        try {
                            if (r instanceof android.graphics.Rect) {
                                android.graphics.Rect rc = (android.graphics.Rect) r;
                                int th = targetH(sv);
                                if (rc.bottom < th) {
                                    rc.bottom = th;
                                    log("crop expand bottom -> " + th);
                                }
                                if (rc.top > 0 && rc.top < th / 4) rc.top = 0;
                            }
                        } catch (Throwable t) { }
                        android.view.ViewParent pp = sv.getParent();
                        String pinfo = "";
                        if (pp instanceof View) {
                            View pv = (View) pp;
                            pinfo = " parent=" + pv.getClass().getSimpleName() + "(0x" + Integer.toHexString(pv.getId()) + ")"
                                    + pv.getWidth() + "x" + pv.getHeight() + " top=" + pv.getTop()
                                    + " lp=" + (pv.getLayoutParams() == null ? "null" : (pv.getLayoutParams().width + "," + pv.getLayoutParams().height));
                            View up = pv;
                            for (int i = 0; i < 4; i++) {
                                android.view.ViewParent p2 = up.getParent();
                                if (!(p2 instanceof View)) break;
                                up = (View) p2;
                                pinfo += " <- " + up.getClass().getSimpleName() + "(0x" + Integer.toHexString(up.getId()) + ")"
                                        + up.getWidth() + "x" + up.getHeight() + " top=" + up.getTop();
                            }
                        }
                        log("1PBA setWindowCrop " + r + " video=" + VIDEO_W + "x" + VIDEO_H + " view=" + sv.getWidth() + "x" + sv.getHeight()
                                + " top=" + sv.getTop() + " left=" + sv.getLeft()
                                + " scale=" + sv.getScaleX() + "," + sv.getScaleY() + pinfo
                                + " lp=" + (sv.getLayoutParams() == null ? "null" : (sv.getLayoutParams().width + "," + sv.getLayoutParams().height)));
                    } catch (Throwable t) { }
                }
            });
            XposedBridge.hookAllMethods(svc, "setWindowCropNew", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        View sv = (View) param.thisObject;
                        expandAncestors(sv);
                        applyCover(sv);
                        Object rr = param.args[0];
                        if (rr instanceof android.graphics.Rect) {
                            android.graphics.Rect rc = (android.graphics.Rect) rr;
                            int th = targetH(sv);
                            if (rc.bottom < th) rc.bottom = th;
                            if (rc.top > 0 && rc.top < th / 4) rc.top = 0;
                        }
                        log("1PBA setWindowCropNew " + param.args[0] + " view=" + sv.getWidth() + "x" + sv.getHeight()
                                + " scale=" + sv.getScaleX() + "," + sv.getScaleY());
                    } catch (Throwable t) { }
                }
            });
            log("hooked 1PBA crop diag");
            startKeepLoop();
            // (实验结论) 1jXD 的 dim 改 0 会让底栏文字也消失 → 不采用
            // 每次 measure 都把 1PBA 的高度撑到全屏（抖音 layout 会把它改回 2416）
            XposedBridge.hookAllMethods(View.class, "onMeasure", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object o = param.thisObject;
                        if (o == null) return;
                        String cn = o.getClass().getName();
                        if (!cn.equals("X.1PBA")) return;
                        if ((omCount++ % 300) == 0) log("saw 1PBA onMeasure h=" + ((View) o).getMeasuredHeight());
                        View sp = (View) o;
                        int th = targetH(sp);
                        int w = sp.getMeasuredWidth();
                        int h = sp.getMeasuredHeight();
                        if (th > 0 && h < th && w > 0) {
                            XposedHelpers.callMethod(sp, "setMeasuredDimension", new Class[]{int.class, int.class}, w, th);
                            if ((omCount++ % 200) == 0) log("onMeasure force 1PBA " + w + "x" + h + " -> " + w + "x" + th);
                        }
                    } catch (Throwable t) { }
                }
            });
            log("hooked onMeasure for 1PBA");
            try {
                final Class<?> pc = XposedHelpers.findClass("X.1Oc9", cl);
                XposedBridge.hookAllMethods(pc, "getVideoWidth", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try { VIDEO_W = ((Integer) param.getResult()); } catch (Throwable t) { }
                    }
                });
                XposedBridge.hookAllMethods(pc, "getVideoHeight", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try { VIDEO_H = ((Integer) param.getResult()); } catch (Throwable t) { }
                    }
                });
                log("hooked 1Oc9 video size");
                try {
                    final Class<?> pc2 = XposedHelpers.findClass("X.1Oaz", cl);
                    for (String mn : new String[]{"getVideoWidth", "getVideoHeight"}) {
                        XposedBridge.hookAllMethods(pc2, mn, new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    String n = param.method.getName();
                                    int v = (Integer) param.getResult();
                                    if (n.contains("Width")) VIDEO_W = v; else VIDEO_H = v;
                                    synchronized (SV_LIST) {
                                        for (View sv2 : SV_LIST) applyCover(sv2);
                                    }
                                } catch (Throwable t) { }
                            }
                        });
                    }
                    log("hooked 1Oaz video size");
                } catch (Throwable t) { log("1Oaz hook err: " + t); }
            } catch (Throwable t) { log("1Oc9 hook err: " + t); }
        } catch (Throwable t) { log("1PBA hook err: " + t); }
        try {
            final Class<?> k = XposedHelpers.findClass("com.ss.android.ugc.playerkit.videoview.KeepSurfaceTextureView", cl);
            XposedBridge.hookAllConstructors(k, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View tv = (View) param.thisObject;
                        log("KeepSurfaceTextureView created " + tv.getWidth() + "x" + tv.getHeight());
                    } catch (Throwable t) { }
                }
            });
            XposedBridge.hookAllMethods(k, "onSurfaceTextureSizeChanged", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View tv = (View) param.thisObject;
                        log("KSTV sizeChanged " + tv.getWidth() + "x" + tv.getHeight()
                                + " scale=" + tv.getScaleX() + " tx=" + tv.getTranslationX());
                    } catch (Throwable t) { }
                }
            });
            log("hooked KSTV diag");
        } catch (Throwable t) { log("KSTV hook err: " + t); }
    }

    static String descBg(View v) {
        android.graphics.drawable.Drawable d = v.getBackground();
        if (d == null) return "null";
        if (d instanceof android.graphics.drawable.ColorDrawable) {
            try {
                return "Color:0x" + Integer.toHexString(d.getClass().getMethod("getColor").invoke(d) == null ? 0 : (Integer) d.getClass().getMethod("getColor").invoke(d));
            } catch (Throwable t) { return "ColorDrawable?"; }
        }
        return d.getClass().getSimpleName();
    }

    /** 判断当前页面是否是视频页（存在可见 SurfaceView） */
    static boolean hasSurfaceView(View v) {
        try {
            View root = v.getRootView();
            return findSV(root) != null;
        } catch (Throwable t) { return false; }
    }
    static View findSV(View v) {
        if (v instanceof android.view.SurfaceView) {
            if (v.getVisibility() == View.VISIBLE && v.getWidth() > 0) return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findSV(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    static boolean keepLoopStarted = false;
    static void startKeepLoop() {
        if (keepLoopStarted) return;
        keepLoopStarted = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    synchronized (SV_LIST) {
                        for (int i = SV_LIST.size() - 1; i >= 0; i--) {
                            View sv = SV_LIST.get(i);
                            if (sv == null || sv.getParent() == null) { SV_LIST.remove(i); continue; }
                            if (sv.getHeight() <= 0) continue;
                            expandAncestors(sv);
                            int th = targetH(sv);
                            if (th > 0 && sv.getHeight() < th) {
                                try {
                                    // 抖音每次 layout 都会把视频 view 压回 2416，这里直接强制重新 layout 到全屏高
                                    sv.layout(sv.getLeft(), sv.getTop(), sv.getRight(), sv.getTop() + th);
                                } catch (Throwable t) { }
                            }
                            applyCover(sv);
                            // windowCrop 没被抖音刷新的话，底部 2414 以下会被它裁掉 → 主动刷新到整屏
                            if (sv.getHeight() >= th) {
                                try {
                                    XposedHelpers.callMethod(sv, "setWindowCropNew",
                                            new Class[]{android.graphics.Rect.class},
                                            new android.graphics.Rect(0, 0, sv.getWidth(), th));
                                } catch (Throwable t) { }
                            }
                            if (dbgTick++ % 5 == 0) log("dbg 1PBA " + sv.getWidth() + "x" + sv.getHeight()
                                    + " top=" + sv.getTop() + " scale=" + sv.getScaleX()
                                    + " crop?");
                        }
                    }
                } catch (Throwable t) { }
                h.postDelayed(this, 1000);
            }
        }, 1000);
        log("keep loop started");
    }

    static int targetH(View v) {
        int sh = v.getResources().getDisplayMetrics().heightPixels;
        try {
            int rh = v.getRootView().getHeight();
            if (rh > sh) sh = rh;   // root 高通常 = 整屏内容高(2560~2608)
            android.util.DisplayMetrics real = new android.util.DisplayMetrics();
            final android.view.Display d = v.getDisplay();
            if (d != null) {
                d.getRealMetrics(real);
                if (real.heightPixels > sh) sh = real.heightPixels;  // 整屏 2608
            }
            if (sh < 2608) sh = 2608;   // 兜底：本机 1200x2608（含状态栏/导航条）
        } catch (Throwable t) { }
        return sh;
    }

    /** 硬填满（cover）：把视频画面放大到铺满整个 view，多余的裁掉 */
    static void applyCover(View sv) {
        try {
            if (VIDEO_W <= 0 || VIDEO_H <= 0) return;
            int th = targetH(sv);
            if (sv.getHeight() < th) {
                ViewGroup.LayoutParams lp = sv.getLayoutParams();
                if (lp != null && lp.height < th) {
                    lp.height = th;
                    sv.requestLayout();
                    log("applyCover force h " + sv.getHeight() + " -> " + th);
                }
            }
            // 1PBA 因为被居中而 top<0（如 -97），底边到不了屏幕底 → 用 translationY 补回来
            if (sv.getTop() < 0) {
                float want = -sv.getTop() - sv.getTranslationY() + sv.getTranslationY();
                float tx = -sv.getTop();
                if (Math.abs(sv.getTranslationY() - tx) > 0.5f) {
                    sv.setTranslationY(tx);
                    log("applyCover fixTop " + sv.getTop() + " -> ty=" + tx);
                }
            }
            int vw = sv.getWidth(), vh = sv.getHeight();
            if (vw <= 0 || vh <= 0) return;
            // 按比例铺满（contain 时画面宽 = vw，高 = vw*H/W）→ 要 cover 的缩放
            float containH = (float) vw * VIDEO_H / VIDEO_W;
            float scale = vh / containH;
            float want = Math.max(scale, 1f);
            if (Math.abs(sv.getScaleX() - want) > 0.0005f || Math.abs(sv.getScaleY() - want) > 0.0005f) {
                sv.setScaleX(want);
                sv.setScaleY(want);
                log("applyCover video=" + VIDEO_W + "x" + VIDEO_H + " view=" + vw + "x" + vh + " scale=" + want);
            }
        } catch (Throwable t) { log("applyCover err: " + t); }
    }

    /** 把视频的父链（VideoPinchViewContainer / VideoViewHolderRootView / RTViewPager）撑到全屏高度 */
    static void expandAncestors(View sv) {
        try {
            // 目标高度：父链上「容器本身」的高度（如 DisallowInterceptRelativeLayout 2560），
            // 这样既铺满屏幕内容区又不超过窗口。
            int sh = sv.getRootView().getHeight();
            {
                android.view.ViewParent up = sv.getParent();
                View last = null;
                for (int i = 0; i < 8 && up instanceof View; i++) {
                    last = (View) up;
                    up = last.getParent();
                }
                if (up instanceof View && last != null && last.getHeight() > 0 && last.getHeight() < sh) {
                    sh = last.getHeight();
                }
            }
            android.view.ViewParent pp = sv.getParent();
            for (int i = 0; i < 3 && pp instanceof View; i++) {
                View v = (View) pp;
                if (v.getHeight() < sh) {
                    ViewGroup.LayoutParams lp = v.getLayoutParams();
                    if (lp != null && lp.height != sh) {
                        lp.height = sh;
                        v.requestLayout();
                        log("expand " + v.getClass().getSimpleName() + " " + v.getHeight() + " -> " + sh);
                    }
                }
                // top<0（被居中/偏移推上去）时，用 translationY 抵消，让视频容器贴住顶部
                if (v.getTop() < 0 && v.getTranslationY() == 0f) {
                    v.setTranslationY(-v.getTop());
                    log("fixTop " + v.getClass().getSimpleName() + " top=" + v.getTop() + " -> ty=" + v.getTranslationY());
                }
                pp = v.getParent();
            }
        } catch (Throwable t) { log("expandAncestors err: " + t); }
    }

    // =====================================================================
    // 当前版本底部栏的真正工厂：HomeBottomTabContainerInflateFactory.LIZ(Context) -> LX/0fOG
    // 注意：0fOG 没有自己的构造器（new 后直接调 FrameLayout.<init>），hook <init> 无效。
    // =====================================================================
    private static void hookBottomTabFactory(ClassLoader cl) {
        final Class<?> f;
        try {
            f = XposedHelpers.findClass(
                    "com.ss.android.ugc.aweme.homepage.tab.bottom.ui.tabbar.container.inflate.HomeBottomTabContainerInflateFactory", cl);
        } catch (Throwable t) {
            log("BottomTabInflateFactory not found: " + t);
            return;
        }
        Method target = null;
        for (Method m : f.getDeclaredMethods()) {
            if (m.getName().equals("LIZ") && Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == Context.class
                    && View.class.isAssignableFrom(m.getReturnType())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("BottomTabInflateFactory.LIZ not found");
            return;
        }
        log("hooked factory LIZ: " + target);
        XposedBridge.hookMethod(target, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    View v = (View) param.getResult();
                    if (v == null) { log("factory LIZ -> null"); return; }
                    log("factory LIZ -> " + v.getClass().getName() + " w=" + v.getWidth() + " h=" + v.getHeight());
                    Glass.attach(v);
                } catch (Throwable t) {
                    log("factory LIZ after err: " + t);
                }
            }
        });
    }

    // =====================================================================
    // 直接监控 LayoutInflater：当 inflate 的 layout 是 0x7f0d162f（底部栏 zbi.xml）时抓根 View
    // =====================================================================
    static final int LAYOUT_BOTTOM_BAR = 0x7f0d162f;

    private static void hookInflate162f() {
        try {
            XposedBridge.hookAllMethods(LayoutInflater.class, "inflate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (!(r instanceof View)) return;
                        Object[] args = param.args;
                        // inflate(int resource, ViewGroup root, boolean attachToRoot)
                        if (args.length >= 1 && args[0] instanceof Integer
                                && ((Integer) args[0]) == LAYOUT_BOTTOM_BAR) {
                            View v = (View) r;
                            log("inflate 162f -> " + v.getClass().getName());
                            Glass.attachBottomBar(v);
                        }
                    } catch (Throwable t) {
                        log("inflate hook err: " + t);
                    }
                }
            });
            log("hooked LayoutInflater.inflate");
        } catch (Throwable t) {
            log("hook inflate fail: " + t);
        }
    }

    // =====================================================================
    // 当前版本底部栏 inflater：LX/04hc.LIZ(Context, ViewGroup, boolean) -> 底部栏根 View
    // =====================================================================
    private static void hookBottomBarInflater(ClassLoader cl) {
        final Class<?> c;
        try {
            c = XposedHelpers.findClass("X.04hc", cl);
        } catch (Throwable t) {
            log("X.04hc not found: " + t);
            return;
        }
        Method target = null;
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals("LIZ") && !Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 3
                    && m.getParameterTypes()[0] == Context.class
                    && ViewGroup.class.isAssignableFrom(m.getParameterTypes()[1])
                    && m.getParameterTypes()[2] == boolean.class
                    && View.class.isAssignableFrom(m.getReturnType())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("X.04hc.LIZ not found");
            return;
        }
        log("hooked 04hc.LIZ: " + target);
        XposedBridge.hookMethod(target, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    View root = (View) param.getResult();
                    if (root == null) { log("04hc.LIZ returned null"); return; }
                    log("04hc.LIZ returned " + root.getClass().getName() + " id=" + Integer.toHexString(root.getId()));
                    Glass.attachBottomBar(root);
                } catch (Throwable t) {
                    log("04hc.LIZ after err: " + t);
                }
            }
        });
    }

    // =====================================================================
    // 类解析
    // =====================================================================

    private static Class<?> findContainerClass(ClassLoader cl) {
        try {
            Class<?> f = XposedHelpers.findClass(
                    "com.ss.android.ugc.aweme.homepage.tab.bottom.ui.tabbar.container.inflate.HomeBottomTabContainerInflateFactory", cl);
            for (Method m : f.getDeclaredMethods()) {
                if (m.getName().equals("LIZ") && Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == Context.class
                        && View.class.isAssignableFrom(m.getReturnType())) {
                    log("resolved via InflateFactory.LIZ -> " + m.getReturnType().getName());
                    return m.getReturnType();
                }
            }
        } catch (Throwable t) {
            log("InflateFactory resolve fail: " + t);
        }
        try {
            Class<?> c = XposedHelpers.findClass("X.0fOG", cl);
            if (c != null && View.class.isAssignableFrom(c)) {
                log("resolved via X.0fOG");
                return c;
            }
        } catch (Throwable t) {
            log("X.0fOG resolve fail: " + t);
        }
        return null;
    }

    // =====================================================================
    // Hook
    // =====================================================================

    private static void hookContainer(Class<?> cls) {
        // 1) 构造器后装玻璃
        try {
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View v = (View) param.thisObject;
                        log("ctor after: " + v.getClass().getName() + " w=" + v.getWidth() + " h=" + v.getHeight());
                        Glass.attach(v);
                    } catch (Throwable t) {
                        log("ctor hook err: " + t);
                    }
                }
            });
            log("hooked " + cls.getSimpleName() + ".<init>");
        } catch (Throwable t) {
            log("ctor hook fail: " + t);
        }

        // 2) 拦掉所有「设置背景」的入口 → 保持透明
        hookSetBackground(cls, "setBackground", new Class[]{Drawable.class});
        hookSetBackground(cls, "setBackgroundDrawable", new Class[]{Drawable.class});
        hookSetBackground(cls, "setBackgroundColor", new Class[]{int.class});
        hookSetBackground(cls, "setBackgroundResource", new Class[]{int.class});

        // 3) mask 层保持透明（抖音会在切换 tab 时用 mask 做渐变底色）
        hookMask(cls, "setMaskAlpha", new Class[]{float.class});
        hookMask(cls, "setMaskBackground", new Class[]{int.class});

        // 4) 可见性变化时同步玻璃状态
        hookVisibility(cls, "setVisibility", new Class[]{int.class});
        hookVisibility(cls, "onVisibilityChanged", new Class[]{View.class, int.class});
    }

    private static void hookSetBackground(Class<?> cls, String name, Class<?>[] params) {
        try {
            Method m = findMethodInHierarchy(cls, name, params);
            if (m == null) { log("no method " + name); return; }
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        View self = (View) param.thisObject;
                        param.setResult(null);
                        Glass.onBackgroundAttempt(self);
                    } catch (Throwable t) {
                        log("hook " + name + " err: " + t);
                    }
                }
            });
            log("hooked " + cls.getSimpleName() + "." + name);
        } catch (Throwable t) {
            log("hook " + name + " fail: " + t);
        }
    }

    private static void hookMask(Class<?> cls, String name, Class<?>[] params) {
        try {
            Method m = findMethodInHierarchy(cls, name, params);
            if (m == null) { log("no method " + name); return; }
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(null);
                    try {
                        Glass g = Glass.of((View) param.thisObject);
                        if (g != null) g.postSync();
                    } catch (Throwable ignored) { }
                }
            });
            log("hooked " + cls.getSimpleName() + "." + name);
        } catch (Throwable t) {
            log("hook " + name + " fail: " + t);
        }
    }

    private static void hookVisibility(Class<?> cls, String name, Class<?>[] params) {
        try {
            Method m = findMethodInHierarchy(cls, name, params);
            if (m == null) return;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        final Glass g = Glass.of((View) param.thisObject);
                        if (g != null) g.postSync();
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            log("hook " + name + " fail: " + t);
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>[] params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                if (!Modifier.isAbstract(m.getModifiers())) return m;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    // =====================================================================
    // 玻璃管理
    // =====================================================================

    static final class Glass {
        static final WeakHashMap<View, Glass> MAP = new WeakHashMap<>();
        static Glass of(View v) { return MAP.get(v); }

        final View host;
        GlassView glass;
        boolean installed;
        boolean isBottomBar;
        boolean dumped;
        boolean bgDumped;

        Glass(View host) { this.host = host; }

        static void attach(View host) {
            synchronized (MAP) {
                if (MAP.containsKey(host)) return;
                Glass g = new Glass(host);
                MAP.put(host, g);
                g.install();
            }
        }

        /** 当前版本：传入底部栏根（AwemeFragmentTabHost），找里面的底板容器装玻璃 */
        static void attachBottomBar(final View root) {
            // 底部栏里实际承载 tab 的容器是 SupportSeekBarFrameLayout(0x7f0a747c)，
            // 其父的是 AwemeFragmentTabHost(0x7f0a74ad)。
            final View host = findViewByResName(root, "com.ss.android.ugc.aweme.feed.ui.seekbar.SupportSeekBarFrameLayout");
            final View bar = host != null ? host : root;
            log("attachBottomBar root=" + root.getClass().getSimpleName()
                    + " host=" + (host == null ? "null" : host.getClass().getSimpleName())
                    + " w=" + bar.getWidth() + " h=" + bar.getHeight());
            // 等它 attach 且有尺寸
            bar.post(new Runnable() {
                @Override public void run() {
                    try {
                        synchronized (MAP) {
                            if (MAP.containsKey(bar)) return;
                            Glass g = new Glass(bar);
                            MAP.put(bar, g);
                            g.isBottomBar = true;
                            g.install();
                            g.dumpTree(root, 0);
                        }
                    } catch (Throwable t) {
                        log("attachBottomBar post err: " + t);
                    }
                }
            });
        }

        static View findViewByResName(View v, String clsName) {
            if (v == null) return null;
            if (v.getClass().getName().equals(clsName)) return v;
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View r = findViewByResName(vg.getChildAt(i), clsName);
                    if (r != null) return r;
                }
            }
            return null;
        }

        /** 抖音随时会把背景设回来（切 tab / 深浅色），每次设置后立刻重置透明并刷新 */
        static void onBackgroundAttempt(View host) {
            final Glass g = of(host);
            if (g == null) return;
            g.host.post(new Runnable() {
                @Override public void run() { g.postSync(); }
            });
        }

        void install() {
            if (installed) return;
            installed = true;
            makeTransparent();
            host.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    ensureGlass();
                }
            });
            host.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() { ensureGlass(); }
            });
            ensureGlass();
        }

        void postSync() {
            host.post(new Runnable() {
                @Override public void run() {
                    makeTransparent();
                    ensureGlass();
                    if (glass != null) glass.setActive(host.getVisibility() == View.VISIBLE);
                }
            });
        }

        /** 把抖音自己画的实心背景全部清掉 */
        boolean childBgDumped;
        void dumpChildBg(ViewGroup vg, int depth) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c.getBackground() != null || depth <= 3) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < depth; k++) sb.append(".");
                    sb.append(c.getClass().getSimpleName()).append("(0x").append(Integer.toHexString(c.getId()))
                      .append(") ").append(c.getWidth()).append("x").append(c.getHeight()).append("@").append(c.getTop())
                      .append(" bg=").append(descBg(c))
                      .append(" v=").append(c.getVisibility()).append(" a=").append(c.getAlpha());
                    log("CH " + sb);
                }
                if (c instanceof ViewGroup && depth < 5) dumpChildBg((ViewGroup) c, depth + 1);
            }
        }

        void clearParentChain() {
            try {
                android.view.ViewParent p = host.getParent();
                for (int i = 0; i < 4 && p instanceof ViewGroup; i++) {
                    ViewGroup pv = (ViewGroup) p;
                    try { pv.setBackground(null); } catch (Throwable ignored) { }
                    clearDeep(pv);
                    p = pv.getParent();
                }
            } catch (Throwable t) { log("clearParentChain err: " + t); }
        }

        void makeTransparent() {
            try {
                host.setBackground(null);
                if (host instanceof ViewGroup) clearChildBackgrounds((ViewGroup) host);
                // 往上找 1~3 层（0fOG 的父级 MainBottomTabContainer / ProTouchDelegateFrameLayout），
                // 把它们及其子树里的实心背景（VisibilityControlledView 的 #1e161823 等）也清成透明
                android.view.ViewParent p = host.getParent();
                for (int i = 0; i < 4 && p instanceof ViewGroup; i++) {
                    ViewGroup pv = (ViewGroup) p;
                    try { pv.setBackground(null); } catch (Throwable ignored) { }
                    clearDeep(pv);
                    p = pv.getParent();
                }
                if (isBottomBar) {
                    // 底栏里的 VisibilityControlledView 等实心底板也清掉
                    if (host instanceof ViewGroup) clearDeep((ViewGroup) host);
                }
                try {
                    Object f = XposedHelpers.getObjectField(host, "f");
                    if (f instanceof View) {
                        View m = (View) f;
                        m.setAlpha(0f);
                        m.setBackground(null);
                        m.setVisibility(View.GONE);
                    }
                } catch (Throwable ignored) { }
            } catch (Throwable t) {
                log("makeTransparent err: " + t);
            }
        }

        private void clearDeep(ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c == glass) continue;
                try { c.setBackground(null); } catch (Throwable ignored) { }
                if (c instanceof ViewGroup) clearDeep((ViewGroup) c);
            }
        }

        private void clearChildBackgrounds(ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c == glass) continue;
                try { c.setBackground(null); } catch (Throwable ignored) { }
                if (c.getClass().getName().contains("DuxImageView")) {
                    try { c.setBackground(null); } catch (Throwable ignored) { }
                }
                if (c instanceof ViewGroup) clearChildBackgrounds((ViewGroup) c);
            }
        }

        static int feedDumped = 0;
        void dumpFeed(View v, int depth) {
            if (feedDumped > 120 || depth > 14) return;
            feedDumped++;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < depth; i++) sb.append(" ");
            String id = v.getId() == View.NO_ID ? "-" : ("0x" + Integer.toHexString(v.getId()));
            sb.append(v.getClass().getSimpleName()).append(" id=").append(id)
              .append(" ").append(v.getLeft()).append(",").append(v.getTop())
              .append(" ").append(v.getWidth()).append("x").append(v.getHeight())
              .append(" v=").append(v.getVisibility())
              .append(" bg=").append(v.getBackground() == null ? "null" : v.getBackground().getClass().getSimpleName());
            log("FEED " + sb);
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) dumpFeed(vg.getChildAt(i), depth + 1);
            }
        }

        void dumpTree(View v, int depth) {
            if (dumped || depth > 8) return;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < depth; i++) sb.append("  ");
            String id = v.getId() == View.NO_ID ? "-" : ("0x" + Integer.toHexString(v.getId()));
            sb.append(v.getClass().getSimpleName()).append(" id=").append(id)
              .append(" ").append(v.getWidth()).append("x").append(v.getHeight())
              .append(" v=").append(v.getVisibility())
              .append(" bg=").append(v.getBackground() == null ? "null" : v.getBackground().getClass().getSimpleName());
            log("TREE " + sb);
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) dumpTree(vg.getChildAt(i), depth + 1);
            }
            if (depth == 0) dumped = true;
        }

        void dumpUp() {
            if (dumpedUp) return;
            dumpedUp = true;
            try {
                StringBuilder sb = new StringBuilder();
                View cur = host;
                for (int i = 0; i < 12 && cur != null; i++) {
                    String id = cur.getId() == View.NO_ID ? "-" : ("0x" + Integer.toHexString(cur.getId()));
                    sb.append(i == 0 ? "" : " <- ")
                      .append(cur.getClass().getSimpleName()).append("(id=").append(id)
                      .append(",").append(cur.getWidth()).append("x").append(cur.getHeight())
                      .append(",y=").append(cur.getTop())
                      .append(")");
                    Object p = cur.getParent();
                    cur = (p instanceof View) ? (View) p : null;
                }
                log("UP " + sb);
            } catch (Throwable t) { log("dumpUp err: " + t); }
        }
        boolean dumpedUp;

        void ensureGlass() {
            if (!(host instanceof ViewGroup)) return;
            if (glass != null && glass.getParent() == host) return;
            if (host.getWidth() <= 0 || host.getHeight() <= 0) {
                log("ensureGlass wait size " + host.getWidth() + "x" + host.getHeight() + " v=" + host.getVisibility());
                return;
            }
            try {
                Context ctx = host.getContext();
                float dp = ctx.getResources().getDisplayMetrics().density;
                glass = new GlassView(ctx, host);
                ((ViewGroup) host).addView(glass, 0, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                host.setClipToOutline(true);
                host.setOutlineProvider(new RoundOutline(Math.round(RADIUS_DP * dp)));
                ViewGroup.LayoutParams lp = host.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    int m = Math.round(MARGIN_DP * dp);
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    if (mlp.leftMargin != m || mlp.rightMargin != m || mlp.bottomMargin != m) {
                        mlp.leftMargin = m; mlp.rightMargin = m; mlp.bottomMargin = m;
                        host.setLayoutParams(mlp);
                    }
                }
                host.setLayerType(View.LAYER_TYPE_NONE, null);
                glass.setActive(host.getVisibility() == View.VISIBLE);
                log("glass installed: " + host.getClass().getName() + " " + host.getWidth() + "x" + host.getHeight());
                // 此时 0fOG 已插入父链，再清一遍所有底栏容器的背景（包括 0x7f0ad4f8 #ff111111）
                clearParentChain();
                host.post(new Runnable() {
                    @Override public void run() {
                        clearParentChain();
                    }
                });
                // (调试 dump 已关闭)
                host.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            View cur = host;
                            for (int i = 0; i < 10 && cur != null; i++) {
                                // if (cur.getId() == 0x7f0acc69) { dumpFeed(cur, 0); break; }
                                Object pp = cur.getParent();
                                cur = (pp instanceof View) ? (View) pp : null;
                            }
                        } catch (Throwable t) { log("dumpFeed err: " + t); }
                    }
                }, 4000);
            } catch (Throwable t) {
                log("ensureGlass err: " + t);
            }
        }
    }

    static final class RoundOutline extends ViewOutlineProvider {
        final int radius;
        RoundOutline(int radius) { this.radius = radius; }
        @Override public void getOutline(View view, Outline outline) {
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            outline.setAlpha(1f);
        }
    }

    // =====================================================================
    // 玻璃层
    // =====================================================================

    static final class GlassView extends View {
        final View host;
        final float density;
        final float baseBlurPx;
        final float boostPx;
        RenderNode node;
        RenderEffect effect;
        float curBoost;
        float targetBoost;
        boolean active;
        boolean attached;
        int w, h;
        long frame;
        int bgColor;
        final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        final Choreographer.FrameCallback cb = new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                frame++;
                if (!active || !attached) return;
                if (Math.abs(curBoost - targetBoost) > 0.01f) {
                    curBoost += (targetBoost - curBoost) * 0.25f;
                    invalidate();
                } else if (curBoost != targetBoost) {
                    curBoost = targetBoost;
                    invalidate();
                }
                Choreographer.getInstance().postFrameCallback(this);
            }
        };

        GlassView(Context ctx, View host) {
            super(ctx);
            this.host = host;
            density = ctx.getResources().getDisplayMetrics().density;
            baseBlurPx = BLUR_RADIUS_DP * density;
            boostPx = BLUR_BOOST_DP * density;
            setWillNotDraw(false);
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
            setClickable(false);
            setFocusable(false);
            // 半透明很淡的底色（让文字有对比），几乎全透明
            bgColor = 0x14000000;
            bgPaint.setColor(bgColor);
        }

        void setActive(boolean on) {
            active = on;
            if (on && attached) {
                Choreographer.getInstance().postFrameCallback(cb);
                invalidate();
            } else if (!on) {
                Choreographer.getInstance().removeFrameCallback(cb);
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            if (active) Choreographer.getInstance().postFrameCallback(cb);
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            attached = false;
            Choreographer.getInstance().removeFrameCallback(cb);
            if (node != null) { node.discardDisplayList(); node = null; }
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            this.w = w; this.h = h;
            if (node != null) { node.discardDisplayList(); node.setPosition(0, 0, w, h); }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            // 不拦截 tab 点击，只旁观触摸做模糊反馈
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                targetBoost = 1f;
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                targetBoost = 0f;
            }
            return false;
        }

        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            onTouchEvent(e);
            return false;
        }

        @Override protected void onDraw(Canvas canvas) {
            if (w <= 0 || h <= 0) return;
            if (node == null) {
                node = new RenderNode("dyglass");
                node.setPosition(0, 0, w, h);
            }
            float blur = baseBlurPx + boostPx * curBoost;
            if (effect == null || lastBlur != blur) {
                lastBlur = blur;
                RenderEffect b = RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP);
                float[] m = colorMatrix();
                ColorMatrixColorFilter cf = new ColorMatrixColorFilter(m);
                // 先调色再模糊（顺序无所谓，链式）
                effect = RenderEffect.createColorFilterEffect(cf, b);
                if (node != null) node.setRenderEffect(effect);
            }
            boolean drawBackdrop = true;
            boolean hasSV = hasSurfaceView(host);
            if (frame % 120 == 0) log("onDraw hasSV=" + hasSV + " f=" + frame);
            if (drawBackdrop && !hasSV) {
                boolean ok = recordBackdrop();
                if (ok) canvas.drawRenderNode(node);
            }
            // 视频页：SurfaceView 不在 View 树绘制里，录到的内容是黑的 → 不画，
            // 让视频画面直接透出来（底栏就是全透明玻璃）
            // 实验：不画底栏自己的任何东西，看黑条是否消失
            if (BG_PAINT_ON) canvas.drawRect(0, 0, w, h, bgPaint);
        }
        float lastBlur = -1f;

        float[] colorMatrix() {
            // 轻微提亮 + 饱和度 0.9
            float s = 0.9f;
            float inv = 1f - s;
            float lr = 0.2126f, lg = 0.7152f, lb = 0.0722f;
            float boost = 1.05f;
            return new float[]{
                    boost * (lr + s + inv * lr), boost * (lg + inv * lg), boost * (lb + inv * lb), 0, 4f,
                    boost * (lr + inv * lr), boost * (lg + s + inv * lg), boost * (lb + inv * lb), 0, 4f,
                    boost * (lr + inv * lr), boost * (lg + inv * lg), boost * (lb + s + inv * lb), 0, 4f,
                    0, 0, 0, 1, 0
            };
        }

        /** 把宿主背后已经画好的界面录进 RenderNode（宿主和本层临时不可见） */
        private boolean recordBackdrop() {
            try {
                Canvas c = node.beginRecording();
                int[] loc = new int[2];
                host.getLocationInWindow(loc);
                View root = host.getRootView();
                int hv = host.getVisibility();
                boolean selfVisible = getVisibility() == View.VISIBLE;
                host.setVisibility(View.INVISIBLE);
                setVisibility(View.INVISIBLE);
                try {
                    c.save();
                    c.translate(-loc[0], -loc[1]);
                    root.draw(c);
                    c.restore();
                } finally {
                    host.setVisibility(hv);
                    setVisibility(selfVisible ? View.VISIBLE : View.INVISIBLE);
                }
                node.endRecording();
                return true;
            } catch (Throwable t) {
                if (frame % 300 == 0) log("recordBackdrop err: " + t);
                try { node.endRecording(); } catch (Throwable ignored) { }
                return false;
            }
        }
    }
}
