package com.rin.morphhook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicInteger

class MorphIconHook : IXposedHookLoadPackage {

    companion object {
        private val TARGET_PKGS = setOf("com.android.launcher3", "com.bbk.launcher2")
        private const val TAG = "[RiN-MorphHook]"

        private const val REGION_CLASS = "gm.gda"
        private const val OVERSEAS_METHOD = "x"

        private const val ENV_MANAGER_MAIN_CLASS = "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain"
        private const val ENV_MANAGER_SUB_CLASS = "com.bbk.launcher2.environment.LauncherEnvironmentManager"
        private const val ENV_GATE_METHOD = "h0"
        private const val ENV_ITEM_BLOCK_METHOD = "Za"

        private const val DRAG_VIEW_CLASS = "com.bbk.launcher2.ui.dragndrop.gdj"
        private const val DRAG_VIEW_BTN_CLASS = "com.bbk.launcher2.ui.dragndrop.gdj\$gdf"
        private const val DRAG_SHOW_MORPH_BTN_METHOD = "showMorphBtn"

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val FOLDER_PRESENTER_CLASS = "pb.c0"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"
        private const val SHOW_BTN_IF_NEEDED_METHOD = "O5"

        private const val MORPH_ICON_CLASS = "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon"
        private const val ICON_SHOW_MORPH_BTN_METHOD = "W8"

        private const val EXTRA_ENTERED = "rin_entered"

        private val inW8FirstCheck = ThreadLocal.withInitial { false }
        private val appIconScopeDepth = ThreadLocal.withInitial { 0 }
        private val h0BypassLogCount = AtomicInteger(0)

        private fun enterScope(param: XC_MethodHook.MethodHookParam) {
            appIconScopeDepth.set((appIconScopeDepth.get() ?: 0) + 1)
            param.setObjectExtra(EXTRA_ENTERED, true)
        }

        private fun exitScope(param: XC_MethodHook.MethodHookParam) {
            if (param.getObjectExtra(EXTRA_ENTERED) == true) {
                val next = (appIconScopeDepth.get() ?: 0) - 1
                appIconScopeDepth.set(if (next > 0) next else 0)
            }
        }

        private fun isInScope(): Boolean = (appIconScopeDepth.get() ?: 0) > 0
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PKGS) return
        val cl = lpparam.classLoader

        XposedBridge.log("$TAG Loaded v6 into ${lpparam.packageName}")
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
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            inW8FirstCheck.set(false)
                            val shown = runCatching {
                                XposedHelpers.callMethod(param.thisObject, "L8")
                            }.getOrNull()
                            XposedBridge.log("$TAG W8(${param.args?.joinToString()}) -> L8=$shown")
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

        if (dragClass != null) {
            val dragScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val argHasFolder = param.args?.any {
                        it?.javaClass?.name?.contains("OriginFolder") == true
                    } == true
                    val originIsFolder = runCatching {
                        XposedHelpers.getObjectField(param.thisObject, "mOriginView")
                            ?.javaClass?.name?.contains("OriginFolder") == true
                    }.getOrDefault(false)
                    if (!argHasFolder && !originIsFolder) {
                        enterScope(param)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitScope(param)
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
                                enterScope(param)
                            }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val morphIcon = param.args?.getOrNull(1)
                            if (morphIcon != null) {
                                val btn = runCatching {
                                    XposedHelpers.getObjectField(param.thisObject, "mMorphBtnIcon")
                                }.getOrNull()
                                XposedBridge.log("$TAG gdj.showMorphBtn finished -> mMorphBtnIcon=${btn != null}")
                            }
                            exitScope(param)
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook gdj.showMorphBtn: $it") }
        }

        if (dragBtnClass != null) {
            val btnScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    enterScope(param)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitScope(param)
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
                        enterScope(param)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitScope(param)
                }
            }

            presenterClass.declaredMethods.forEach { method ->
                runCatching { XposedBridge.hookMethod(method, presenterScopeHook) }
            }

            runCatching {
                XposedHelpers.findAndHookMethod(
                    presenterClass,
                    SHOW_BTN_IF_NEEDED_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.thisObject?.javaClass?.name == FOLDER_PRESENTER_CLASS) return
                            val shouldShow = runCatching {
                                XposedHelpers.getBooleanField(param.thisObject, "e")
                            }.getOrNull()
                            XposedBridge.log("$TAG r7.gdk.O5() on ${param.thisObject?.javaClass?.name} | e=$shouldShow")
                        }
                    }
                )
            }.onFailure { XposedBridge.log("$TAG Failed to hook r7.gdk.O5(): $it") }
        }

        val h0Hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (isInScope()) {
                    param.result = false
                    if (h0BypassLogCount.incrementAndGet() <= 10) {
                        XposedBridge.log("$TAG Bypassed h0() -> false (depth=${appIconScopeDepth.get()})")
                    }
                }
            }
        }

        val zaHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (isInScope()) {
                    param.result = false
                }
            }
        }

        listOf(ENV_MANAGER_MAIN_CLASS, ENV_MANAGER_SUB_CLASS).forEach { clsName ->
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@forEach
            if (cls.declaredMethods.any { it.name == ENV_GATE_METHOD && it.parameterTypes.isEmpty() }) {
                runCatching { XposedHelpers.findAndHookMethod(cls, ENV_GATE_METHOD, h0Hook) }
                    .onFailure { XposedBridge.log("$TAG Failed to hook $clsName.h0(): $it") }
            }
            if (cls.declaredMethods.any { it.name == ENV_ITEM_BLOCK_METHOD }) {
                runCatching { XposedBridge.hookAllMethods(cls, ENV_ITEM_BLOCK_METHOD, zaHook) }
                    .onFailure { XposedBridge.log("$TAG Failed to hook $clsName.Za(): $it") }
            }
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

                        if (container != -101L && container != -201L) {
                            param.result = true
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log("$TAG Failed to hook r7.gdk.K5(): $it") }
    }
}
