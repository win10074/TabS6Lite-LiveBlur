package com.tabs6lite.liveblur

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class LiveBlurHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val packageName = lpparam.packageName ?: return
        val classLoader = lpparam.classLoader ?: return

        hookSemFloatingFeature(packageName, classLoader)
        hookSemCscFeature(packageName, classLoader)
        hookSystemProperties(packageName, classLoader)
        hookCrossWindowBlurListeners(packageName, classLoader)
        hookActivityManager(packageName, classLoader)
        installOneUi5BlurHooks(packageName, classLoader)

        if (packageName == "com.android.systemui") {
            applySystemUiRuneFlags(packageName, classLoader)
        } else if (packageName == "com.sec.android.app.launcher") {
            hookLauncherDiscover(packageName, classLoader)
        }
    }

    private fun hookLauncherDiscover(packageName: String, classLoader: ClassLoader) {
        runCatching {
            val utilsClass = XposedHelpers.findClassIfExists(
                "com.android.launcher3.util.MinusOnePageUtils",
                classLoader
            ) ?: return
            XposedBridge.hookAllMethods(
                utilsClass,
                "isMonetizeMinusOnePageEnabled",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = false
                    }
                }
            )
            XposedBridge.log("$TAG [$packageName]: Disabled Monetize minus-one fallback for Google Discover")
        }.onFailure { t ->
            XposedBridge.log("$TAG [$packageName]: Failed hooking MinusOnePageUtils: $t")
        }
    }

    private fun installOneUi5BlurHooks(packageName: String, classLoader: ClassLoader) {
        if (!coreHooksInstalled.compareAndSet(false, true)) return

        val unhooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            // One UI 5.1.1 gates View.semSetBlurInfo / View.invalidateBlur on ViewRune.VIEWCORE_WINDOW_BLUR_SUPPORTED.
            runCatching {
                val viewRuneClass = XposedHelpers.findClassIfExists("com.samsung.android.rune.ViewRune", classLoader)
                if (viewRuneClass != null) {
                    RuneFlags(viewRuneClass, VIEW_RUNE_BLUR_FLAGS).apply(TAG, packageName, "ViewRune")
                }
            }.onFailure { t ->
                XposedBridge.log("$TAG [$packageName]: ViewRune update skipped: $t")
            }

            runCatching {
                val coreRuneClass = XposedHelpers.findClassIfExists("com.samsung.android.rune.CoreRune", classLoader)
                if (coreRuneClass != null) {
                    RuneFlags(coreRuneClass, CORE_RUNE_BLUR_FLAGS).apply(TAG, packageName, "CoreRune")
                }
            }.onFailure { t ->
                XposedBridge.log("$TAG [$packageName]: CoreRune update skipped: $t")
            }

            val viewClass = XposedHelpers.findClassIfExists("android.view.View", classLoader)
            val blurInfoClass = XposedHelpers.findClassIfExists("android.view.SemBlurInfo", classLoader)
            if (viewClass != null && blurInfoClass != null) {
                runCatching {
                    val semSetBlurInfo = viewClass.getMethod("semSetBlurInfo", blurInfoClass)
                    unhooks += XposedBridge.hookMethod(
                        semSetBlurInfo,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (param.args[0] != null && firstSemBlurLogged.compareAndSet(false, true)) {
                                    XposedBridge.log("$TAG [$packageName]: View.semSetBlurInfo active on One UI 5.1.1")
                                }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                FrostedBlurOverlay.tagOwnerView(param.thisObject)
                            }
                        }
                    )
                }

                // Hooking invalidateBlur ensures ART deoptimizes cached ViewRune.VIEWCORE_WINDOW_BLUR_SUPPORTED reads.
                runCatching {
                    val invBlur = viewClass.getDeclaredMethod("invalidateBlur")
                    unhooks += XposedBridge.hookMethod(invBlur, object : XC_MethodHook() {})
                }

                runCatching {
                    val invBlurBg = viewClass.getDeclaredMethod("invalidateBlurBackground")
                    unhooks += XposedBridge.hookMethod(
                        invBlurBg,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                FrostedBlurOverlay.tagOwnerView(param.thisObject)
                            }
                        }
                    )
                }
            }

            runCatching {
                val scClass = XposedHelpers.findClassIfExists("android.view.SurfaceControl", classLoader)
                val txClass = XposedHelpers.findClassIfExists("android.view.SurfaceControl\$Transaction", classLoader)
                if (scClass != null && txClass != null) {
                    unhooks += XposedBridge.hookAllMethods(
                        txClass,
                        "setBlurRegions",
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val args = param.args ?: return
                                for (arg in args) {
                                    @Suppress("UNCHECKED_CAST")
                                    val rows = arg as? Array<FloatArray> ?: continue
                                    if (rows.isEmpty()) continue
                                    var rawSample = 0f
                                    var tunedSample = 0f
                                    for (row in rows) {
                                        if (row.isNotEmpty() && row[0] > 0f) {
                                            val raw = row[0]
                                            val tuned = if (raw > MAX_KAWASE_RADIUS) tuneBlurRadius(raw) else raw
                                            if (rawSample == 0f) {
                                                rawSample = raw
                                                tunedSample = tuned
                                            }
                                            row[0] = tuned
                                        }
                                    }
                                    if (rawSample > 0f && firstSubmissionLogged.compareAndSet(false, true)) {
                                        XposedBridge.log(
                                            "$TAG [$packageName]: Native setBlurRegions active (regions=${rows.size}, cols=${rows[0].size}, radius=$rawSample->$tunedSample)"
                                        )
                                    }
                                }
                            }
                        }
                    )

                    unhooks += XposedBridge.hookAllMethods(
                        txClass,
                        "setBackgroundBlurRadius",
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val args = param.args ?: return
                                if (args.size < 2) return
                                val raw = (args[1] as? Number)?.toInt() ?: return
                                if (raw > MAX_KAWASE_RADIUS.toInt()) {
                                    val tuned = tuneBlurRadius(raw.toFloat()).toInt()
                                    args[1] = tuned
                                    if (firstWindowBlurLogged.compareAndSet(false, true)) {
                                        XposedBridge.log(
                                            "$TAG [$packageName]: Native setBackgroundBlurRadius active (radius=$raw->$tuned)"
                                        )
                                    }
                                }
                            }
                        }
                    )

                    // Catch any native direct calls to SurfaceControl.nativeSetBlurRegions(long, long, float[][], int)
                    runCatching {
                        unhooks += XposedBridge.hookAllMethods(
                            scClass,
                            "nativeSetBlurRegions",
                            object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    val args = param.args ?: return
                                    for (arg in args) {
                                        @Suppress("UNCHECKED_CAST")
                                        val rows = arg as? Array<FloatArray> ?: continue
                                        if (rows.isEmpty()) continue
                                        var rawSample = 0f
                                        var tunedSample = 0f
                                        for (row in rows) {
                                            if (row.isNotEmpty() && row[0] > MAX_KAWASE_RADIUS) {
                                                val raw = row[0]
                                                val tuned = tuneBlurRadius(raw)
                                                if (rawSample == 0f) {
                                                    rawSample = raw
                                                    tunedSample = tuned
                                                }
                                                row[0] = tuned
                                            }
                                        }
                                        if (rawSample > 0f && firstNativeRegionsLogged.compareAndSet(false, true)) {
                                            XposedBridge.log(
                                                "$TAG [$packageName]: SurfaceControl.nativeSetBlurRegions tuned ($rawSample->$tunedSample)"
                                            )
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            }

            // Tune SemBlurInfo$Builder.setRadius(int) right at creation time (Volume Panel, Home Edit, Browser, etc.)
            runCatching {
                val builderClass = XposedHelpers.findClassIfExists("android.view.SemBlurInfo\$Builder", classLoader)
                if (builderClass != null) {
                    unhooks += XposedBridge.hookAllMethods(
                        builderClass,
                        "setRadius",
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val args = param.args ?: return
                                if (args.isEmpty()) return
                                val raw = (args[0] as? Number)?.toInt() ?: return
                                if (raw > MAX_KAWASE_RADIUS.toInt()) {
                                    val tuned = tuneBlurRadius(raw.toFloat()).toInt()
                                    args[0] = tuned
                                    if (firstBuilderRadiusLogged.compareAndSet(false, true)) {
                                        XposedBridge.log(
                                            "$TAG [$packageName]: SemBlurInfo.Builder.setRadius tuned ($raw->$tuned)"
                                        )
                                    }
                                }
                            }
                        }
                    )
                }
            }

            // Also tune BackgroundBlurDrawable.setBlurRadius / semSetBlurRadius and WindowManager.LayoutParams.setBlurBehindRadius
            runCatching {
                val bbdClass = XposedHelpers.findClassIfExists(
                    "com.android.internal.graphics.drawable.BackgroundBlurDrawable",
                    classLoader
                )
                if (bbdClass != null) {
                    val radiusHook = object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val args = param.args ?: return
                            if (args.isEmpty()) return
                            val raw = (args[0] as? Number)?.toInt() ?: return
                            if (raw > MAX_KAWASE_RADIUS.toInt()) {
                                val tuned = tuneBlurRadius(raw.toFloat()).toInt()
                                args[0] = tuned
                                if (firstBbdRadiusLogged.compareAndSet(false, true)) {
                                    XposedBridge.log(
                                        "$TAG [$packageName]: BackgroundBlurDrawable blur radius tuned ($raw->$tuned)"
                                    )
                                }
                            }
                        }
                    }
                    unhooks += XposedBridge.hookAllMethods(bbdClass, "setBlurRadius", radiusHook)
                    unhooks += XposedBridge.hookAllMethods(bbdClass, "semSetBlurRadius", radiusHook)
                }
            }

            runCatching {
                val lpClass = XposedHelpers.findClassIfExists("android.view.WindowManager\$LayoutParams", classLoader)
                if (lpClass != null) {
                    unhooks += XposedBridge.hookAllMethods(
                        lpClass,
                        "setBlurBehindRadius",
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val args = param.args ?: return
                                if (args.isEmpty()) return
                                val raw = (args[0] as? Number)?.toInt() ?: return
                                if (raw > MAX_KAWASE_RADIUS.toInt()) {
                                    args[0] = tuneBlurRadius(raw.toFloat()).toInt()
                                }
                            }
                        }
                    )
                }
            }

            FrostedBlurOverlay.install(TAG, packageName, classLoader)?.let { unhooks += it }

            XposedBridge.log("$TAG [$packageName]: One UI 5.1.1 Live Blur + HighEnd animations + Google Discover enabled (v1.1.0)")
        } catch (t: Throwable) {
            for (i in unhooks.size - 1 downTo 0) {
                runCatching { unhooks[i].unhook() }
            }
            coreHooksInstalled.set(false)
            XposedBridge.log("$TAG [$packageName]: One UI 5.1.1 blur hook setup failed; rolled back: $t")
            XposedBridge.log(t)
        }
    }

    private fun applySystemUiRuneFlags(packageName: String, classLoader: ClassLoader) {
        if (!sysUiRunesApplied.compareAndSet(false, true)) return
        val targets = listOf(
            Triple("com.android.systemui.QpRune", "QpRune", QP_RUNE_BLUR_FLAGS),
            Triple("com.android.systemui.LsRune", "LsRune", LS_RUNE_BLUR_FLAGS),
            Triple("com.android.systemui.BasicRune", "BasicRune", BASIC_RUNE_BLUR_FLAGS)
        )
        for ((className, label, flags) in targets) {
            runCatching {
                val clazz = XposedHelpers.findClassIfExists(className, classLoader) ?: return@runCatching
                RuneFlags(clazz, flags).apply(TAG, packageName, label)
            }.onFailure { t ->
                XposedBridge.log("$TAG [$packageName]: Failed applying $label blur flags: $t")
            }
        }
    }

    private fun hookSemFloatingFeature(packageName: String, classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists(CLASS_SEM_FLOATING_FEATURE, classLoader) ?: return
        if (!hookedClasses.add(clazz)) return

        try {
            XposedBridge.hookAllMethods(
                clazz,
                "getBoolean",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        if (shouldForceFloatingTrue(key)) {
                            logKeyOnce(packageName, "SemFloatingFeature.getBoolean", key, "-> true")
                            param.result = true
                        } else if (isInterestingKey(key)) {
                            logKeyOnce(packageName, "SemFloatingFeature.getBoolean", key, "(passthrough)")
                        }
                    }
                }
            )

            XposedBridge.hookAllMethods(
                clazz,
                "getString",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val customString = FLOATING_STRING_OVERRIDES[key]
                        if (customString != null) {
                            logKeyOnce(packageName, "SemFloatingFeature.getString", key, "-> $customString")
                            param.result = customString
                        } else if (shouldForceFloatingTrue(key)) {
                            logKeyOnce(packageName, "SemFloatingFeature.getString", key, "-> TRUE")
                            param.result = "TRUE"
                        } else if (isInterestingKey(key)) {
                            logKeyOnce(packageName, "SemFloatingFeature.getString", key, "(passthrough)")
                        }
                    }
                }
            )

            XposedBridge.log("$TAG: Hooked $CLASS_SEM_FLOATING_FEATURE in $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed hooking $CLASS_SEM_FLOATING_FEATURE in $packageName: $t")
        }
    }

    private fun hookSemCscFeature(packageName: String, classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists(CLASS_SEM_CSC_FEATURE, classLoader) ?: return
        if (!hookedClasses.add(clazz)) return

        try {
            XposedBridge.hookAllMethods(
                clazz,
                "getBoolean",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val forced = CSC_BOOL_OVERRIDES[key]
                        if (forced != null) {
                            logKeyOnce(packageName, "SemCscFeature.getBoolean", key, "-> $forced")
                            param.result = forced
                        } else if (shouldForceCscTrue(key)) {
                            logKeyOnce(packageName, "SemCscFeature.getBoolean", key, "-> true")
                            param.result = true
                        } else if (isInterestingKey(key)) {
                            logKeyOnce(packageName, "SemCscFeature.getBoolean", key, "(passthrough)")
                        }
                    }
                }
            )

            XposedBridge.hookAllMethods(
                clazz,
                "getString",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val forced = CSC_BOOL_OVERRIDES[key]
                        if (forced != null) {
                            val strVal = if (forced) "TRUE" else "FALSE"
                            logKeyOnce(packageName, "SemCscFeature.getString", key, "-> $strVal")
                            param.result = strVal
                        } else if (shouldForceCscTrue(key)) {
                            logKeyOnce(packageName, "SemCscFeature.getString", key, "-> TRUE")
                            param.result = "TRUE"
                        } else if (isInterestingKey(key)) {
                            logKeyOnce(packageName, "SemCscFeature.getString", key, "(passthrough)")
                        }
                    }
                }
            )

            XposedBridge.log("$TAG: Hooked $CLASS_SEM_CSC_FEATURE in $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed hooking $CLASS_SEM_CSC_FEATURE in $packageName: $t")
        }
    }

    private fun hookSystemProperties(packageName: String, classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists(CLASS_SYSTEM_PROPERTIES, classLoader) ?: return
        if (!hookedClasses.add(clazz)) return

        try {
            XposedBridge.hookAllMethods(
                clazz,
                "getBoolean",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val override = SYSPROP_BOOL_OVERRIDES[key] ?: return
                        logKeyOnce(packageName, "SystemProperties.getBoolean", key, "-> $override")
                        param.result = override
                    }
                }
            )

            XposedBridge.hookAllMethods(
                clazz,
                "getInt",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val override = SYSPROP_INT_OVERRIDES[key] ?: return
                        logKeyOnce(packageName, "SystemProperties.getInt", key, "-> $override")
                        param.result = override
                    }
                }
            )

            XposedBridge.hookAllMethods(
                clazz,
                "get",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = extractKey(param.args) ?: return
                        val override = SYSPROP_STRING_OVERRIDES[key] ?: return
                        logKeyOnce(packageName, "SystemProperties.get", key, "-> $override")
                        param.result = override
                    }
                }
            )

            XposedBridge.log("$TAG: Hooked $CLASS_SYSTEM_PROPERTIES in $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed hooking $CLASS_SYSTEM_PROPERTIES in $packageName: $t")
        }
    }

    private fun hookCrossWindowBlurListeners(packageName: String, classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists(CLASS_CROSS_WINDOW_BLUR_LISTENERS, classLoader) ?: return
        if (!hookedClasses.add(clazz)) return

        try {
            runCatching {
                XposedHelpers.setStaticBooleanField(clazz, "CROSS_WINDOW_BLUR_SUPPORTED", true)
            }

            XposedBridge.hookAllMethods(
                clazz,
                "isCrossWindowBlurEnabled",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = true
                    }
                }
            )

            XposedBridge.log("$TAG: Hooked $CLASS_CROSS_WINDOW_BLUR_LISTENERS in $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed hooking $CLASS_CROSS_WINDOW_BLUR_LISTENERS in $packageName: $t")
        }
    }

    private fun hookActivityManager(packageName: String, classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists(CLASS_ACTIVITY_MANAGER, classLoader) ?: return
        if (!hookedClasses.add(clazz)) return

        try {
            XposedBridge.hookAllMethods(
                clazz,
                "isHighEndGfx",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = true
                    }
                }
            )

            XposedBridge.log("$TAG: Hooked $CLASS_ACTIVITY_MANAGER in $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed hooking $CLASS_ACTIVITY_MANAGER in $packageName: $t")
        }
    }

    private fun extractKey(args: Array<Any?>?): String? {
        if (args == null) return null
        for (arg in args) {
            if (arg is String) {
                return arg
            }
        }
        return null
    }

    private fun logKeyOnce(packageName: String, source: String, key: String, detail: String) {
        val token = "$packageName|$source|$key"
        if (loggedKeys.add(token)) {
            XposedBridge.log("$TAG [$packageName]: $source($key) $detail")
        }
    }

    private fun isInterestingKey(key: String): Boolean {
        val upper = key.uppercase()
        return upper.contains("BLUR") ||
            upper.contains("3D_SURFACE") ||
            upper.contains("HIGH_END") ||
            upper.contains("GRAPHICS_SUPPORT") ||
            upper.contains("ZERO_PAGE") ||
            upper.contains("DISCOVER") ||
            upper.contains("MAGAZINE")
    }

    private fun shouldForceFloatingTrue(key: String): Boolean {
        if (key in FLOATING_FORCE_TRUE_KEYS) return true

        val upper = key.uppercase()
        if (EXCLUDED_SUBSTRINGS.any { upper.contains(it) }) return false

        if (upper.startsWith("SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_") &&
            (upper.contains("BLUR") || upper.contains("3D_SURFACE_TRANSITION") || upper.contains("HIGH_END"))
        ) {
            return true
        }

        if (upper.startsWith("SEC_FLOATING_FEATURE_") &&
            upper.contains("_SUPPORT_") &&
            (upper.contains("PARTIAL_BLUR") ||
                upper.contains("LIVE_BLUR") ||
                upper.contains("REALTIME_BLUR") ||
                upper.contains("GPU_BLUR") ||
                upper.contains("3D_SURFACE_TRANSITION") ||
                upper.contains("HIGH_END_UX"))
        ) {
            return true
        }

        return false
    }

    private fun shouldForceCscTrue(key: String): Boolean {
        if (key in CSC_FORCE_TRUE_KEYS) return true

        val upper = key.uppercase()
        if (EXCLUDED_SUBSTRINGS.any { upper.contains(it) }) return false

        if (upper.startsWith("CSCFEATURE_") &&
            upper.contains("SUPPORT") &&
            (upper.contains("BLUR") ||
                upper.contains("3DSURFACETRANSITION") ||
                upper.contains("3D_SURFACE_TRANSITION") ||
                upper.contains("HIGHENDUX") ||
                upper.contains("HIGH_END_UX"))
        ) {
            return true
        }

        return false
    }

    companion object {
        private const val TAG = "TabS6LiteLiveBlur"
        private const val CLASS_SEM_FLOATING_FEATURE = "com.samsung.android.feature.SemFloatingFeature"
        private const val CLASS_SEM_CSC_FEATURE = "com.samsung.android.feature.SemCscFeature"
        private const val CLASS_SYSTEM_PROPERTIES = "android.os.SystemProperties"
        private const val CLASS_CROSS_WINDOW_BLUR_LISTENERS = "android.view.CrossWindowBlurListeners"
        private const val CLASS_ACTIVITY_MANAGER = "android.app.ActivityManager"

        private val hookedClasses = ConcurrentHashMap.newKeySet<Class<*>>()
        private val loggedKeys = ConcurrentHashMap.newKeySet<String>()
        private val coreHooksInstalled = AtomicBoolean(false)
        private val sysUiRunesApplied = AtomicBoolean(false)
        private val firstSubmissionLogged = AtomicBoolean(false)
        private val firstNativeRegionsLogged = AtomicBoolean(false)
        private val firstWindowBlurLogged = AtomicBoolean(false)
        private val firstBuilderRadiusLogged = AtomicBoolean(false)
        private val firstBbdRadiusLogged = AtomicBoolean(false)
        private val firstSemBlurLogged = AtomicBoolean(false)

        private const val MAX_KAWASE_RADIUS = 50f

        // Android 13 SkiaGL only compiles the 5-tap diagonal Kawase shader (no Gaussian switch);
        // <= 50px is the physical sweet spot before the 5-tap kernel splits into visible stripes/dots.
        private fun tuneBlurRadius(rawRadius: Float): Float {
            if (rawRadius <= 0f) return 0f
            return if (rawRadius <= 34f) {
                rawRadius
            } else {
                min(MAX_KAWASE_RADIUS, 34f + (rawRadius - 34f) * 0.14f)
            }
        }

        private val VIEW_RUNE_BLUR_FLAGS = linkedMapOf(
            "VIEWCORE_WINDOW_BLUR_SUPPORTED" to true
        )

        private val CORE_RUNE_BLUR_FLAGS = linkedMapOf(
            "FW_WINDOW_BLUR_SUPPORTED" to true,
            "FW_STACKED_BLUR_SUPPORTED" to true,
            "FW_SUPPORT_VIEW_BLUR" to true,
            "FW_RESPECT_LIGHT_APPEARANCE_OF_BLURRING_WINDOW" to true,
            "FW_SCREENSHOT_CONTAINS_BLUR_LAYERS" to true
        )

        private val QP_RUNE_BLUR_FLAGS = linkedMapOf(
            "QUICK_PANEL_BLUR" to true,
            "QUICK_PANEL_BLUR_DEFAULT" to true,
            "QUICK_PANEL_BLUR_ANIMATION" to true,
            "QUICK_PANEL_BLUR_MASSIVE" to false
        )

        private val LS_RUNE_BLUR_FLAGS = linkedMapOf(
            "LS_BLUR" to true,
            "LS_CAPTURED_BLUR" to false
        )

        private val BASIC_RUNE_BLUR_FLAGS = linkedMapOf(
            "SUPPORT_BLUR_EFFECT" to true,
            "SUPPORT_CAPTURED_BLUR" to false
        )

        private val EXCLUDED_SUBSTRINGS = setOf(
            "DISABLE",
            "LOW_END",
            "LOWEND",
            "LEGACY",
            "CAPTURED_BLUR"
        )

        private val SYSPROP_BOOL_OVERRIDES = mapOf(
            "ro.surface_flinger.supports_background_blur" to true,
            "ro.sf.blurs_are_expensive" to false,
            "persist.sys.sf.disable_blurs" to false,
            "ro.launcher.blur.appLaunch" to true
        )

        private val SYSPROP_INT_OVERRIDES = mapOf(
            "ro.surface_flinger.supports_background_blur" to 1,
            "ro.sf.blurs_are_expensive" to 0,
            "persist.sys.sf.disable_blurs" to 0,
            "ro.launcher.blur.appLaunch" to 1
        )

        private val SYSPROP_STRING_OVERRIDES = mapOf(
            "ro.surface_flinger.supports_background_blur" to "1",
            "ro.sf.blurs_are_expensive" to "0",
            "persist.sys.sf.disable_blurs" to "0",
            "ro.launcher.blur.appLaunch" to "1"
        )

        private val FLOATING_STRING_OVERRIDES = mapOf(
            "SEC_FLOATING_FEATURE_LAUNCHER_CONFIG_ANIMATION_TYPE" to "HighEnd",
            "SEC_FLOATING_FEATURE_COMMON_CONFIG_ANIMATION_TYPE" to "HighEnd",
            "SEC_FLOATING_FEATURE_SYSTEMUI_CONFIG_ANIMATION_TYPE" to "HighEnd",
            // Unlocks Google Discover on One UI Home's -1 (Media) page alongside Samsung Free
            "SEC_FLOATING_FEATURE_LAUNCHER_CONFIG_ZERO_PAGE_PACKAGE_NAMES" to
                "com.google.android.googlequicksearchbox,com.samsung.android.app.spage"
        )

        private val CSC_BOOL_OVERRIDES = mapOf(
            "CscFeature_GMS_DisableGoogleDiscover" to false
        )

        private val FLOATING_FORCE_TRUE_KEYS = setOf(
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_PARTIAL_BLUR",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_3D_SURFACE_TRANSITION_FLAG",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_REALTIME_BLUR",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_LIVE_BLUR",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_GPU_BLUR",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_BLUR",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_HIGH_END",
            "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_HIGH_END_UX",
            "SEC_FLOATING_FEATURE_COMMON_SUPPORT_HIGH_END_UX",
            "SEC_FLOATING_FEATURE_COMMON_CONFIG_HIGH_END",
            "SEC_FLOATING_FEATURE_COMMON_SUPPORT_HIGH_END_ANIMATION",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_HIGH_END_ANIMATION",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_WALLPAPER_BLUR",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_WALLPAPER_ZOOM",
            "SEC_FLOATING_FEATURE_SYSTEMUI_SUPPORT_HIGH_END_ANIMATION",
            "SEC_FLOATING_FEATURE_FRAMEWORK_SUPPORT_HIGH_END_ANIMATION",
            "SEC_FLOATING_FEATURE_SYSTEMUI_SUPPORT_BLUR",
            "SEC_FLOATING_FEATURE_SYSTEMUI_SUPPORT_LIVE_BLUR",
            "SEC_FLOATING_FEATURE_SYSTEMUI_SUPPORT_PARTIAL_BLUR",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_BLUR",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_LIVE_BLUR",
            "SEC_FLOATING_FEATURE_LAUNCHER_SUPPORT_PARTIAL_BLUR",
            "SEC_FLOATING_FEATURE_FRAMEWORK_SUPPORT_BLUR",
            "SEC_FLOATING_FEATURE_FRAMEWORK_SUPPORT_REALTIME_BLUR",
            "SEC_FLOATING_FEATURE_FRAMEWORK_SUPPORT_PARTIAL_BLUR"
        )

        private val CSC_FORCE_TRUE_KEYS = setOf(
            "CscFeature_Common_SupportBlur",
            "CscFeature_Common_SupportLiveBlur",
            "CscFeature_Common_SupportPartialBlur",
            "CscFeature_Common_SupportHighEndUx",
            "CscFeature_Common_SupportHighEndGraphics",
            "CscFeature_Graphics_SupportPartialBlur",
            "CscFeature_Graphics_SupportLiveBlur",
            "CscFeature_Graphics_Support3DSurfaceTransition",
            "CscFeature_SystemUI_SupportBlur",
            "CscFeature_SystemUI_SupportLiveBlur",
            "CscFeature_SystemUI_SupportPartialBlur",
            "CscFeature_Launcher_SupportBlur",
            "CscFeature_Launcher_SupportLiveBlur"
        )
    }
}
