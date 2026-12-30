package com.rin.morphhook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MorphIconHook : IXposedHookLoadPackage {

    companion object {
        private const val TARGET_PKG = "com.bbk.launcher2"
        private const val TAG = "[RiN-MorphHook]"

        private const val REGION_CLASS = "gm.gda"
        private const val OVERSEAS_METHOD = "x"
        private const val PRESENTER_GATE_METHOD = "r"

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"

        private const val STATE_SINGLETON_CLASS = "t5.gdd"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PKG) return
        val cl = lpparam.classLoader

        XposedBridge.log("$TAG Loaded into $TARGET_PKG")
        hookRegionChecks(cl)
        hookPresenterDiagnostics(cl)
    }

    private fun hookRegionChecks(cl: ClassLoader) {
        val regionClass = XposedHelpers.findClassIfExists(REGION_CLASS, cl) ?: run {
            XposedBridge.log("$TAG Class not found: $REGION_CLASS")
            return
        }

        // Bypass "showMorphBtn isOversea" in MorphItemIcon.W8() without flipping the whole launcher
        runCatching {
            XposedHelpers.findAndHookMethod(
                regionClass,
                OVERSEAS_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val isMorphCaller = Thread.currentThread().stackTrace.any { frame ->
                            frame.className.startsWith("com.bbk.launcher2.exploredesktop.") ||
                                frame.className == PRESENTER_CLASS
                        }
                        if (isMorphCaller) {
                            param.result = false
                            XposedBridge.log("$TAG gm.gda.x() -> false (morph caller)")
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook gm.gda.x(): $it") }

        // Bypass non-pb.c0 gate inside r7.gdk.K5() so regular app icons can morph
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
