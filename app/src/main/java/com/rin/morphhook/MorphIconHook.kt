package com.rin.morphhook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MorphIconHook : IXposedHookLoadPackage {

    companion object {
        private val TARGET_PKGS = setOf("com.android.launcher3", "com.bbk.launcher2")
        private const val TAG = "[RiN-MorphHook]"

        private const val REGION_CLASS = "gm.gda"
        private const val OVERSEAS_METHOD = "x"
        private const val PRESENTER_GATE_METHOD = "r"

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"

        private const val MORPH_ICON_CLASS = "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon"
        private const val SHOW_MORPH_BTN_METHOD = "W8"

        private const val STATE_SINGLETON_CLASS = "t5.gdd"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PKGS) return
        val cl = lpparam.classLoader

        XposedBridge.log("$TAG Loaded into ${lpparam.packageName}")
        hookRegionChecks(cl)
        hookShowMorphBtnLogger(cl)
        hookPresenterDiagnostics(cl)
    }

    private fun hookRegionChecks(cl: ClassLoader) {
        val regionClass = XposedHelpers.findClassIfExists(REGION_CLASS, cl) ?: run {
            XposedBridge.log("$TAG Class not found: $REGION_CLASS")
            return
        }

        // Only spoof gm.gda.x() inside MorphItemIcon.W8() — never during launcher startup
        runCatching {
            XposedHelpers.findAndHookMethod(
                regionClass,
                OVERSEAS_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val fromW8 = Thread.currentThread().stackTrace.any { frame ->
                            frame.className == MORPH_ICON_CLASS &&
                                frame.methodName == SHOW_MORPH_BTN_METHOD
                        }
                        if (fromW8) {
                            param.result = false
                            XposedBridge.log("$TAG gm.gda.x() -> false (inside MorphItemIcon.W8)")
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook gm.gda.x(): $it") }

        // Only spoof gm.gda.r() inside r7.gdk.K5()
        runCatching {
            XposedHelpers.findAndHookMethod(
                regionClass,
                PRESENTER_GATE_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val fromK5 = Thread.currentThread().stackTrace.any { frame ->
                            frame.className == PRESENTER_CLASS &&
                                frame.methodName == IS_SUPPORT_MORPH_METHOD
                        }
                        if (fromK5) {
                            param.result = false
                            XposedBridge.log("$TAG gm.gda.r() -> false (inside r7.gdk.K5)")
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook gm.gda.r(): $it") }
    }

    private fun hookShowMorphBtnLogger(cl: ClassLoader) {
        val morphClass = XposedHelpers.findClassIfExists(MORPH_ICON_CLASS, cl) ?: run {
            XposedBridge.log("$TAG Class not found: $MORPH_ICON_CLASS")
            return
        }

        runCatching {
            XposedBridge.hookAllMethods(
                morphClass,
                SHOW_MORPH_BTN_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        XposedBridge.log("$TAG MorphItemIcon.W8() called")
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook W8(): $it") }
    }

    private fun hookPresenterDiagnostics(cl: ClassLoader) {
        val presenterClass = XposedHelpers.findClassIfExists(PRESENTER_CLASS, cl) ?: run {
            XposedBridge.log("$TAG Class not found: $PRESENTER_CLASS")
            return
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                presenterClass,
                IS_SUPPORT_MORPH_METHOD,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val supported = param.result as? Boolean ?: false
                        val presenterName = param.thisObject?.javaClass?.name ?: "unknown"

                        if (supported) {
                            XposedBridge.log("$TAG K5()=true on $presenterName")
                            return
                        }

                        val morphInfo = runCatching {
                            XposedHelpers.callMethod(param.thisObject, GET_MORPH_INFO_METHOD)
                        }.getOrNull()

                        val container = runCatching {
                            morphInfo?.let { XposedHelpers.callMethod(it, "getContainer") }
                        }.getOrNull()

                        val blockedByT5 = runCatching {
                            val singletonClass = XposedHelpers.findClass(STATE_SINGLETON_CLASS, cl)
                            val instance = XposedHelpers.callStaticMethod(singletonClass, "gdh")
                            XposedHelpers.callMethod(instance, "gdj")
                        }.getOrNull()

                        XposedBridge.log(
                            "$TAG K5()=false on $presenterName | D5=${morphInfo != null} | t5.gdj=$blockedByT5 | container=$container"
                        )
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook r7.gdk.K5(): $it") }
    }
}
