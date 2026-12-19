# daji-xposed

一组自用的 LSPosed / Xposed 模块（HyperOS 3 / Android 16，小米/红米设备）。
所有模块都是纯 Java + Xposed API，用 Android SDK 的命令行工具（javac / d8 / aapt2 / apksigner）直接打包，不依赖 Gradle。

## 目录结构

```
.
├── README.md
├── lib/                     # 公共构建依赖
│   ├── api-82.jar           # Xposed API（compileOnly）
│   └── debug.keystore       # 调试签名（所有模块共用）
└── modules/
    ├── backpill/            # 回到上一个 App 胶囊
    ├── islandtap/           # 灵动岛手势增强
    ├── ffmax5/              # 小窗上限 2 → 5
    └── dyglass/             # 抖音底部导航栏液态玻璃
```

每个模块目录内结构一致：

```
modules/<模块>/
├── build.sh                 # 一键构建（javac → d8 → aapt2 → apksigner）
├── assets/xposed_init       # Xposed 入口类名
└── src/main/
    ├── AndroidManifest.xml
    ├── java/com/daji/<模块>/*.java
    └── res/values/strings.xml
```

## 模块列表

### backpill —「回到上一个 App」

切换 App 后，在屏幕右侧中部浮出一个胶囊（App 图标 + `› 名称`）。

- **单击**：跳回上一个 App
- **长按**：把上一个 App 以小窗（freeform）方式打开，窗口尺寸照抄网易云音乐的小窗（1200×1920 @ y=284，系统会自动按 0.7 缩放内容）
- 显示 **10 秒** 后自动淡出

**作用域**：`com.android.systemui`

**原理**：在 SystemUI 进程里每 800ms 轮询 `ActivityTaskManager.getService().getTasks()`，检测前台 App 变化；用 `WindowManager.addView`（type 2009）显示自己的悬浮窗，不修改系统逻辑。

---

### islandtap —「灵动岛点击」

调整状态栏灵动岛（HyperOS 动态岛）的手势：

- **单击**：直接进入对应 App（绕过原生的「展开」）
- **长按**：展开灵动岛大卡
- **大卡长按 1 秒**：触发系统原生「拖拽分享」

另外做了**无 ShareData 的 App 的兜底分享**（比如哔哩哔哩）：

- B 站的大岛数据里没有 `ShareData`，正常拖不出东西
- 在 B 站进程 hook `Activity.onCreate / onNewIntent`，从 `bilibili://united_video/<aid>...` 解析出视频链接
  `https://www.bilibili.com/video/av<aid>`，通过广播发给 SystemUI 缓存
- 长按时用它做 `ClipData` + 自绘拖影（小胶囊 + 封面图标 +「分享链接」）→ `startDragAndDrop`
- 拖影图标优先用当前播放内容的封面（MediaSession 的 `METADATA_KEY_ART`），拿不到则用 App 图标

**作用域**：`com.android.systemui`、`tv.danmaku.bili`

**hook 点**：
- `miui.systemui.dynamicisland…DynamicIslandContentView.onIslandClick`
- `miui.systemui.dynamicisland…DynamicIslandTouchInteractor.performLongClick` / `DynamicIslandWindowView.onLongPress`
- `DynamicIslandBaseContentViewController.dragShareCard / dragShareIntent / dragShareAddFlags`（反射调用）
- 兜底：`Activity.onCreate/onNewIntent`（B 站进程）、`Application.attach`（注册广播接收器）

---

### ffmax5 —「小窗上限 5 个」

把 HyperOS 的「同时打开小窗（freeform）上限」从 **2 改成 5**。

**作用域**：`system`（system_server）

**hook 点**：`com.android.server.wm.MiuiFreeFormStackDisplayStrategy.getMaxMiuiFreeFormStackCount(String, MiuiFreeFormActivityStack)`

原逻辑会返回字段 `mDefaultMaxFreeformCount`（= 2），我们把返回值强制改成 5：

