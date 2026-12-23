# TabS6Lite LiveBlur (One UI 5.1.1)

**Real-time One UI 5.1.1 Live Blur, Flagship `HighEnd` Animations, Frosted Glass & Google Discover for Samsung Galaxy Tab S6 Lite 2020 (`SM-P610`).**

[![Status](https://img.shields.io/badge/Status-Experimental%20(v1.1.2)-orange)](#requirements--compatibility)
[![Target](https://img.shields.io/badge/Device-Galaxy%20Tab%20S6%20Lite%202020%20(SM--P610)-1428A0)](#requirements--compatibility)
[![One UI](https://img.shields.io/badge/One%20UI-5.1.1%20(Android%2013)-0381FE)](#requirements--compatibility)
[![Framework](https://img.shields.io/badge/Framework-LSPosed%20%2B%20Magisk-success)](#requirements--compatibility)

> [!WARNING]
> **Experimental & AI-Made Community Port — Read Before Using!**
> - **Made with AI:** Full transparency — this port was built using **Antigravity** with **Gemini Neon**.
> - **Ported from [`teteonauta/TabS10FE-LiveBlur`](https://github.com/teteonauta/TabS10FE-LiveBlur):** Adapted specifically for **One UI 5.1.1 / Android 13** on the **Galaxy Tab S6 Lite 2020 (`SM-P610`, Exynos 9611 / Mali-G72)**, plus native **Google Discover** support on One UI Home.
> - **Tested Environment:** Galaxy Tab S6 Lite 2020 Wi-Fi (`SM-P610`, One UI 5.1.1 / Android 13) rooted with **Magisk v28.1**, **LSPosed**, and **YetAnotherBootloopProtector**.
> - **Use at your own risk:** Always keep a bootloop protector (such as `YetAnotherBootloopProtector`) installed when modifying `SystemUI` or `System Framework`.

---

## 1. Overview & How It Works

On the **Samsung Galaxy Tab S6 Lite 2020 (`SM-P610`, Exynos 9611 / Mali-G72)** running **One UI 5.1.1 (Android 13)**, stock `/system/bin/surfaceflinger` already ships with GPU background blur compiled in (`Background Blurs Enabled`), and `TouchWizHome` already includes full Google Discover (`SearchLauncherServiceMover`) code—but Samsung disables both in stock firmware:

1. **System properties:** `ro.surface_flinger.supports_background_blur` is omitted at boot.
2. **Floating & CSC feature flags:** `floating_feature.xml` omits `SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_3D_SURFACE_TRANSITION_FLAG`, sets `SEC_FLOATING_FEATURE_LAUNCHER_CONFIG_ANIMATION_TYPE` to `LowEnd`, and limits `SEC_FLOATING_FEATURE_LAUNCHER_CONFIG_ZERO_PAGE_PACKAGE_NAMES` to only `com.samsung.android.app.spage` (Samsung Free).
3. **Static `ViewRune` & SystemUI Rune booleans:** In One UI 5.1.1, `View.invalidateBlur()` checks `com.samsung.android.rune.ViewRune.VIEWCORE_WINDOW_BLUR_SUPPORTED` (initialized `false` in Zygote), causing View blurs (App Drawer, Recents, Volume Panel, Samsung apps) to bail out with `This model doesn't support window blur!`. SystemUI's `QpRune` / `LsRune` / `BasicRune` also fall back to static captured blur.
4. **Android 13 5-tap Kawase blur artifacts & stubbed `ColorCurve`:** Android 13's `SkiaGL` blur shader only compiles the 5-tap Kawase kernel (no Android 15 `gaussian` option), which produces diagonal stripes/dots when Samsung requests huge radii (`120–300px`), and `nativeSetBackgroundBlurColorCurve` is stubbed in `libandroid_runtime.so`.

**TabS6Lite LiveBlur** solves all four layers cleanly using two lightweight components:

### A. Companion Magisk Module (`magisk-module/`)
Sets four early-boot properties via [`magisk-module/system.prop`](magisk-module/system.prop) so `SurfaceFlinger` boots with background blur enabled:

```properties
ro.surface_flinger.supports_background_blur=1
ro.sf.blurs_are_expensive=0
persist.sys.sf.disable_blurs=0
ro.launcher.blur.appLaunch=1
```

### B. LSPosed Module (`app/`)
Entry point: `com.tabs6lite.liveblur.LiveBlurHook` ([`xposed_init`](app/src/main/assets/xposed_init)).

- **[`LiveBlurHook.kt`](app/src/main/java/com/tabs6lite/liveblur/LiveBlurHook.kt)** — Hooks `SemFloatingFeature`, `SemCscFeature`, `SystemProperties`, `CrossWindowBlurListeners`, and `ActivityManager.isHighEndGfx()`; flips One UI 5.1.1's `ViewRune.VIEWCORE_WINDOW_BLUR_SUPPORTED` + SystemUI's `QpRune`/`LsRune`/`BasicRune`; hooks `View.invalidateBlur` / `View.semSetBlurInfo` to deoptimize cached `ViewRune` checks; tunes blur radii to Android 13 Kawase's smooth `<= 50px` sweet spot across `SemBlurInfo$Builder.setRadius`, `BackgroundBlurDrawable`, `SurfaceControl$Transaction`, and `WindowManager$LayoutParams`; and unlocks **Google Discover** on One UI Home (`SEC_FLOATING_FEATURE_LAUNCHER_CONFIG_ZERO_PAGE_PACKAGE_NAMES` + disabling `MinusOnePageUtils.isMonetizeMinusOnePageEnabled`).
- **[`RuneFlags.kt`](app/src/main/java/com/tabs6lite/liveblur/RuneFlags.kt)** — Android 13-compatible static final boolean flipper (`sun.misc.Unsafe` / `jdk.internal.misc.Unsafe` with direct reflection fallback).
- **[`FrostedBlurOverlay.kt`](app/src/main/java/com/tabs6lite/liveblur/FrostedBlurOverlay.kt)** — Hooks `BackgroundBlurDrawable.draw(Canvas)` to synthesize Samsung's missing `SemBlurInfo$ColorCurve` frosted glass tints.

---

## Screenshots

| Quick Panel over Game (Live Blur) | Expanded Volume Panel (Live Blur) |
| :---: | :---: |
| ![Quick Panel over Game](photos/quick-panel-game.jpg) | ![Expanded Volume Panel](photos/volume-panel-expanded.jpg) |

| Compact Volume Slider (Live Blur) | App Drawer Live Blur |
| :---: | :---: |
| ![Compact Volume Slider](photos/volume-slider-compact.jpg) | ![App Drawer Live Blur](photos/app-drawer-blur.jpg) |

| Recents Overview Live Blur | Google Discover on One UI Home |
| :---: | :---: |
| ![Recents Overview Live Blur](photos/recents-blur.jpg) | ![Google Discover Swipe](photos/google-discover-swipe.jpg) |

---

## 2. Requirements & Compatibility

| Requirement | Details |
| :--- | :--- |
| **Tested Device** | Samsung Galaxy Tab S6 Lite 2020 Wi-Fi (`SM-P610`, Exynos 9611) |
| **OS / Firmware** | One UI 5.1.1 (Android 13). *May also work on `SM-P615` (LTE) or other One UI 5.1.1 devices lacking native blur, though tested specifically on `SM-P610`.* |
| **Root Manager** | **Magisk** (or **KernelSU**) — required to apply `magisk-module/system.prop` before `SurfaceFlinger` boots |
| **Xposed Framework** | **LSPosed** (or **ReLSPosed**) — Xposed API `82+`, `minSdk 31`, `targetSdk 33` |
| **Google Discover** | Requires the **Google** app (`com.google.android.googlequicksearchbox`) installed |

---

## 3. Installation

1. Download **`TabS6LiteLiveBlur-v1.1.2-oneui511.apk`** and **`TabS6Lite-LiveBlur-SurfaceFlinger-v1.0.0.zip`** from the **[Releases](../../releases)** page.
2. Open **Magisk** → **Modules** → **Install from storage** → flash `TabS6Lite-LiveBlur-SurfaceFlinger-v1.0.0.zip` *(do not reboot yet)*.
3. Install **`TabS6LiteLiveBlur-v1.1.2-oneui511.apk`**.
4. Open **LSPosed** → **Modules** → enable **`TabS6Lite LiveBlur`** → tap **⋮** → **Apply recommended scope** *(make sure **System Framework (`android`)**, **System UI (`com.android.systemui`)**, and **One UI Home (`com.sec.android.app.launcher`)** are checked)*.
5. **Reboot your tablet** (full reboot so `SurfaceFlinger` loads `system.prop` and `System Framework` loads the hooks).
6. To switch to **Google Discover**: pinch the home screen → swipe right to the Media page → select **Google Discover** and toggle it **On**.

---

## 4. Building from Source

### Prerequisites
- **JDK 17** (e.g. Eclipse Temurin 17 LTS)
- **Android SDK** with `platforms;android-35` and `build-tools;35.0.0`

### Build the LSPosed APK
```bash
echo "sdk.dir=/path/to/your/Android/Sdk" > local.properties
./gradlew :app:assembleDebug
```
The compiled APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

### Package the Companion Magisk ZIP
```bash
cd magisk-module
zip -r ../TabS6Lite-LiveBlur-SurfaceFlinger-v1.0.0.zip .
```

---

## 5. Credits & References

- **[TabS10FE-LiveBlur](https://github.com/teteonauta/TabS10FE-LiveBlur)** by **teteonauta** — Original project that this One UI 5.1.1 Tab S6 Lite port was derived from.
- **[OneUI-9-Native-Blur](https://github.com/RaphaelSolis/OneUI-9-Native-Blur)** by **RaphaelSolis** — Original architectural reference for flipping Rune flags via `Unsafe`.
- **[glass-ui](https://github.com/AurelioMo/glass-ui)** by **AurelioMo** — Visual reference for frosted glass styling.
- **[Xposed Framework API 82](https://api.xposed.info/)**, **[LSPosed](https://github.com/LSPosed/LSPosed)**, and **[Magisk](https://github.com/topjohnwu/Magisk)**.
