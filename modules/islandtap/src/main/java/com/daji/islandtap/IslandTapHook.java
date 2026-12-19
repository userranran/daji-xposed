package com.daji.islandtap;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 灵动岛手势调整（HyperOS 3 / Android 16）：
 *   单击 → 直接进 App（原生是「展开」）
 *   长按 → 展开岛（原生是「拖拽/分享」）
 *
 * 实现思路：
 *   1) 不拦截原生的点击/长按流程，只把「单击」最终调用的 onIslandClick() 覆盖成打开 App：
 *      原生 onIslandClick() 在岛处于 SmallIsland/BigIsland 状态时走 setUserExpanded(true) 展开；
 *      我们改为调用 DynamicIslandWindowView.getCurrentSmallIslandState()... 的 handleOpenApp(StatusBarNotification)
 *      （即原生展开态点一下的“打开 App”逻辑），并补上展开态点击同样的收尾。
 *   2) 长按：原生 DynamicIslandTouchInteractor.performLongClick() 只做拖拽/分享。
 *      在它处理前把「展开请求」做掉：调用 onIslandClick()（此时它已被 1) 改成打开 App，所以要
 *      在 performLongClick 里直接调用原生的展开入口 setUserExpanded(true) + ClickDynamicIsland 事件）。
 *
 * 兜底：如果原生里没有 performLongClick 钩到，就自己在灵动岛窗口上挂 OnLongClickListener。
 */
public class IslandTapHook implements IXposedHookLoadPackage {

    private static final String TAG = "IslandTap";
    private static final String PLUGIN_PKG = "miui.systemui.plugin";
    private static final String CLS_CONTENT_VIEW = "miui.systemui.dynamicisland.window.content.DynamicIslandContentView";
    private static final String CLS_WINDOW_VIEW = "miui.systemui.dynamicisland.window.DynamicIslandWindowView";
    private static final String CLS_TOUCH = "miui.systemui.dynamicisland.touch.domain.interactor.DynamicIslandTouchInteractor";
    private static final String CLS_EVENT_COORD = "miui.systemui.dynamicisland.event.DynamicIslandEventCoordinator";
    private static final String CLS_EVENT_CLICK =
            "miui.systemui.dynamicisland.event.DynamicIslandEvent$ClickDynamicIsland";

    static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if ("tv.danmaku.bili".equals(lpparam.packageName)) {
            hookBili(lpparam.classLoader);
            return;
        }
        if (!"com.android.systemui".equals(lpparam.packageName)) return;
        log("loaded in " + lpparam.packageName);
        hookBiliReceiver(lpparam.classLoader);