```java
XposedBridge.hookAllMethods(cls, "getMaxMiuiFreeFormStackCount", new XC_MethodHook() {
    @Override protected void afterHookedMethod(MethodHookParam param) {
        Object r = param.getResult();
        if (r instanceof Integer && (Integer) r > 0 && (Integer) r < 5) {
            param.setResult(5);
        }
    }
});
```

---

### dyglass —「抖音液态玻璃」

给抖音（`com.ss.android.ugc.aweme`）的**底部导航栏**做透明玻璃效果：

- 底栏容器（`X.0fOG`，父类 FrameLayout）背景全部清成透明（根背景 / DuxImageView / 卡片底板 / mask 等）
- 容器裁成圆角 + 四周留边，变成悬浮玻璃条
- 最底层插入自定义 `GlassView`：每帧把底栏背后的界面录进 `RenderNode`，用 `RenderEffect` 做高斯模糊 + 轻微提亮降饱和，再画回来
- 视频页（有 SurfaceView 时）不画录屏内容，让视频直接透出来
- 同时把视频 SurfaceView（`X.1PBA`）按屏幕比例「硬填满」（`setScaleX/Y` + `windowCrop`），并将视频容器高度撑到全屏（`RTViewPager` / `VideoViewHolderRootView` / `VideoPinchViewContainer`），让底栏真正叠在视频之上

**作用域**：`com.ss.android.ugc.aweme`

**hook 点**：
- `HomeBottomTabContainerInflateFactory.LIZ(Context)`（拿底栏容器）
- `X.0fOG` 的 `setBackground*` / `setMaskAlpha` / `setMaskBackground` / `setVisibility`
- `X.04hc.LIZ(Context, ViewGroup, boolean)`（底部栏布局 inflate 入口）
- `X.1PBA` 的 `LJI(LayoutParams)` / `setWindowCrop` / `setWindowCropNew`
- `X.1Oaz` / `X.1Oc9` 的 `getVideoWidth/getVideoHeight`
- `LayoutInflater.inflate`（layout 0x7f0d162f 底部栏布局）

---

## 构建

依赖（Linux 环境，如 Termux/chroot）：

- JDK（`javac`、`keytool`、`java`）
- Android SDK：`platforms/android-34/android.jar`、`build-tools/34.0.0`（apksigner）
- `r8.jar`（d8）、`aapt2`

### 单个模块

```bash
cd modules/backpill
sh build.sh
# 产物：build/BackPill-signed.apk
```

### 全部模块

```bash
for d in modules/*/; do (cd "$d" && sh build.sh); done
```

`build.sh` 里的 SDK 路径按本机写的（`SDK=/opt/android/sdk`），换机器时改一下即可。

## 安装 / 使用

1. `pm install -r <模块>-signed.apk`（或直接点 APK 安装）
2. 打开 **LSPosed 管理器** → 模块 → 勾选启用，并勾选作用域
   - backpill / islandtap → **系统界面（com.android.systemui）**
   - islandtap → 另需勾选 **哔哩哔哩（tv.danmaku.bili）**
   - ffmax5 → **系统框架（system）**
   - dyglass → **抖音（com.ss.android.ugc.aweme）**
3. 重启对应进程（SystemUI 可用 `pkill`/重启，`system` 作用域需重启手机）

> 注意：`ffmax5` 改的是 system_server 里的方法返回值，属于「硬 hook」，如果系统更新导致类/方法变动，可能失效；其余模块只做观察 + 自绘悬浮窗，不改系统逻辑。

## 备注

- 模块在 LSPosed 中按 **作用域** 注入目标进程；注入代码后通过 `XposedBridge.hookAllMethods/hookMethod` 拦截目标方法，在 `before/afterHookedMethod` 里改参数/返回值，或用 `param.setResult(...)` 篡改返回值。
- 设备：小米 / HyperOS 3（Android 16），分辨率 1200×2608，屏幕圆角 174px。
