package com.rin.morphhook

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MorphIconHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[RiN-MorphHook]"
        private val inIconFactory = ThreadLocal.withInitial { false }
        private val morphScopeDepth = ThreadLocal.withInitial { 0 }
        private val presenterSwapMap: MutableMap<Any, Any> =
            Collections.synchronizedMap(WeakHashMap())

        private val layoutSwapLogged = AtomicBoolean(false)
        private val presenterSwapLogged = AtomicBoolean(false)
        private val k5Logged = AtomicBoolean(false)
        private val w8Logged = AtomicBoolean(false)
        private val dragShowBtnLogged = AtomicBoolean(false)
        private val doMorphLogged = AtomicBoolean(false)
        private val j5LogCount = AtomicInteger(0)
        private val factoryLogCount = AtomicInteger(0)

        @Volatile
        private var cachedMorphLayoutId: Int = -1
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.launcher3" &&
            lpparam.packageName != "com.bbk.launcher2"
        ) return

        val cl = lpparam.classLoader
        XposedBridge.log("$TAG Loaded v8.7 into ${lpparam.packageName}")

        val morphIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon", cl
        )
        val presenterClass = XposedHelpers.findClassIfExists("r7.gdk", cl)
        val basePresenterClass = XposedHelpers.findClassIfExists("r7.gdj", cl)
        val shortcutIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.ui.icon.ShortcutIcon", cl
        )
        val itemInfoBaseClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherIcon.data.info.gdh", cl
        )

        // 1. Swap AppIcon layout -> morph_app_icon (0x7f0c010b) inside vb.gdf.gdd
        val factoryClass = XposedHelpers.findClassIfExists("vb.gdf", cl)
        if (factoryClass != null) {
            XposedBridge.hookAllMethods(factoryClass, "gdd", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val originFolderIcon = param.args.getOrNull(2)
                    if (originFolderIcon == null) {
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
                        XposedBridge.log(
                            "$TAG Swapped icon layout 0x${Integer.toHexString(resId)} -> morph_app_icon 0x${Integer.toHexString(targetId)}"
                        )
                    }
                }
            }
        })

        // 2. Upgrade r7.gdc -> r7.gdk (MorphIconPresenter) when attached to MorphItemIcon
        if (shortcutIconClass != null && morphIconClass != null && presenterClass != null) {
            XposedBridge.hookAllMethods(shortcutIconClass, "setPresenter", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (!morphIconClass.isInstance(view)) return
                    val oldPresenter = param.args.getOrNull(0) ?: return
                    if (presenterClass.isInstance(oldPresenter)) return

                    val existing = presenterSwapMap[oldPresenter]
                    if (existing != null) {
                        param.args[0] = existing
                        return
                    }

                    val morphPresenter = runCatching {
                        val ctor = presenterClass.declaredConstructors.firstOrNull {
                            it.parameterTypes.size == 2 &&
                                Context::class.java.isAssignableFrom(it.parameterTypes[0])
                        }
                        if (ctor != null) {
                            ctor.isAccessible = true
                            ctor.newInstance(view.context.applicationContext, view)
                        } else {
                            XposedHelpers.newInstance(
                                presenterClass, view.context.applicationContext, view
                            )
                        }
                    }.onFailure { err ->
                        XposedBridge.log("$TAG Failed to instantiate r7.gdk: ${err.message}")
                    }.getOrNull() ?: return

                    presenterSwapMap[oldPresenter] = morphPresenter
                    param.args[0] = morphPresenter
                    if (presenterSwapLogged.compareAndSet(false, true)) {
                        XposedBridge.log(
                            "$TAG Upgraded presenter ${oldPresenter.javaClass.name} -> ${morphPresenter.javaClass.name}"
                        )
                    }
                }
            })
        }

        if (itemInfoBaseClass != null) {
            val infoPresenterSwapHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val oldPresenter = param.args.getOrNull(0) ?: return
                    val mapped = presenterSwapMap[oldPresenter]
                    if (mapped != null) {
                        param.args[0] = mapped
                    }
                }
            }
            for (setter in listOf(
                "setInfoVewPresenter",
                "setInfoPreViewPresenter",
                "setTaskbarItemPreviewInfoPresenter"
            )) {
                runCatching {
                    XposedBridge.hookAllMethods(itemInfoBaseClass, setter, infoPresenterSwapHook)
                }
            }
        }

        if (basePresenterClass != null) {
            XposedBridge.hookAllMethods(basePresenterClass, "X3", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject ?: return
                    val mapped = presenterSwapMap[self] ?: return
                    XposedHelpers.callMethod(
                        mapped, "X3", param.args.getOrNull(0), param.args.getOrNull(1)
                    )
                    param.result = null
                }
            })
        }

        // 3. Scope helper for MorphItemIcon / DragView / MorphIconPresenter / MorphResizeView
        val scopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                morphScopeDepth.set((morphScopeDepth.get() ?: 0) + 1)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val next = (morphScopeDepth.get() ?: 0) - 1
                morphScopeDepth.set(if (next > 0) next else 0)
            }
        }

        // 4. Enable r7.gdk.K5() (isSupportMorph) & r7.gdj.n2() (draw morph handle)
        if (presenterClass != null) {
            XposedBridge.hookAllMethods(presenterClass, "K5", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject ?: return
                    val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                    val safeMode = runCatching {
                        XposedHelpers.callMethod(info, "isDisabledBySafeMode") as? Boolean
                    }.getOrNull() ?: false
                    if (safeMode) return
                    val container = runCatching {
                        XposedHelpers.callMethod(info, "getContainer") as? Long
                    }.getOrNull() ?: return
                    if (container == -100L || container == -101L) {
                        param.result = true
                        if (k5Logged.compareAndSet(false, true)) {
                            XposedBridge.log("$TAG Enabled r7.gdk.K5() -> true (container=$container)")
                        }
                    }
                }
            })

            XposedBridge.hookAllMethods(presenterClass, "J5", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (j5LogCount.incrementAndGet() <= 5) {
                        XposedBridge.log("$TAG r7.gdk.J5() -> ${param.result}")
                    }
                }
            })

            XposedBridge.hookAllMethods(presenterClass, "i", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (doMorphLogged.compareAndSet(false, true)) {
                        XposedBridge.log("$TAG r7.gdk.i() (doMorph) triggered!")
                    }
                }
            })

            for (mName in listOf("O5", "t4", "i", "d5", "L5", "J5")) {
                runCatching { XposedBridge.hookAllMethods(presenterClass, mName, scopeHook) }
            }
        }

        if (basePresenterClass != null && presenterClass != null) {
            XposedBridge.hookAllMethods(basePresenterClass, "n2", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject ?: return
                    if (!presenterClass.isInstance(self)) return
                    val icon = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull() ?: return
                    val isMorphBtnShow = runCatching {
                        XposedHelpers.getBooleanField(icon, "D2")
                    }.getOrDefault(false)
                    if (isMorphBtnShow) {
                        param.result = true
                    }
                }
            })
        }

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
            runCatching {
                XposedBridge.hookAllMethods(dragViewClass, "showMorphBtn", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (dragShowBtnLogged.compareAndSet(false, true)) {
                            XposedBridge.log("$TAG DragView.showMorphBtn() triggered!")
                        }
                    }
                })
            }
        }

        val resizeViewClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.exploredesktop.ui.icon.MorphResizeView", cl
        )
        if (resizeViewClass != null) {
            // Do NOT scope gdj() so u7.gdq.gdi() keeps Global ROM's active layout ID
            for (mName in listOf("gdi", "gdb")) {
                runCatching { XposedBridge.hookAllMethods(resizeViewClass, mName, scopeHook) }
            }
            runCatching {
                XposedBridge.hookAllMethods(resizeViewClass, "gdj", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        XposedBridge.log("$TAG MorphResizeView.gdj() opened")
                    }
                })
            }
        }

        // Guard a3.gdh.x() against null CellAdapter$gdg entries
        val cellAdapterClass = XposedHelpers.findClassIfExists("a3.gdh", cl)
        val cellPairClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherCommon.ui.layout.CellAdapter\$gdh", cl
        )
        if (cellAdapterClass != null && cellPairClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(cellAdapterClass, "x", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable is NullPointerException) {
                            val fallbackSize = runCatching {
                                val u7Gdd = XposedHelpers.findClass("u7.gdd", cl)
                                val env = XposedHelpers.callStaticMethod(u7Gdd, "gdq")
                                XposedHelpers.callMethod(env, "c1") as Int
                            }.getOrDefault(144)
                            param.throwable = null
                            param.result = XposedHelpers.newInstance(
                                cellPairClass, fallbackSize, fallbackSize
                            )
                        }
                    }
                })
            }
        }

        // 5. Bypass h0(), Za(), and gm.gda.x() ONLY inside morph methods
        val envMainClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain", cl
        )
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
