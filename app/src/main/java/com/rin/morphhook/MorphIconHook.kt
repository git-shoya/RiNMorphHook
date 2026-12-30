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

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"

        private const val MORPH_ICON_CLASS = "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon"
        private const val SHOW_MORPH_BTN_METHOD = "W8"

        private val inW8 = ThreadLocal.withInitial { false }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PKGS) return
        val cl = lpparam.classLoader

        XposedBridge.log("$TAG Loaded into ${lpparam.packageName}")
        hookShowMorphBtnAndOverseas(cl)
        hookIsSupportMorphZeroLag(cl)
    }

    private fun hookShowMorphBtnAndOverseas(cl: ClassLoader) {
        val regionClass = XposedHelpers.findClassIfExists(REGION_CLASS, cl)
        val morphClass = XposedHelpers.findClassIfExists(MORPH_ICON_CLASS, cl)

        if (regionClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    regionClass,
                    OVERSEAS_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (inW8.get() == true) {
                                param.result = false
                            }
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook gm.gda.x(): $it") }
        }

        if (morphClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    morphClass,
                    SHOW_MORPH_BTN_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            inW8.set(true)
                            XposedBridge.log("$TAG MorphItemIcon.W8() entered")
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            inW8.set(false)
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook W8(): $it") }
        }
    }

    private fun hookIsSupportMorphZeroLag(cl: ClassLoader) {
        val presenterClass = XposedHelpers.findClassIfExists(PRESENTER_CLASS, cl) ?: return

        runCatching {
            XposedHelpers.findAndHookMethod(
                presenterClass,
                IS_SUPPORT_MORPH_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val info = runCatching {
                            XposedHelpers.callMethod(param.thisObject, GET_MORPH_INFO_METHOD)
                        }.getOrNull() ?: return

                        val container = runCatching {
                            XposedHelpers.callMethod(info, "getContainer") as? Long
                        }.getOrNull() ?: return

                        if (container != -101L) {
                            param.result = true
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook r7.gdk.K5(): $it") }
    }
}
