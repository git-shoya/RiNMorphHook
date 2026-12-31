package com.rin.morphhook

import android.view.LayoutInflater
import android.view.ViewGroup
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MorphIconHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[RiN-MorphHook]"
        private val inIconFactory = ThreadLocal.withInitial { false }
        private val morphScopeDepth = ThreadLocal.withInitial { 0 }
        private val layoutSwapLogged = AtomicBoolean(false)
        private val k5Logged = AtomicBoolean(false)
        private val w8Logged = AtomicBoolean(false)
        private val factoryLogCount = AtomicInteger(0)
        @Volatile
        private var cachedMorphLayoutId: Int = -1
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.launcher3" &&
            lpparam.packageName != "com.bbk.launcher2"
        ) return

        val cl = lpparam.classLoader
        XposedBridge.log("$TAG Loaded v8.4 into ${lpparam.packageName}")

        // 1. Swap AppIcon layout -> morph_app_icon (res/VS1.xml) inside vb.gdf.gdd
        val factoryClass = XposedHelpers.findClassIfExists("vb.gdf", cl)
        if (factoryClass != null) {
            XposedBridge.hookAllMethods(factoryClass, "gdd", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val isFolderPreview = (param.args.getOrNull(1) as? Boolean) ?: false
                    if (!isFolderPreview) {
                        inIconFactory.set(true)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    inIconFactory.set(false)
                    val view = param.result ?: return
                    if (factoryLogCount.incrementAndGet() <= 5) {
                        XposedBridge.log("$TAG vb.gdf.gdd -> ${view.javaClass.name}")
                    }
                }
            })
        }

        XposedBridge.hookAllMethods(LayoutInflater::class.java, "inflate", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (inIconFactory.get() != true) return
                val resId = param.args.getOrNull(0) as? Int ?: return
                if (resId == 0) return

                val inflater = param.thisObject as? LayoutInflater ?: return
                val ctx = inflater.context ?: return
                var targetId = cachedMorphLayoutId
                if (targetId == -1) {
                    val res = ctx.resources
                    var id = res.getIdentifier("morph_app_icon", "layout", ctx.packageName)
                    if (id == 0) {
                        id = res.getIdentifier("morph_app_icon", "layout", "com.bbk.launcher2")
                    }
                    cachedMorphLayoutId = id
                    targetId = id
                }

                if (targetId != 0 && resId != targetId) {
                    param.args[0] = targetId
                    if (layoutSwapLogged.compareAndSet(false, true)) {
                        XposedBridge.log("$TAG Swapped icon layout 0x${Integer.toHexString(resId)} -> morph_app_icon 0x${Integer.toHexString(targetId)}")
                    }
                }
            }
        })

        // 2. Scope helper for MorphItemIcon / DragView / MorphIconPresenter methods
        val scopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                morphScopeDepth.set((morphScopeDepth.get() ?: 0) + 1)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val next = (morphScopeDepth.get() ?: 0) - 1
                morphScopeDepth.set(if (next > 0) next else 0)
            }
        }

        // 3. Enable r7.gdk.K5() (isSupportMorph) & r7.gdj.n2() (draw morph handle)
        val presenterClass = XposedHelpers.findClassIfExists("r7.gdk", cl)
        if (presenterClass != null) {
            XposedBridge.hookAllMethods(presenterClass, "K5", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject ?: return
                    val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                    val safeMode = runCatching { XposedHelpers.callMethod(info, "isDisabledBySafeMode") as? Boolean }.getOrNull() ?: false
                    if (safeMode) return
                    val container = runCatching { XposedHelpers.callMethod(info, "getContainer") as? Long }.getOrNull() ?: return
                    if (container == -100L || container == -101L) {
                        param.result = true
                        if (k5Logged.compareAndSet(false, true)) {
                            XposedBridge.log("$TAG Enabled r7.gdk.K5() -> true (container=$container)")
                        }
                    }
                }
            })

            for (mName in listOf("O5", "t4", "i", "d5", "L5")) {
                runCatching { XposedBridge.hookAllMethods(presenterClass, mName, scopeHook) }
            }
        }

        val basePresenterClass = XposedHelpers.findClassIfExists("r7.gdj", cl)
        if (basePresenterClass != null && presenterClass != null) {
            XposedBridge.hookAllMethods(basePresenterClass, "n2", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject ?: return
                    if (!presenterClass.isInstance(self)) return
                    val icon = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull() ?: return
                    val isMorphBtnShow = runCatching { XposedHelpers.getBooleanField(icon, "D2") }.getOrDefault(false)
                    if (isMorphBtnShow) {
                        param.result = true
                    }
                }
            })
        }

        val morphIconClass = XposedHelpers.findClassIfExists("com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon", cl)
        if (morphIconClass != null) {
            for (mName in listOf("W8", "X8", "Z8", "P8", "onTouchEvent")) {
                runCatching { XposedBridge.hookAllMethods(morphIconClass, mName, scopeHook) }
            }
            XposedBridge.hookAllMethods(morphIconClass, "W8", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (w8Logged.compareAndSet(false, true)) {
                        XposedBridge.log("$TAG MorphItemIcon.W8() called (caller=${param.args.getOrNull(1)})")
                    }
                }
            })
        }

        val dragViewClass = XposedHelpers.findClassIfExists("com.bbk.launcher2.ui.dragndrop.gdj", cl)
        if (dragViewClass != null) {
            runCatching { XposedBridge.hookAllConstructors(dragViewClass, scopeHook) }
            runCatching { XposedBridge.hookAllMethods(dragViewClass, "showMorphBtn", scopeHook) }
        }

        // 4. Bypass h0(), Za(), and gm.gda.x() ONLY inside morph methods
        val envMainClass = XposedHelpers.findClassIfExists("com.bbk.launcher2.environment.LauncherEnvironmentManagerMain", cl)
        if (envMainClass != null) {
            XposedBridge.hookAllMethods(envMainClass, "h0", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if ((morphScopeDepth.get() ?: 0) > 0) {
                        param.result = false
                    }
                }
            })
            XposedBridge.hookAllMethods(envMainClass, "Za", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if ((morphScopeDepth.get() ?: 0) > 0) {
                        param.result = false
                    }
                }
            })
        }

        val gmGdaClass = XposedHelpers.findClassIfExists("gm.gda", cl)
        if (gmGdaClass != null) {
            gmGdaClass.declaredMethods.firstOrNull {
                it.name == "x" && it.parameterTypes.isEmpty() && !Modifier.isAbstract(it.modifiers)
            }?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if ((morphScopeDepth.get() ?: 0) > 0) {
                            param.result = false
                        }
                    }
                })
            }
        }
    }
}
