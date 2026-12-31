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
        private const val DRAG_SHOW_MORPH_BTN_METHOD = "showMorphBtn"

        private const val PRESENTER_CLASS = "r7.gdk"
        private const val FOLDER_PRESENTER_CLASS = "pb.c0"
        private const val IS_SUPPORT_MORPH_METHOD = "K5"
        private const val GET_MORPH_INFO_METHOD = "D5"
        private const val SHOW_BTN_IF_NEEDED_METHOD = "O5"

        private const val MORPH_ICON_CLASS = "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon"
        private const val ICON_SHOW_MORPH_BTN_METHOD = "W8"

        private const val EXTRA_ENTERED = "rin_v7_entered"

        private val inW8FirstCheck = ThreadLocal.withInitial { false }
        private val appIconScopeDepth = ThreadLocal.withInitial { 0 }
        private val logBudget = AtomicInteger(0)
        private val ctorLogged = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun logLimited(msg: String) {
            if (logBudget.incrementAndGet() <= 25) {
                XposedBridge.log("$TAG $msg")
            }
        }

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

        XposedBridge.log("$TAG Loaded v7.2 into ${lpparam.packageName}")
        hookOverseasAndW8(cl)
        hookDragAndEnvGates(cl)
        hookPresenterMorph(cl)
    }

    private fun hookOverseasAndW8(cl: ClassLoader) {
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
            }.onFailure { logLimited("Failed to hook gm.gda.x(): $it") }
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
                            logLimited("W8(args=${param.args?.size}) -> L8=$shown")
                        }
                    }
                )
            }.onFailure { logLimited("Failed to hook W8(): $it") }
        }
    }

    private fun hookDragAndEnvGates(cl: ClassLoader) {
        val dragClass = XposedHelpers.findClassIfExists(DRAG_VIEW_CLASS, cl)
        if (dragClass != null) {
            val dragScopeHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val hasFolderArg = param.args?.any {
                        it?.javaClass?.name?.contains("OriginFolder") == true
                    } == true
                    if (!hasFolderArg) {
                        enterScope(param)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    exitScope(param)
                }
            }

            dragClass.declaredConstructors.forEach { ctor ->
                runCatching {
                    val unhooks = XposedBridge.hookMethod(ctor, dragScopeHook)
                    if (ctorLogged.compareAndSet(false, true)) {
                        XposedBridge.log("$TAG v7.2 hooked gdj ctor -> $unhooks")
                    }
                }
            }

            runCatching {
                XposedBridge.hookAllMethods(
                    dragClass,
                    DRAG_SHOW_MORPH_BTN_METHOD,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            enterScope(param)
                            logLimited("gdj.showMorphBtn enter (args=${param.args?.size})")
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val btn = runCatching {
                                XposedHelpers.getObjectField(param.thisObject, "mMorphBtnIcon")
                            }.getOrNull()
                            val iconArg = param.args?.getOrNull(1)
                            val info = if (btn is android.view.View) {
                                val vis = btn.visibility
                                val alpha = btn.alpha
                                val w = btn.width
                                val h = btn.height
                                val lp = btn.layoutParams
                                val parentName = (btn.parent as? android.view.View)?.javaClass?.simpleName
                                    ?: btn.parent?.javaClass?.simpleName
                                if (vis != android.view.View.VISIBLE || alpha == 0f) {
                                    runCatching {
                                        btn.visibility = android.view.View.VISIBLE
                                        btn.alpha = 1f
                                        btn.bringToFront()
                                        btn.requestLayout()
                                        btn.invalidate()
                                    }
                                }
                                "${btn.javaClass.simpleName}(vis=$vis,a=$alpha,${w}x${h},lp=${lp?.width}x${lp?.height},parent=$parentName)"
                            } else {
                                btn?.javaClass?.name ?: "null"
                            }
                            logLimited("gdj.showMorphBtn exit -> btn=$info | icon=${iconArg?.javaClass?.simpleName}")
                            exitScope(param)
                        }
                    }
                )
            }.onFailure { logLimited("Failed to hook gdj.showMorphBtn: $it") }
        }

        val h0Hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (isInScope()) {
                    param.result = false
                    logLimited("Bypassed h0() -> false (depth=${appIconScopeDepth.get()})")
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
            runCatching { XposedBridge.hookAllMethods(cls, ENV_GATE_METHOD, h0Hook) }
                .onFailure { logLimited("Failed to hook $clsName.h0(): $it") }
            runCatching { XposedBridge.hookAllMethods(cls, ENV_ITEM_BLOCK_METHOD, zaHook) }
                .onFailure { logLimited("Failed to hook $clsName.Za(): $it") }
        }
    }

    private fun hookPresenterMorph(cl: ClassLoader) {
        val presenterClass = XposedHelpers.findClassIfExists(PRESENTER_CLASS, cl) ?: return

        runCatching {
            XposedBridge.hookAllMethods(
                presenterClass,
                SHOW_BTN_IF_NEEDED_METHOD,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.thisObject?.javaClass?.name == FOLDER_PRESENTER_CLASS) return
                        val eField = runCatching {
                            XposedHelpers.getBooleanField(param.thisObject, "e")
                        }.getOrNull()
                        logLimited("r7.gdk.O5() on ${param.thisObject?.javaClass?.name} | e=$eField")
                    }
                }
            )
        }.onFailure { logLimited("Failed to hook r7.gdk.O5(): $it") }

        runCatching {
            XposedBridge.hookAllMethods(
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
        }.onFailure { logLimited("Failed to hook r7.gdk.K5(): $it") }
    }
}
