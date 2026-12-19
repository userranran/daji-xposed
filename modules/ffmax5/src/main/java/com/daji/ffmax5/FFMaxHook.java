package com.daji.ffmax5;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 把小窗（Freeform）同时打开上限从 2 改成 5。
 *
 * 目标方法（在 system_server / 进程 "android" 里，来自 /system_ext/framework/miui-services.jar）：
 *   com.android.server.wm.MiuiFreeFormStackDisplayStrategy
 *       private int getMaxMiuiFreeFormStackCount(String packageName, MiuiFreeFormActivityStack stack)
 *
 * 原实现里 内存>=7G 且非嵌入/非分屏 时返回字段 mDefaultMaxFreeformCount（=2）。
 * 这里直接把该方法的返回值改成 5。
 */
public class FFMaxHook implements IXposedHookLoadPackage {

    static final String TAG = "FFMax5";
    static volatile boolean loggedOnce = false;
    static final int MAX_FREEFORM = 5;

    static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        final String pkg = lpparam.packageName;
        // system_server 的包名是 "android"（LSPosed 里对应的作用域叫 "system"）
        if (!"android".equals(pkg) && !"system".equals(pkg)) return;
        log("loaded in " + pkg + " process=" + lpparam.processName);
        try {
            final Class<?> cls = Class.forName(
                    "com.android.server.wm.MiuiFreeFormStackDisplayStrategy",
                    false, lpparam.classLoader);
            log("found class " + cls.getName());
            // 不管参数签名，凡是名字叫 getMaxMiuiFreeFormStackCount 的方法都 hook
            XposedBridge.hookAllMethods(cls, "getMaxMiuiFreeFormStackCount", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r instanceof Integer && ((Integer) r) > 0 && ((Integer) r) < MAX_FREEFORM) {
                            // 这个方法会被频繁调用，只在第一次打个日志，避免刷 logcat
                            if (!loggedOnce) { loggedOnce = true; log("getMaxMiuiFreeFormStackCount " + r + " -> " + MAX_FREEFORM); }
                            param.setResult(MAX_FREEFORM);
                        }
                    } catch (Throwable t) { }
                }
            });
            log("hooked getMaxMiuiFreeFormStackCount");
        } catch (Throwable t) {
            log("hook err: " + t);
        }
    }
}