        // 插件 ClassLoader（灵动岛 UI 在 miui.systemui.plugin 里）
        try {
            Class<?> lambda = XposedHelpers.findClassIfExists(
                    "com.android.systemui.shared.plugins.PluginInstance$Factory$$ExternalSyntheticLambda0",
                    lpparam.classLoader);
            if (lambda != null) {
                XposedBridge.hookAllMethods(lambda, "get", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object r = param.getResult();
                        if (r instanceof ClassLoader) tryHookPlugin((ClassLoader) r);
                    }
                });
            }
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (sHooked) return;
                    if (!CLS_CONTENT_VIEW.equals(param.args[0])) return;
                    Object r = param.getResult();
                    if (r instanceof Class<?>) tryHookPlugin(((Class<?>) r).getClassLoader());
                }
            });
        } catch (Throwable t) {
            log("hook plugin loader err: " + t);
        }
    }

    private static volatile boolean sHooked = false;

    private static synchronized void tryHookPlugin(ClassLoader cl) {
        if (sHooked || cl == null) return;
        try {
            Class.forName(CLS_CONTENT_VIEW, false, cl);
        } catch (Throwable t) {
            return;
        }
        sHooked = true;
        log("island plugin classloader found");
        try {
            hookContentView(cl);
        } catch (Throwable t) {
            log("hook content view err: " + t);
        }
        try {
            hookTouchInteractor(cl);
        } catch (Throwable t) {
            log("hook touch interactor err: " + t);
        }
        try {
            hookWindowView(cl);
        } catch (Throwable t) {
            log("hook window view err: " + t);
        }
    }

    // ------------------------------------------------------------------
    // 1) 单击：onIslandClick() → 改成“直接进 App”
    // ------------------------------------------------------------------
    private static void hookContentView(ClassLoader cl) {
        final Class<?> cls = XposedHelpers.findClassIfExists(CLS_CONTENT_VIEW, cl);
        if (cls == null) {
            log("DynamicIslandContentView not found");
            return;
        }
        XposedBridge.hookAllMethods(cls, "onIslandClick", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (openAppInsteadOfExpand(param.thisObject)) {
                        param.setResult(null);
                    }
                } catch (Throwable t) {
                    log("onIslandClick err: " + t);
                }
            }
        });
        log("hooked DynamicIslandContentView.onIslandClick");
    }

    /**
     * 返回 true 表示“已经用打开 App 取代了原生行为”，调用方不要再执行原方法。
     * 只有在岛处于 小岛/大岛 状态（原生会“展开”）时才替换；其它状态（已展开、一次性岛等）保持原生。
     */
    private static boolean openAppInsteadOfExpand(Object contentView) {
        if (!(contentView instanceof View)) return false;
        View v = (View) contentView;
        Object state = null;
        try {
            state = XposedHelpers.callMethod(v, "getState");
        } catch (Throwable ignored) {
        }
        if (state == null) return false;
        String sn = state.getClass().getName();
        boolean collapseState = sn.endsWith("$SmallIsland") || sn.endsWith("$BigIsland");
        if (!collapseState) return false;

        try {
            // 原生展开态点击的完整逻辑：handleOpenApp(sbn)
            Object sbn = sbnOf(v);
            Method m = v.getClass().getDeclaredMethod("handleOpenApp",
                    Class.forName("android.service.notification.StatusBarNotification"));
            m.setAccessible(true);
            m.invoke(v, sbn);
            log("tap -> open app (state=" + sn + ")");
            return true;
        } catch (Throwable t) {
            log("openAppInsteadOfExpand err: " + t);
        }
        return false;
    }

    private static Object sbnOf(View contentView) {
        try {
            Object data = XposedHelpers.callMethod(contentView, "getCurrentIslandData");
            if (data == null) return null;
            Object ex = XposedHelpers.callMethod(data, "getExtras");
            if (ex instanceof Bundle) {
                return ((Bundle) ex).getParcelable("miui.sbn");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 1.5) 已展开（大卡）长按：原生 performLongClick 在 downInExpanded 时直接 return，
    //      这里把“展开状态长按”也送进原始的长按流程（onLongPress → 拖拽/分享）。
    // ------------------------------------------------------------------
    private static volatile Runnable sPendingLongPress;
    private static volatile Object sPendingInteractor;
    private static final long LONG_PRESS_MS = 1000L;
    private static volatile Handler sMainHandler;

    private static Handler mainHandler() {
        if (sMainHandler == null) sMainHandler = new Handler(Looper.getMainLooper());
        return sMainHandler;
    }

    /** 大卡长按 2.5 秒才触发拖拽分享；抬手/取消时丢掉。 */
    private static void scheduleExpandedLongPress(Object interactor, Object windowView) {
        cancelPendingLongPress();
        final Object it = interactor;
        final Object wv = windowView;
        Runnable r = new Runnable() {
            @Override public void run() {
                // 只有还按着才触发
                try {
                    if (!boolField(it, "downInExpanded")) return;
                } catch (Throwable ignored) {
                }
                sPendingLongPress = null;
                sPendingInteractor = null;
                triggerNativeLongPress(it, wv);
            }
        };
        sPendingLongPress = r;
        sPendingInteractor = interactor;
        mainHandler().postDelayed(r, LONG_PRESS_MS);
        log("expanded longpress scheduled in " + LONG_PRESS_MS + "ms");
    }

    private static void cancelPendingLongPress() {
        Runnable r = sPendingLongPress;
        if (r != null) {
            try { mainHandler().removeCallbacks(r); } catch (Throwable ignored) {}
            sPendingLongPress = null;
            sPendingInteractor = null;
        }
    }

    private static volatile Object sTouchInteractor;

    private static void hookWindowView(ClassLoader cl) {
        // 标记：大卡长按由 performLongClick 钩子里的 triggerNativeLongPress 负责
        log("windowView hook ready");
    }

    /**
     * 已展开大卡长按：走原生长按流程。由 performLongClick 钩子在我们“不接管”时调用。
     */
    private static void triggerNativeLongPress(Object interactor, Object windowView) {
        try {
            Object cv = XposedHelpers.callMethod(windowView, "getCurrentExpandedState");
            if (cv == null) cv = XposedHelpers.callMethod(windowView, "getCurrentBigIslandState");
            if (!(cv instanceof View)) return;
            Object vc = XposedHelpers.callMethod(cv, "get_controller");
            Object data = null;
            try { data = XposedHelpers.callMethod(cv, "getCurrentIslandData"); } catch (Throwable ignored) {}
            Object ec = XposedHelpers.callMethod(cv, "getDynamicIslandEventCoordinator");
            if (ec != null) {
                try { XposedHelpers.callMethod(ec, "resetPress", false, false, true); } catch (Throwable ignored) {}
            }
            float rawY = 0f;
            try {
                Field f = XposedHelpers.findFieldIfExists(interactor.getClass(), "initRawY");
                if (f != null) rawY = f.getFloat(interactor);
            } catch (Throwable ignored) {
            }
            // 直接用“分享卡”的原生方法：startDragAndDrop(ClipData, DragShadowBuilder, null, flags)
            // 原生 onLongPressed 在 Expanded 状态下会直接返回，所以这里绕过它自己构造。
            Object template = null;
            try { template = XposedHelpers.callMethod(cv, "getTemplate"); } catch (Throwable ignored) {}
            if (template == null) { log("expanded longpress: no template"); return; }
            Object shareData = null;
            try { shareData = XposedHelpers.callMethod(template, "getShareData"); } catch (Throwable ignored) {}
            String shareContent = null;
            try { shareContent = (String) XposedHelpers.callMethod(shareData, "getShareContent"); } catch (Throwable ignored) {}
            if (shareData == null || shareContent == null || shareContent.isEmpty()) {
                // 兜底：没有 ShareData 的 App（例如哔哩哔哩）—— 试着从当前任务的 Intent 里解析视频链接
                String fb = fallbackShareLink();
                log("expanded longpress: no shareData -> fallback link=" + fb);
                if (fb != null && !fb.isEmpty()) {
                    View.DragShadowBuilder shadow = makeFallbackShadow((View) cv);
                    android.content.ClipData clip = android.content.ClipData.newPlainText("link", fb);
                    int flags = 0;
                    try {
                        flags = (int) XposedHelpers.callMethod(cv, "getDragFlags");
                    } catch (Throwable ignored) { }
                    boolean ok = ((View) cv).startDragAndDrop(clip, shadow,
                            null, flags == 0 ? View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_OPAQUE : flags);
                    log("fallback startDragAndDrop " + ok + " link=" + fb);
                    return;
                }
                try {
                    Object del = XposedHelpers.callMethod(cv, "getAnimatorDelegate");
                    Object ec2 = XposedHelpers.callMethod(cv, "getDynamicIslandEventCoordinator");
                    Object list = ec2 == null ? null : XposedHelpers.callMethod(ec2, "getBigIsLandAndSmallIsLandList");
                    if (del != null) XposedHelpers.callMethod(del, "isLandDragShake", list);
                } catch (Throwable ignored) {}
                return;
            }
            // 拖拽分享方法在父类 DynamicIslandBaseContentViewController 里（private），
            // 必须沿父类链找，而不是只在 vc.getClass() 上 getDeclaredMethod。
            Class<?> baseCtrl = null;
            for (Class<?> c = vc.getClass(); c != null; c = c.getSuperclass()) {
                if (c.getName().endsWith("DynamicIslandBaseContentViewController")) { baseCtrl = c; break; }
            }
            if (baseCtrl == null) baseCtrl = vc.getClass();
            ClassLoader cl = cv.getClass().getClassLoader();
            Class<?> shareCls = Class.forName("miui.systemui.dynamicisland.model.ShareData", false, cl);
            Class<?> baseViewCls = Class.forName("miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView", false, cl);
            Class<?> dataCls = Class.forName("com.android.systemui.plugins.miui.dynamicisland.DynamicIslandData", false, cl);

            // 按参数个数/名字找，避免参数类型对不上
            Method cardM = null;
            for (Method m : baseCtrl.getDeclaredMethods()) {
                if (m.getName().equals("dragShareCard") && m.getParameterTypes().length == 1) { cardM = m; break; }
            }
            if (cardM == null) { log("dragShareCard not found"); return; }
            cardM.setAccessible(true);
            Object shadow = cardM.invoke(vc, shareData);

            Method intentM = null;
            for (Method m : baseCtrl.getDeclaredMethods()) {
                if (m.getName().equals("dragShareIntent") && m.getParameterTypes().length == 4) { intentM = m; break; }
            }
            if (intentM == null) { log("dragShareIntent not found"); return; }
            intentM.setAccessible(true);
            Class<?>[] it = intentM.getParameterTypes();
            log("dragShareIntent params=" + java.util.Arrays.toString(it));
            Object intent = intentM.invoke(vc, cv, data, shareData, rawY);

            Class<?> itemCls = Class.forName("android.content.ClipData$Item");
            Object item = itemCls.getConstructor(CharSequence.class, android.content.Intent.class, android.net.Uri.class)
                    .newInstance(shareContent, (android.content.Intent) intent, null);
            Object clip = Class.forName("android.content.ClipData").getConstructor(CharSequence.class, String[].class, itemCls)
                    .newInstance("Label", new String[]{"text/plain"}, item);

            Method flagsM = null;
            for (Method m : baseCtrl.getDeclaredMethods()) {
                if (m.getName().equals("dragShareAddFlags")) { flagsM = m; break; }
            }
            if (flagsM == null) { log("dragShareAddFlags not found"); return; }
            flagsM.setAccessible(true);
            int flags = (Integer) flagsM.invoke(vc);
            Object ok = ((View) cv).startDragAndDrop((android.content.ClipData) clip,
                    (View.DragShadowBuilder) shadow, null, flags);
            log("expanded longpress -> startDragAndDrop " + ok);
            return;
        } catch (Throwable t) {
            log("triggerNativeLongPress err: " + t);
        }
    }

    /** 没有 ShareData 时：从最近任务的 Intent 里解析视频分享链接（B 站等） */
    private static String fallbackShareLink() {
        if (sBiliLink != null && !sBiliLink.isEmpty()) return sBiliLink;
        try {
            Object atm = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityTaskManager"), "getService");
            Object list = XposedHelpers.callMethod(atm, "getTasks",
                    Integer.MAX_VALUE, false, false, 0);
            if (!(list instanceof java.util.List)) return null;
            for (Object o : (java.util.List<?>) list) {
                if (!(o instanceof ActivityManager.RunningTaskInfo)) continue;
                ActivityManager.RunningTaskInfo t = (ActivityManager.RunningTaskInfo) o;
                Intent it = null;
                try { it = t.baseIntent; } catch (Throwable ignored) { }
                try {
                    if (t.topActivity != null
                            && String.valueOf(t.topActivity.getPackageName()).contains("bili")) {
                        log("fb task bili: base=" + (it == null ? "null" : it.getDataString())
                                + " top=" + t.topActivity);
                    }
                } catch (Throwable ignored) { }
                if (it == null) continue;
                String data = it.getDataString();
                if (data == null) continue;
                if (data.startsWith("bilibili://")) {
                    String link = biliLinkFromUri(data);
                    if (link != null) return link;
                }
            }
        } catch (Throwable t) {
            log("fallbackShareLink err: " + t);
        }
        return null;
    }

    /** bilibili://united_video/123?aid=123&bvid=xx → https://www.bilibili.com/video/... */
    private static String biliLinkFromUri(String data) {
        try {
            android.net.Uri u = android.net.Uri.parse(data);
            String bvid = u.getQueryParameter("bvid");
            String aid = u.getQueryParameter("aid");
            if (bvid != null && !bvid.isEmpty()) {
                return "https://www.bilibili.com/video/" + bvid;
            }
            if (aid != null && !aid.isEmpty()) {
                return "https://www.bilibili.com/video/av" + aid;
            }
            // 路径里的 id：bilibili://united_video/<aid>
            String path = u.getPath();
            if (path != null) {
                String[] seg = path.split("/");
                for (int i = seg.length - 1; i >= 0; i--) {
                    if (seg[i].matches("\\d{5,}")) {
                        return "https://www.bilibili.com/video/av" + seg[i];
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 兜底拖拽用的影子（直接用被拖的 View 作 shadow） */
    private static View.DragShadowBuilder makeFallbackShadow(View v) {
        // 不要用整个大卡当影子（那样拖出来是一大块黑色矩形）；自己画一个小胶囊影子（左侧 App 图标 + 文字）
        // 目标 App 图标：从当前视频链接里解析不出包名，就按 B 站（tv.danmaku.bili）取
        android.graphics.drawable.Drawable icon = null;
        // 1) 优先用「当前播放内容的封面」：从 MediaSession 的 metadata 里拿 ART
        try {
            android.graphics.Bitmap art = currentMediaArt();
            if (art != null) icon = new android.graphics.drawable.BitmapDrawable(
                    android.app.AndroidAppHelper.currentApplication().getResources(), art);
        } catch (Throwable ignored) { }
        // 2) 兜底：B 站 App 图标
        if (icon == null) {
            try {
                android.content.Context ctx = android.app.AndroidAppHelper.currentApplication();
                if (ctx != null) {
                    icon = ctx.getPackageManager().getApplicationIcon("tv.danmaku.bili");
                }
            } catch (Throwable ignored) { }
        }
        final android.graphics.drawable.Drawable fIcon = icon;
        return new View.DragShadowBuilder(v) {
            @Override public void onProvideShadowMetrics(android.graphics.Point outShadowSize,
                                                         android.graphics.Point outShadowTouchPoint) {
                int w = (int) (112 * v.getResources().getDisplayMetrics().density);
                int h = (int) (36 * v.getResources().getDisplayMetrics().density);
                outShadowSize.set(w, h);
                outShadowTouchPoint.set(w / 2, h / 2);
            }
            @Override public void onDrawShadow(android.graphics.Canvas canvas) {
                float d = v.getResources().getDisplayMetrics().density;
                float w = 112 * d, h = 36 * d;
                android.graphics.Paint bg = new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG);
                bg.setColor(0xCC1A1A1A);
                canvas.drawRoundRect(new android.graphics.RectF(0, 0, w, h), h / 2, h / 2, bg);
                float textLeft = w / 2;
                if (fIcon != null) {
                    float isz = 22 * d;
                    float ix = 8 * d, iy = (h - isz) / 2;
                    fIcon.setBounds((int) ix, (int) iy, (int) (ix + isz), (int) (iy + isz));
                    fIcon.draw(canvas);
                    textLeft = ix + isz + 6 * d;
                }
                android.graphics.Paint tx = new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG);
                tx.setColor(0xFFFFFFFF);
                tx.setTextSize(12 * d);
                tx.setTextAlign(fIcon == null ? android.graphics.Paint.Align.CENTER
                        : android.graphics.Paint.Align.LEFT);
                android.graphics.Paint.FontMetrics fm = tx.getFontMetrics();
                float ty = h / 2 - (fm.ascent + fm.descent) / 2;
                canvas.drawText("分享链接", textLeft, ty, tx);
            }
        };
    }

    /** 从当前活跃 MediaSession 的 metadata 里取封面（ART） */
    private static android.graphics.Bitmap currentMediaArt() {
        try {
            android.content.Context ctx = android.app.AndroidAppHelper.currentApplication();
            if (ctx == null) return null;
            android.media.session.MediaSessionManager msm =
                    (android.media.session.MediaSessionManager) ctx.getSystemService(
                            android.content.Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            java.util.List<android.media.session.MediaController> list = null;
            try {
                list = msm.getActiveSessions(null);
            } catch (Throwable t) {
                log("getActiveSessions err: " + t);
            }
            if (list == null) return null;
            for (android.media.session.MediaController mc : list) {
                try {
                    if (mc == null || mc.getMetadata() == null) continue;
                    android.media.MediaMetadata md = mc.getMetadata();
                    android.graphics.Bitmap b = md.getBitmap(
                            android.media.MediaMetadata.METADATA_KEY_ART);
                    if (b == null) b = md.getBitmap(
                            android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
                    if (b == null) b = md.getBitmap(
                            android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                    if (b != null) return b;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            log("currentMediaArt err: " + t);
        }
        return null;
    }

    // ------------------------------------------------------------------
    // B 站：从 Activity 的 Intent 里取当前视频链接 → 广播给 SystemUI
    // ------------------------------------------------------------------
    private static final String ACTION_BILI_LINK = "com.daji.islandtap.BILI_LINK";
    private static volatile String sBiliLink;

    private static void hookBili(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(android.app.Activity.class, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    publishBiliIntent(((android.app.Activity) param.thisObject).getIntent());
                }
            });
            XposedBridge.hookAllMethods(android.app.Activity.class, "onNewIntent", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object it = param.args[0];
                    if (it instanceof Intent) publishBiliIntent((Intent) it);
                }
            });
            log("bili hook ready");
        } catch (Throwable t) {
            log("hookBili err: " + t);
        }
    }

    private static void publishBiliIntent(Intent it) {
        try {
            if (it == null) return;
            String data = it.getDataString();
            if (data == null || !data.startsWith("bilibili://")) return;
            String link = biliLinkFromUri(data);
            if (link == null) return;
            android.content.Context ctx = android.app.AndroidAppHelper.currentApplication();
            if (ctx == null) return;
            Intent b = new Intent(ACTION_BILI_LINK);
            b.putExtra("link", link);
            ctx.sendBroadcast(b);
            log("bili link broadcast: " + link);
        } catch (Throwable t) { }
    }

    private static void hookBiliReceiver(ClassLoader cl) {
        try {
            // handleLoadPackage 时 Application 还没 attach（currentApplication() 为 null），
            // 所以等 Application.attach(Context) 之后再注册接收器
            XposedBridge.hookAllMethods(android.app.Application.class, "attach",
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (sReceiverRegistered) return;
                        Object c = param.args[0];
                        if (!(c instanceof android.content.Context)) return;
                        android.content.Context ctx = (android.content.Context) c;
                        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
                            @Override public void onReceive(android.content.Context c2, Intent intent) {
                                try {
                                    String link = intent.getStringExtra("link");
                                    if (link != null) sBiliLink = link;
                                    log("received bili link: " + link);
                                } catch (Throwable t) { }
                            }
                        };
                        ctx.registerReceiver(r, new android.content.IntentFilter(ACTION_BILI_LINK),
                                android.content.Context.RECEIVER_EXPORTED);
                        sReceiverRegistered = true;
                        log("bili receiver registered");
                    } catch (Throwable t) {
                        log("register receiver err: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("hookBiliReceiver err: " + t);
        }
    }
    private static volatile boolean sReceiverRegistered = false;

    // ------------------------------------------------------------------
    // 2) 长按：performLongClick() → 改成“展开”
    // ------------------------------------------------------------------
    private static void hookTouchInteractor(ClassLoader cl) {
        final Class<?> cls = XposedHelpers.findClassIfExists(CLS_TOUCH, cl);
        if (cls == null) {
            log("DynamicIslandTouchInteractor not found");
            return;
        }
        XposedBridge.hookAllMethods(cls, "performLongClick", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (expandOnLongPress(param.thisObject)) {
                        param.setResult(Boolean.TRUE);
                    }
                } catch (Throwable t) {
                    log("performLongClick err: " + t);
                }
            }
        });
        // 抬手/取消时撤掉尚未到时的“大卡 2.5s 长按”
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals("onTouchEvent") && m.getParameterTypes().length == 2
                        && m.getParameterTypes()[0] == MotionEvent.class) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                MotionEvent ev = (MotionEvent) param.args[0];
                                if (ev == null) return;
                                int a = ev.getActionMasked();
                                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                                    if (sPendingLongPress != null) {
                                        cancelPendingLongPress();
                                        log("expanded longpress cancelled (action=" + a + ")");
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            }
        } catch (Throwable t) {
            log("hook onTouchEvent err: " + t);
        }
        log("hooked DynamicIslandTouchInteractor.performLongClick");
    }

    /** 长按 = 展开：走原生的展开流程（和原生单击的展开逻辑一致）。 */
    private static boolean expandOnLongPress(Object interactor) {
        try {
            boolean downInBig = boolField(interactor, "downInBigIsland");
            boolean downInSmall = boolField(interactor, "downInSmallIsland");
            boolean downInExpanded = boolField(interactor, "downInExpanded");
            Object windowView = field(interactor, "windowView");
            if (windowView == null) return false;

            // 已展开的大卡长按：推迟到 LONG_PRESS_MS 后触发拖拽分享。
            // 关键：必须返回 false（不吞掉 performLongClick 的原生结果），否则
            // 原生逻辑（downInExpanded → return false）被跳过，长按状态没重置，
            // 后续 touch 事件被判为 intercepted=true 或卡住。
            if (downInExpanded) {
                scheduleExpandedLongPress(interactor, windowView);
                return false;
            }
            if (!downInBig && !downInSmall) return false; // 其它情况不改，交给原生

            Object cv;
            if (downInBig) {
                try { cv = XposedHelpers.callMethod(windowView, "getCurrentBigIslandState"); }
                catch (Throwable t) { cv = null; }
                if (cv == null) cv = XposedHelpers.callMethod(windowView, "getCurrentSmallIslandState");
            } else {
                cv = XposedHelpers.callMethod(windowView, "getCurrentSmallIslandState");
            }
            if (!(cv instanceof View)) return false;

            // 1) 收掉按下的视觉状态
            Object ec = null;
            try { ec = XposedHelpers.callMethod(cv, "getDynamicIslandEventCoordinator"); } catch (Throwable ignored) {}
            if (ec != null) {
                try {
                    XposedHelpers.callMethod(ec, "resetPress", downInBig, downInSmall, downInExpanded);
                } catch (Throwable ignored) {
                }
                // 2) 发 ClickDynamicIsland 事件（和原生 onIslandClick 的小岛/大岛分支一致）
                try {
                    Class<?> eventClick = Class.forName(CLS_EVENT_CLICK, false, cv.getClass().getClassLoader());
                    Object inst = XposedHelpers.getStaticObjectField(eventClick, "INSTANCE");
                    XposedHelpers.callMethod(ec, "dispatchEvent", inst, cv);
                } catch (Throwable t) {
                    log("dispatch ClickDynamicIsland err: " + t);
                }
                // 3) 标记“用户要展开”，再触发状态切换
                try {
                    XposedHelpers.callMethod(ec, "setUserExpanded", Boolean.TRUE);
                } catch (Throwable t) {
                    log("setUserExpanded err: " + t);
                }
            }
            log("longpress -> expand (" + (downInBig ? "big" : "small") + ")");
            return true;
        } catch (Throwable t) {
            log("expandOnLongPress err: " + t);
            return false;
        }
    }

    private static Object field(Object o, String name) {
        try {
            return XposedHelpers.getObjectField(o, name);
        } catch (Throwable t) {
            try {
                java.lang.reflect.Field f = XposedHelpers.findFieldIfExists(o.getClass(), name);
                if (f != null) return f.get(o);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean boolField(Object o, String name) {
        try {
            return XposedHelpers.getBooleanField(o, name);
        } catch (Throwable t) {
            try {
                java.lang.reflect.Field f = XposedHelpers.findFieldIfExists(o.getClass(), name);
                if (f != null) return f.getBoolean(o);
            } catch (Throwable ignored) {
            }
        }
        return false;
    }
}
