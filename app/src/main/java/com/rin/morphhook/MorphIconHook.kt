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

        private const val ENV_MANAGER_CLASS = "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain"
        private const val ENV_GATE_METHOD = "h0"
        private const val ENV_ITEM_BLOCK_METHOD = "Za"

        private const val DRAG_VIEW_CLASS = "com.bbk.launcher2.ui.dragndrop.gdj"
        private const val DRAG_VIEW_BTN_CLASS = "com.bbk.launcher2.ui.dragndrop.gdj\$gdf"
        private const val DRAG_SHOW_MORPH_BTN_METHOD = "showMorphBtn"

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val FOLDER_PRESENTER_CLASS = "pb.c0"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"

        private const val MORPH_ICON_CLASS = "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon"
        private const val ICON_SHOW_MORPH_BTN_METHOD = "W8"

        private val inW8FirstCheck = ThreadLocal.withInitial { false }
        private val inAppIconMorphScope = ThreadLocal.withInitial { false }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PKGS) return
        val cl = lpparam.classLoader

        XposedBridge.log("$TAG Loaded v5 into ${lpparam.packageName}")
        hookShowMorphBtnAndOverseas(cl)
        hookAppIconDragAndEnvGate(cl)
        hookIsSupportMorphZeroLag(cl)
    }

    private fun hookShowMorphBtnAndOverseas(cl: ClassLoader) {
        val regionClass = XposedHelpers.findClassIfExists(REGION_CLASS, cl)
        if (regionClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    regionClass,
                    OVERSEAS_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (inW8FirstCheck.get() == true) {
                                inW8FirstCheck.set(false)
                                param.result = false
                            }
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook gm.gda.x(): $it") }
        }

        val morphClass = XposedHelpers.findClassIfExists(MORPH_ICON_CLASS, cl)
        if (morphClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    morphClass,
                    ICON_SHOW_MORPH_BTN_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            inW8FirstCheck.set(true)
                            XposedBridge.log("$TAG MorphItemIcon.W8(${param.args?.joinToString()}) entered")
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            inW8FirstCheck.set(false)
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook W8(): $it") }
        }
    }

    private fun hookAppIconDragAndEnvGate(cl: ClassLoader) {
        val dragClass = XposedHelpers.findClassIfExists(DRAG_VIEW_CLASS, cl)
        val dragBtnClass = XposedHelpers.findClassIfExists(DRAG_VIEW_BTN_CLASS, cl)
        val presenterClass = XposedHelpers.findClassIfExists(PRESENTER_CLASS, cl)
        val envClass = XposedHelpers.findClassIfExists(ENV_MANAGER_CLASS, cl)

        if (dragClass != null) {
            val dragScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val isFolder = param.args?.any {
                        it?.javaClass?.name?.contains("OriginFolder") == true
                    } == true
                    if (!isFolder) {
                        inAppIconMorphScope.set(true)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    inAppIconMorphScope.set(false)
                }
            }

            dragClass.declaredConstructors.forEach { ctor ->
                runCatching { XposedBridge.hookMethod(ctor, dragScopeHook) }
            }
            dragClass.declaredMethods.forEach { method ->
                runCatching { XposedBridge.hookMethod(method, dragScopeHook) }
            }

            runCatching {
                XposedBridge.hookAllMethods(
                    dragClass,
                    DRAG_SHOW_MORPH_BTN_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val morphIcon = param.args?.getOrNull(1)
                            if (morphIcon != null) {
                                inAppIconMorphScope.set(true)
                                XposedBridge.log("$TAG gdj.showMorphBtn entered for $morphIcon")
                            }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            inAppIconMorphScope.set(false)
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook gdj.showMorphBtn: $it") }
        }

        if (dragBtnClass != null) {
            val btnScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    inAppIconMorphScope.set(true)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    inAppIconMorphScope.set(false)
                }
            }
            dragBtnClass.declaredMethods.forEach { method ->
                runCatching { XposedBridge.hookMethod(method, btnScopeHook) }
            }
        }

        if (presenterClass != null) {
            val presenterScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.thisObject?.javaClass?.name != FOLDER_PRESENTER_CLASS) {
                        inAppIconMorphScope.set(true)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    inAppIconMorphScope.set(false)
                }
            }

            presenterClass.declaredMethods.forEach { method ->
                runCatching { XposedBridge.hookMethod(method, presenterScopeHook) }
            }
        }

        if (envClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    envClass,
                    ENV_GATE_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (inAppIconMorphScope.get() == true) {
                                param.result = false
                            }
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook LauncherEnvironmentManagerMain.h0(): $it") }

            runCatching {
                XposedHelpers.hookAllMethods(
                    envClass,
                    ENV_ITEM_BLOCK_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (inAppIconMorphScope.get() == true) {
                                param.result = false
                            }
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook LauncherEnvironmentManagerMain.Za(): $it") }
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
                        if (param.thisObject?.javaClass?.name == FOLDER_PRESENTER_CLASS) return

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
