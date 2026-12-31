package com.rin.morphhook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
        private val folderAnimScopeDepth = ThreadLocal.withInitial { 0 }
        private val presenterSwapMap: MutableMap<Any, Any> =
            Collections.synchronizedMap(WeakHashMap())
        private val presenterTargetSpan: MutableMap<Any, IntArray> =
            Collections.synchronizedMap(WeakHashMap())

        private val layoutSwapLogged = AtomicBoolean(false)
        private val presenterSwapLogged = AtomicBoolean(false)
        private val k5Logged = AtomicBoolean(false)
        private val drawableWrapLogged = AtomicBoolean(false)
        private val factoryLogCount = AtomicInteger(0)

        @Volatile
        private var cachedMorphLayoutId: Int = -1
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.launcher3" &&
            lpparam.packageName != "com.bbk.launcher2"
        ) return

        val cl = lpparam.classLoader
        XposedBridge.log("$TAG Loaded v8.33 into ${lpparam.packageName}")

        val morphIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon", cl
        )
        val presenterClass = XposedHelpers.findClassIfExists("r7.gdk", cl)
        val folderPresenterClass = XposedHelpers.findClassIfExists("pb.c0", cl)
        val basePresenterClass = XposedHelpers.findClassIfExists("r7.gdj", cl)
        val shortcutIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.ui.icon.ShortcutIcon", cl
        )
        val itemInfoBaseClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherIcon.data.info.gdh", cl
        )

        // 1. Swap AppIcon layout -> morph_app_icon (0x7f0c010b) ONLY for desktop icons (OriginFolderIcon == null)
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

        // 3. Scope helpers
        val scopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                morphScopeDepth.set((morphScopeDepth.get() ?: 0) + 1)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val next = (morphScopeDepth.get() ?: 0) - 1
                morphScopeDepth.set(if (next > 0) next else 0)
            }
        }

        val folderAnimScopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                folderAnimScopeDepth.set((folderAnimScopeDepth.get() ?: 0) + 1)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val next = (folderAnimScopeDepth.get() ?: 0) - 1
                folderAnimScopeDepth.set(if (next > 0) next else 0)
            }
        }

        // 4. Enable r7.gdk.K5(), wrap non-BitmapDrawable in r7.gdk.f(), and scope morph methods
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

            // Fix ClassCastException: u7.gds cannot be cast to BitmapDrawable in r7.gdk.P4()
            XposedBridge.hookAllMethods(presenterClass, "f", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val drawable = param.result as? Drawable ?: return
                    if (drawable is BitmapDrawable) return
                    val self = param.thisObject ?: return
                    val ctx = runCatching {
                        XposedHelpers.getObjectField(self, "gda") as? Context
                    }.getOrNull() ?: return

                    val bitmap = runCatching {
                        val gdjClass = XposedHelpers.findClassIfExists("u7.gdj", cl)
                        if (gdjClass != null) {
                            XposedHelpers.callStaticMethod(gdjClass, "gdg", drawable) as? Bitmap
                        } else null
                    }.getOrNull() ?: run {
                        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 144
                        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 144
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                            val canvas = Canvas(bmp)
                            drawable.setBounds(0, 0, w, h)
                            drawable.draw(canvas)
                        }
                    }

                    val wrapped = runCatching {
                        val kClass = XposedHelpers.findClassIfExists(
                            "com.bbk.launcher2.launcherCommon.util.k", cl
                        )
                        if (kClass != null) {
                            XposedHelpers.newInstance(kClass, ctx.resources, bitmap) as? BitmapDrawable
                        } else null
                    }.getOrNull() ?: BitmapDrawable(ctx.resources, bitmap)

                    var finalDrawable: BitmapDrawable = wrapped
                    val spanArg = param.args.getOrNull(0)
                    val sx = if (spanArg != null) runCatching { XposedHelpers.getIntField(spanArg, "gdc") }.getOrDefault(1) else 1
                    val sy = if (spanArg != null) runCatching { XposedHelpers.getIntField(spanArg, "gdd") }.getOrDefault(1) else 1
                    if ((sx > 1 || sy > 1) && finalDrawable.intrinsicWidth <= 180 && finalDrawable.intrinsicHeight <= 180) {
                        val cellLayout = runCatching { XposedHelpers.callMethod(self, "k5") }.getOrNull()
                        val cellW = (if (cellLayout != null) runCatching { XposedHelpers.callMethod(cellLayout, "getCellWidth") as? Int }.getOrNull() else null) ?: 180
                        val cellH = (if (cellLayout != null) runCatching { XposedHelpers.callMethod(cellLayout, "getCellHeight") as? Int }.getOrNull() else null) ?: 210
                        val gapW = (if (cellLayout != null) runCatching { XposedHelpers.callMethod(cellLayout, "getWidthGap") as? Int }.getOrNull() else null) ?: 16
                        val gapH = (if (cellLayout != null) runCatching { XposedHelpers.callMethod(cellLayout, "getHeightGap") as? Int }.getOrNull() else null) ?: 16
                        val cardW = (cellW * sx + gapW * (sx - 1)).coerceAtLeast(160)
                        val cardH = (cellH * sy + gapH * (sy - 1)).coerceAtLeast(160)
                        val nativeCard = runCatching {
                            val comp = XposedHelpers.callMethod(self, "getComponentName") as? android.content.ComponentName
                            if (comp != null) {
                                XposedHelpers.callStaticMethod(
                                    presenterClass, "e4",
                                    self, false, comp.packageName, comp.className, sx, sy, 0, 1
                                ) as? Bitmap
                            } else null
                        }.getOrNull()
                        val cardBmp = nativeCard ?: Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888).also { bmp ->
                            val c = Canvas(bmp)
                            val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                color = android.graphics.Color.argb(68, 255, 255, 255)
                            }
                            val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                style = android.graphics.Paint.Style.STROKE
                                strokeWidth = 2f
                                color = android.graphics.Color.argb(95, 255, 255, 255)
                            }
                            val pad = 8f
                            val radius = 44f
                            val rect = android.graphics.RectF(pad, pad, cardW - pad, cardH - pad)
                            c.drawRoundRect(rect, radius, radius, bgPaint)
                            c.drawRoundRect(rect, radius, radius, borderPaint)
                            val iconSide = minOf(cardW, cardH) * 56 / 100
                            val left = (cardW - iconSide) / 2
                            val top = (cardH - iconSide) / 2
                            finalDrawable.setBounds(left, top, left + iconSide, top + iconSide)
                            finalDrawable.draw(c)
                        }
                        val cardWrapped = runCatching {
                            val kClass = XposedHelpers.findClassIfExists("com.bbk.launcher2.launcherCommon.util.k", cl)
                            if (kClass != null) XposedHelpers.newInstance(kClass, ctx.resources, cardBmp) as? BitmapDrawable else null
                        }.getOrNull() ?: BitmapDrawable(ctx.resources, cardBmp)
                        finalDrawable = cardWrapped
                    }
                    param.result = finalDrawable
                    if (drawableWrapLogged.compareAndSet(false, true)) {
                        XposedBridge.log(
                            "$TAG Wrapped ${drawable.javaClass.name} -> ${finalDrawable.javaClass.name} (${finalDrawable.intrinsicWidth}x${finalDrawable.intrinsicHeight})"
                        )
                    }
                }
            })

            for (mName in listOf("O5", "t4", "i", "d5", "L5", "M5", "Z4", "S4", "P4", "J5")) {
                runCatching { XposedBridge.hookAllMethods(presenterClass, mName, scopeHook) }
            }
        }

        if (folderPresenterClass != null) {
            for (mName in listOf("M5", "Z4", "S4", "P4", "i")) {
                runCatching { XposedBridge.hookAllMethods(folderPresenterClass, mName, scopeHook) }
            }
        }

        // 4b. Implement r1.gda.B2 logic on BaseCellLayout.a() so Global CellLayout validates morph spans
        val baseCellLayoutClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherCommon.ui.BaseCellLayout", cl
        )
        val exploreCellLayoutClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.exploredesktop.ui.ExploreCellLayout", cl
        )
        if (baseCellLayoutClass != null) {
            val cellLayoutALogged = AtomicInteger(0)
            XposedBridge.hookAllMethods(baseCellLayoutClass, "a", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cellLayout = param.thisObject ?: return
                    if (exploreCellLayoutClass != null && exploreCellLayoutClass.isInstance(cellLayout)) {
                        return
                    }
                    val itemView = param.args.getOrNull(0) ?: return
                    val targetSpan = param.args.getOrNull(1) ?: return
                    val currentSpan = runCatching {
                        XposedHelpers.callMethod(itemView, "getCellAndSpan")
                    }.getOrNull()
                    val presenter = runCatching {
                        XposedHelpers.callMethod(cellLayout, "getPresenter")
                    }.getOrNull()
                    val gridOccupancy = if (presenter != null) {
                        runCatching { XposedHelpers.callMethod(presenter, "getGridOccupancy") }.getOrNull()
                    } else null

                    if (gridOccupancy != null && currentSpan != null) {
                        runCatching { XposedHelpers.callMethod(gridOccupancy, "gdu", currentSpan, false) }
                    }

                    var canFit = false
                    var usedFallback = false
                    if (presenter != null) {
                        val b1Res = runCatching {
                            XposedHelpers.callMethod(presenter, "B1", targetSpan) as? Boolean
                        }
                        if (b1Res.isSuccess && b1Res.getOrNull() != null) {
                            canFit = b1Res.getOrNull() == true
                        } else {
                            usedFallback = true
                        }
                    } else {
                        usedFallback = true
                    }

                    if (usedFallback || !canFit) {
                        val cx = runCatching { XposedHelpers.getIntField(targetSpan, "gda") }.getOrDefault(0)
                        val cy = runCatching { XposedHelpers.getIntField(targetSpan, "gdb") }.getOrDefault(0)
                        val sx = runCatching { XposedHelpers.getIntField(targetSpan, "gdc") }.getOrDefault(1)
                        val sy = runCatching { XposedHelpers.getIntField(targetSpan, "gdd") }.getOrDefault(1)
                        val maxX = runCatching { XposedHelpers.callMethod(cellLayout, "getCellCountX") as? Int }.getOrNull() ?: 5
                        val maxY = runCatching { XposedHelpers.callMethod(cellLayout, "getCellCountY") as? Int }.getOrNull() ?: 7
                        val boundsOk = (cx >= 0 && cy >= 0 && sx in 1..2 && sy in 1..2 && (cx + sx) <= maxX && (cy + sy) <= maxY)
                        if (boundsOk) {
                            canFit = true
                        }
                    }

                    if (!canFit && gridOccupancy != null && currentSpan != null) {
                        runCatching { XposedHelpers.callMethod(gridOccupancy, "gdu", currentSpan, true) }
                    }

                    param.result = canFit
                    val n = cellLayoutALogged.incrementAndGet()
                    if (n <= 8) {
                        XposedBridge.log("$TAG BaseCellLayout.a() -> $canFit (fallback=$usedFallback)")
                    }
                }
            })
        }

        // Trace P4/Z4 target spans and verify whether MorphItemIcon actually commits a new span
        val r7GdkP4 = XposedHelpers.findClassIfExists("r7.gdk", cl)
        if (r7GdkP4 != null) {
            val p4Logged = AtomicInteger(0)
            val lastRequestedSpan = java.util.concurrent.atomic.AtomicReference<IntArray>(null)
            val d5Logged = AtomicInteger(0)
            val d0Logged = AtomicInteger(0)
            val bmpClampLogged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(Bitmap::class.java, "createBitmap", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val inMorph = (morphScopeDepth.get() ?: 0) > 0 ||
                            Throwable().stackTrace.any { it.className.startsWith("r7.gdk") || it.className.startsWith("com.bbk.launcher2.") }
                        if (!inMorph) return
                        val args = param.args
                        if (args.size >= 5 && args[0] is Bitmap &&
                            args[1] is Int && args[2] is Int && args[3] is Int && args[4] is Int
                        ) {
                            val srcBmp = args[0] as Bitmap
                            if (srcBmp.isRecycled || srcBmp.width <= 0 || srcBmp.height <= 0) return
                            var x = args[1] as Int
                            var y = args[2] as Int
                            var w = args[3] as Int
                            var h = args[4] as Int
                            var changed = false
                            if (x < 0) { x = 0; changed = true }
                            if (y < 0) { y = 0; changed = true }
                            if (x >= srcBmp.width) { x = (srcBmp.width - 1).coerceAtLeast(0); changed = true }
                            if (y >= srcBmp.height) { y = (srcBmp.height - 1).coerceAtLeast(0); changed = true }
                            if (w <= 0) { w = 1; changed = true }
                            if (h <= 0) { h = 1; changed = true }
                            if (x + w > srcBmp.width) { w = (srcBmp.width - x).coerceAtLeast(1); changed = true }
                            if (y + h > srcBmp.height) { h = (srcBmp.height - y).coerceAtLeast(1); changed = true }
                            if (changed) {
                                args[1] = x; args[2] = y; args[3] = w; args[4] = h
                                if (bmpClampLogged.incrementAndGet() <= 15) {
                                    XposedBridge.log("$TAG Clamped Bitmap.createBitmap(${args.size}) -> ($x,$y,${w}x${h}) of ${srcBmp.width}x${srcBmp.height}")
                                }
                            }
                        }
                    }
                })
            }

            runCatching {
                XposedBridge.hookAllMethods(r7GdkP4, "P4", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject
                        val span = param.args.getOrNull(0)
                        if (self != null && span != null) {
                            val icon = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull()
                            val cur = if (icon != null) runCatching { XposedHelpers.callMethod(icon, "getCellAndSpan") }.getOrNull() else null
                            if (cur != null) {
                                val curX = runCatching { XposedHelpers.getIntField(cur, "gda") }.getOrNull()
                                val curY = runCatching { XposedHelpers.getIntField(cur, "gdb") }.getOrNull()
                                val tgtX = runCatching { XposedHelpers.getIntField(span, "gda") }.getOrNull()
                                val tgtY = runCatching { XposedHelpers.getIntField(span, "gdb") }.getOrNull()
                                if (curX != null && curY != null && (tgtX != curX || tgtY != curY)) {
                                    runCatching { XposedHelpers.setIntField(span, "gda", curX) }
                                    runCatching { XposedHelpers.setIntField(span, "gdb", curY) }
                                }
                            }
                        }
                        if (p4Logged.incrementAndGet() <= 12) {
                            XposedBridge.log("$TAG r7.gdk.P4() targetSpan=$span")
                            if (span != null) { val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1); val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1); if (sx > 1 || sy > 1) lastRequestedSpan.set(intArrayOf(sx, sy)) }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val errObj = param.throwable
                        if (p4Logged.get() <= 12) {
                            val err = errObj?.let { "${it.javaClass.simpleName}:${it.message}" } ?: "none"
                            XposedBridge.log("$TAG r7.gdk.P4() -> ${param.result} err=$err")
                        }
                        if (errObj is IllegalArgumentException) {
                            val frame = errObj.stackTrace.firstOrNull()?.toString() ?: "unknown"
                            XposedBridge.log("$TAG P4 IllegalArgumentException at $frame")
                            val self = param.thisObject ?: return
                            val targetSpan = param.args.getOrNull(0) ?: return
                            param.throwable = null
                            param.result = true
                            runCatching { XposedHelpers.callMethod(self, "d5", targetSpan) }
                            runCatching {
                                val iconView = XposedHelpers.callMethod(self, "C5") as? View
                                val lp = iconView?.layoutParams
                                if (lp != null) {
                                    val sx = runCatching { XposedHelpers.getIntField(targetSpan, "gdc") }.getOrDefault(1)
                                    val sy = runCatching { XposedHelpers.getIntField(targetSpan, "gdd") }.getOrDefault(1)
                                    for (fName in listOf("cellHSpan", "spanX")) {
                                        runCatching { XposedHelpers.setIntField(lp, fName, sx) }
                                    }
                                    for (fName in listOf("cellVSpan", "spanY")) {
                                        runCatching { XposedHelpers.setIntField(lp, fName, sy) }
                                    }
                                    iconView.layoutParams = lp
                                    iconView.requestLayout()
                                    (iconView.parent as? View)?.requestLayout()
                                }
                            }
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(r7GdkP4, "d5", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (d5Logged.incrementAndGet() <= 10) {
                            XposedBridge.log("$TAG r7.gdk.d5() span=${param.args.getOrNull(0)}")
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(r7GdkP4, "d5", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val span = param.args.getOrNull(0) ?: return
                        val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrNull() ?: return
                        val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrNull() ?: return
                        val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                        runCatching { XposedHelpers.setIntField(info, "spanX", sx) }
                        runCatching { XposedHelpers.setIntField(info, "spanY", sy) }
                        runCatching { XposedHelpers.callMethod(info, "setSpanX", sx) }
                        runCatching { XposedHelpers.callMethod(info, "setSpanY", sy) }
                        val icon = runCatching { XposedHelpers.callMethod(self, "C5") as? View }.getOrNull()
                        icon?.post {
                            val lp = icon.layoutParams
                            if (lp != null) {
                                runCatching { XposedHelpers.setIntField(lp, "cellHSpan", sx) }
                                runCatching { XposedHelpers.setIntField(lp, "cellVSpan", sy) }
                                icon.layoutParams = lp
                            }
                            icon.requestLayout()
                            (icon.parent as? View)?.requestLayout()
                        }
                    }
                })
            }
            val baseCellCls = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.launcherCommon.ui.BaseCellLayout", cl
            )
            if (baseCellCls != null) {
                runCatching {
                    XposedBridge.hookAllMethods(baseCellCls, "d0", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (d0Logged.incrementAndGet() <= 10) {
                                XposedBridge.log("$TAG BaseCellLayout.d0() span=${param.args.getOrNull(0)} flag=${param.args.getOrNull(1)}")
                            }
                        }
                    })
                }
            }
        }

        // Trace r7.gdk.i(), L5(), and M5() so we can confirm whether tap/drag reaches commit
        val r7GdkTrace = XposedHelpers.findClassIfExists("r7.gdk", cl)
        if (r7GdkTrace != null) {
            val iLogged = AtomicInteger(0)
            val l5Logged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(r7GdkTrace, "i", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (iLogged.incrementAndGet() <= 6) {
                            XposedBridge.log("$TAG r7.gdk.i() entered")
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(r7GdkTrace, "L5", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject
                        val span = param.args.getOrNull(0)
                        if (self != null && span != null) {
                            val cx = runCatching { XposedHelpers.getIntField(span, "gda") }.getOrDefault(0)
                            val cy = runCatching { XposedHelpers.getIntField(span, "gdb") }.getOrDefault(0)
                            val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                            val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                            if (sx > 1 || sy > 1) {
                                presenterTargetSpan[self] = intArrayOf(cx, cy, sx, sy)
                            }
                        }
                        if (l5Logged.incrementAndGet() <= 8) {
                            XposedBridge.log("$TAG r7.gdk.L5() span=$span")
                        }
                    }
                })
            }
        }

        // 4c. Force tap-to-resize shape cycling in r7.gdk.f5() and preserve target span across 350ms anim
        val clonedTargetSpans = Collections.synchronizedMap(WeakHashMap<Any, IntArray>())

        fun cloneU7Gdw(orig: Any, cx: Int, cy: Int, sx: Int, sy: Int): Any {
            return runCatching {
                XposedHelpers.newInstance(orig.javaClass, cx, cy, sx, sy)
            }.getOrElse {
                XposedHelpers.setIntField(orig, "gda", cx)
                XposedHelpers.setIntField(orig, "gdb", cy)
                XposedHelpers.setIntField(orig, "gdc", sx)
                XposedHelpers.setIntField(orig, "gdd", sy)
                orig
            }
        }

        if (presenterClass != null) {
            val f5Logged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(presenterClass, "f5", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val span = param.args.getOrNull(0) ?: return
                        val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                        val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                        clonedTargetSpans[span] = intArrayOf(sx, sy)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val span = param.args.getOrNull(0) ?: return
                        val before = clonedTargetSpans[span] ?: return
                        val afterSx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                        val afterSy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                        val curRes = param.result as? Int ?: -1
                        if (curRes >= 0 && (afterSx != before[0] || afterSy != before[1])) return

                        val cellLayout = runCatching { XposedHelpers.callMethod(self, "k5") }.getOrNull() ?: return
                        val iconView = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull() ?: return
                        val cx = runCatching { XposedHelpers.getIntField(span, "gda") }.getOrDefault(0)
                        val cy = runCatching { XposedHelpers.getIntField(span, "gdb") }.getOrDefault(0)
                        val sx = before[0]
                        val sy = before[1]
                        val maxX = runCatching { XposedHelpers.callMethod(cellLayout, "getCellCountX") as? Int }.getOrNull() ?: 5
                        val maxY = runCatching { XposedHelpers.callMethod(cellLayout, "getCellCountY") as? Int }.getOrNull() ?: 7

                        val cycle = listOf(1 to 1, 2 to 1, 1 to 2, 2 to 2)
                        val startIdx = cycle.indexOfFirst { it.first == sx && it.second == sy }.let { if (it >= 0) it + 1 else 1 }
                        for (offset in 0 until cycle.size) {
                            val (nsx, nsy) = cycle[(startIdx + offset) % cycle.size]
                            if (nsx == sx && nsy == sy) continue
                            val ncx = cx.coerceIn(0, (maxX - nsx).coerceAtLeast(0))
                            val ncy = cy.coerceIn(0, (maxY - nsy).coerceAtLeast(0))
                            runCatching {
                                XposedHelpers.setIntField(span, "gda", ncx)
                                XposedHelpers.setIntField(span, "gdb", ncy)
                                XposedHelpers.setIntField(span, "gdc", nsx)
                                XposedHelpers.setIntField(span, "gdd", nsy)
                            }
                            val fits = runCatching {
                                XposedHelpers.callMethod(cellLayout, "a", iconView, span) as? Boolean
                            }.getOrNull() == true
                            if (fits) {
                                val nextShape = nsx + nsy * 2
                                param.result = nextShape
                                if (f5Logged.incrementAndGet() <= 12) {
                                    XposedBridge.log("$TAG r7.gdk.f5() cycled ($cx,$cy:${sx}x${sy}) -> ($ncx,$ncy:${nsx}x${nsy}) shape=$nextShape")
                                }
                                return
                            }
                        }
                        runCatching {
                            XposedHelpers.setIntField(span, "gda", cx)
                            XposedHelpers.setIntField(span, "gdb", cy)
                            XposedHelpers.setIntField(span, "gdc", sx)
                            XposedHelpers.setIntField(span, "gdd", sy)
                        }
                    }
                })
            }
        }

        val listenerSpanSnapshot = Collections.synchronizedMap(WeakHashMap<Any, IntArray>())
        for ((clsName, iconField, spanField) in listOf(
            Triple("r7.gdk\$gdd", "gdd", "gdb"),
            Triple("r7.gdk\$gdb", "gde", "gdc")
        )) {
            val listenerCls = XposedHelpers.findClassIfExists(clsName, cl)
            if (listenerCls != null) {
                val commitLogged = AtomicInteger(0)
                runCatching {
                    XposedBridge.hookAllConstructors(listenerCls, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            val span = runCatching { XposedHelpers.getObjectField(self, spanField) }.getOrNull() ?: return
                            val cx = runCatching { XposedHelpers.getIntField(span, "gda") }.getOrDefault(0)
                            val cy = runCatching { XposedHelpers.getIntField(span, "gdb") }.getOrDefault(0)
                            val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                            val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                            listenerSpanSnapshot[self] = intArrayOf(cx, cy, sx, sy)
                            val cloned = cloneU7Gdw(span, cx, cy, sx, sy)
                            runCatching { XposedHelpers.setObjectField(self, spanField, cloned) }
                        }
                    })
                }
                runCatching {
                    XposedBridge.hookAllMethods(listenerCls, "gda", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            val snap = listenerSpanSnapshot[self] ?: return
                            val span = runCatching { XposedHelpers.getObjectField(self, spanField) }.getOrNull() ?: return
                            val cloned = cloneU7Gdw(span, snap[0], snap[1], snap[2], snap[3])
                            runCatching { XposedHelpers.setObjectField(self, spanField, cloned) }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            val iconView = runCatching { XposedHelpers.getObjectField(self, iconField) as? View }.getOrNull()
                            val span = runCatching { XposedHelpers.getObjectField(self, spanField) }.getOrNull()
                            if (commitLogged.incrementAndGet() <= 12) {
                                XposedBridge.log("$TAG $clsName.gda() committed span=$span icon=${iconView?.javaClass?.simpleName}")
                            }
                            iconView?.post {
                                val lp = iconView.layoutParams
                                if (lp != null && span != null) {
                                    val sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                                    val sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                                    for (fName in listOf("cellHSpan", "spanX")) {
                                        runCatching { XposedHelpers.setIntField(lp, fName, sx) }
                                    }
                                    for (fName in listOf("cellVSpan", "spanY")) {
                                        runCatching { XposedHelpers.setIntField(lp, fName, sy) }
                                    }
                                    iconView.layoutParams = lp
                                }
                                iconView.requestLayout()
                                (iconView.parent as? View)?.requestLayout()
                            }
                        }
                    })
                }
            }
        }

        // Allow J5() round-space check on desktop grid items when tapping handle
        val r7Gdk = XposedHelpers.findClassIfExists("r7.gdk", cl)
        if (r7Gdk != null) {
            runCatching {
                XposedBridge.hookAllMethods(r7Gdk, "J5", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result == false) {
                            val self = param.thisObject ?: return
                            val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                            val container = runCatching { XposedHelpers.callMethod(info, "getContainer") as? Long }.getOrNull() ?: return
                            if (container == -100L || container == -101L) {
                                param.result = true
                            }
                        }
                    }
                })
            }
        }

        // Trace pb.c0.M5() folder morph triggers
        val folderM5Class = XposedHelpers.findClassIfExists("pb.c0", cl)
        if (folderM5Class != null) {
            val m5Logged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(folderM5Class, "M5", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val span = param.args.getOrNull(0)
                        val folderView = param.args.getOrNull(1) as? View
                        if (m5Logged.incrementAndGet() <= 12) {
                            XposedBridge.log("$TAG pb.c0.M5() span=$span folder=${folderView?.javaClass?.simpleName}")
                        }
                    }
                })
            }
        }

        // Allow 1x2 and 2x1 folder resize snap candidates in q1.gda.gdg()
        val morphResizeHelperClass = XposedHelpers.findClassIfExists("q1.gda", cl)
        if (morphResizeHelperClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(morphResizeHelperClass, "gdg", folderAnimScopeHook)
            }
        }

        // v8.33: Clear right-edge clipping on multi-cell MorphItemIcon and sync parent bounds
        if (morphIconClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(morphIconClass, "onLayout", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull() ?: return
                        val snap = presenterTargetSpan[presenter] ?: return
                        val (_, _, sx, sy) = snap
                        if (sx <= 1 && sy <= 1) return
                        runCatching {
                            iconView.clipToOutline = false
                            XposedHelpers.callMethod(iconView, "setClipBounds", null as android.graphics.Rect?)
                        }
                        val parent = iconView.parent as? ViewGroup ?: return
                        runCatching {
                            parent.clipChildren = false
                            parent.clipToPadding = false
                        }
                    }
                })
            }
        }

        // v8.32: Scale MorphItemIcon drawable to match committed multi-cell span (2x1, 1x2, 2x2)
        if (morphIconClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(morphIconClass, "Y8", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull() ?: return
                        val snap = presenterTargetSpan[presenter] ?: return
                        val (_, _, sx, sy) = snap
                        if (sx <= 1 && sy <= 1) return
                        val d = param.args.getOrNull(0) as? BitmapDrawable ?: return
                        val bmp = d.bitmap ?: return
                        val cellLayout = runCatching { XposedHelpers.callMethod(presenter, "k5") }.getOrNull()
                        val cellW = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getCellWidth") as? Int }.getOrNull() } ?: 180)
                        val cellH = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getCellHeight") as? Int }.getOrNull() } ?: 210)
                        val targetSide = (minOf(cellW * sx, cellH * sy) * 0.62f).toInt().coerceIn(bmp.width, 512)
                        if (targetSide > bmp.width + 16) {
                            val scaled = runCatching { Bitmap.createScaledBitmap(bmp, targetSide, targetSide, true) }.getOrNull()
                            if (scaled != null) {
                                val res = iconView.resources
                                val newDrawable = BitmapDrawable(res, scaled)
                                runCatching { XposedHelpers.callMethod(iconView, "setCompoundDrawablesFromCache", newDrawable) }
                                runCatching { XposedHelpers.setObjectField(iconView, "gde", newDrawable) }
                                iconView.invalidate()
                            }
                        }
                    }
                })
            }
        }

        // v8.31: Restore MorphItemIcon clickability when stuck in morph/resize state & expand multi-cell draw bounds
        if (morphIconClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(morphIconClass, "onTouchEvent", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val ev = param.args.getOrNull(0) as? android.view.MotionEvent ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull()
                        val playing = presenter?.let { runCatching { XposedHelpers.callMethod(it, "I5") as? Boolean }.getOrNull() } == true
                        val d2 = runCatching { XposedHelpers.getBooleanField(iconView, "D2") }.getOrDefault(false)
                        if (playing && !d2) {
                            runCatching { XposedHelpers.callMethod(presenter, "N5", false) }
                        }
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP && !d2) {
                            runCatching { XposedHelpers.setBooleanField(iconView, "C2", false) }
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(morphIconClass, "onDraw", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? android.view.View ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull() ?: return
                        val snap = presenterTargetSpan[presenter] ?: return
                        val (_, _, sx, sy) = snap
                        if (sx <= 1 && sy <= 1) return
                        val lp = iconView.layoutParams ?: return
                        val curGdl = runCatching { XposedHelpers.callMethod(lp, "gdl", sx) }.isSuccess
                        val curGdm = runCatching { XposedHelpers.callMethod(lp, "gdm", sy) }.isSuccess
                        if (curGdl && curGdm && iconView.width > 0 && iconView.height > 0) {
                            val drawables = runCatching {
                                @Suppress("UNCHECKED_CAST")
                                XposedHelpers.callMethod(iconView, "getCompoundDrawables") as? Array<Drawable?>
                            }.getOrNull()
                            val d = drawables?.firstOrNull { it != null } ?: drawables?.getOrNull(1)
                            if (d != null && d !is android.graphics.drawable.ColorDrawable) {
                                val targetW = iconView.width
                                val targetH = (iconView.height * 0.72f).toInt().coerceAtLeast(d.bounds.height())
                                if (d.bounds.width() < targetW * 0.6f || d.bounds.height() < targetH * 0.6f) {
                                    val side = minOf(targetW, targetH)
                                    val left = (targetW - side) / 2
                                    val top = ((iconView.height - side) / 2).coerceAtLeast(0)
                                    d.setBounds(left, top, left + side, top + side)
                                }
                            }
                        }
                    }
                })
            }
        }

        // 5. Fix NullPointerException in nb.gdk.gdd() when resizing folders
        val folderMorphAnimClass = XposedHelpers.findClassIfExists("nb.gdk", cl)
        if (folderMorphAnimClass != null) {
            runCatching { XposedBridge.hookAllConstructors(folderMorphAnimClass, folderAnimScopeHook) }
            runCatching { XposedBridge.hookAllMethods(folderMorphAnimClass, "gdh", folderAnimScopeHook) }
            runCatching {
                XposedBridge.hookAllMethods(folderMorphAnimClass, "gdd", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val gdk = runCatching { XposedHelpers.getObjectField(self, "gdk") }.getOrNull()
                        val gdl = runCatching { XposedHelpers.getObjectField(self, "gdl") }.getOrNull()
                        if (gdk == null || gdl == null) {
                            val listener = runCatching { XposedHelpers.getObjectField(self, "gdp") }.getOrNull()
                            val commitRes = if (listener != null) {
                                runCatching { XposedHelpers.callMethod(listener, "gda") }
                            } else null
                            XposedBridge.log("$TAG nb.gdk.gdd() null q7.gda -> committed listener=${listener?.javaClass?.name} err=${commitRes?.exceptionOrNull()}")
                            param.result = null
                        }
                    }
                })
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
            for (mName in listOf("W8", "X8", "Z8", "P8", "Q8", "onTouchEvent")) {
                runCatching { XposedBridge.hookAllMethods(morphIconClass, mName, scopeHook) }
            }
        }

        val gdhInfoClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherIcon.data.info.gdh", cl
        )
        if (gdhInfoClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(gdhInfoClass, "updateLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.args.size < 3) return
                        val info = param.thisObject ?: return
                        val gdkArg = param.args[1] ?: return
                        val match = presenterTargetSpan.entries.firstOrNull { (pres, _) ->
                            runCatching { XposedHelpers.callMethod(pres, "D5") }.getOrNull() === info
                        } ?: return
                        val (cx, cy, sx, sy) = match.value
                        runCatching {
                            XposedHelpers.setIntField(gdkArg, "gda", cx)
                            XposedHelpers.setIntField(gdkArg, "gdb", cy)
                            XposedHelpers.setIntField(gdkArg, "gdc", sx)
                            XposedHelpers.setIntField(gdkArg, "gdd", sy)
                        }
                    }
                })
            }
        }

        if (morphIconClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(morphIconClass, "Y8", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull() ?: return
                        val snap = presenterTargetSpan[presenter] ?: return
                        val (cx, cy, sx, sy) = snap
                        val spanArg = param.args.getOrNull(1)
                        if (spanArg != null) {
                            runCatching {
                                XposedHelpers.setIntField(spanArg, "gda", cx)
                                XposedHelpers.setIntField(spanArg, "gdb", cy)
                                XposedHelpers.setIntField(spanArg, "gdc", sx)
                                XposedHelpers.setIntField(spanArg, "gdd", sy)
                            }
                        }
                        XposedBridge.log("$TAG Y8 before forced span=($cx,$cy:${sx}x${sy})")
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull() ?: return
                        val snap = presenterTargetSpan[presenter] ?: return
                        val (_, _, sx, sy) = snap
                        val lp = iconView.layoutParams ?: return
                        runCatching { XposedHelpers.callMethod(lp, "gdl", sx) }
                        runCatching { XposedHelpers.callMethod(lp, "gdm", sy) }
                        iconView.layoutParams = lp
                        val info = runCatching { XposedHelpers.callMethod(presenter, "D5") }.getOrNull()
                        if (info != null) {
                            runCatching { XposedHelpers.callMethod(info, "setSpanX", sx) }
                            runCatching { XposedHelpers.callMethod(info, "setSpanY", sy) }
                            runCatching { XposedHelpers.callMethod(info, "setSpan", sx, sy) }
                        }
                        iconView.post {
                            iconView.requestLayout()
                            (iconView.parent as? View)?.requestLayout()
                        }
                    }
                })
            }
        }

        val dragViewClass = XposedHelpers.findClassIfExists("com.bbk.launcher2.ui.dragndrop.gdj", cl)
        if (dragViewClass != null) {
            runCatching { XposedBridge.hookAllConstructors(dragViewClass, scopeHook) }
            runCatching { XposedBridge.hookAllMethods(dragViewClass, "showMorphBtn", scopeHook) }
        }

        val resizeViewClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.exploredesktop.ui.icon.MorphResizeView", cl
        )
        if (resizeViewClass != null) {
            // Do NOT scope gdj() so u7.gdq.gdi() keeps Global ROM's active layout ID
            for (mName in listOf("gdi", "gdb")) {
                runCatching { XposedBridge.hookAllMethods(resizeViewClass, mName, scopeHook) }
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
                                val u7Gdd = XposedHelpers.findClassIfExists("u7.gdd", cl)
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

        // 6. Bypass h0(), Za(), and gm.gda.x() ONLY inside morph methods; bypass gm.gda.y() ONLY inside nb.gdk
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
            gmGdaClass.declaredMethods.firstOrNull {
                it.name == "y" && it.parameterTypes.isEmpty() && !Modifier.isAbstract(it.modifiers)
            }?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if ((folderAnimScopeDepth.get() ?: 0) > 0) {
                            param.result = true
                        }
                    }
                })
            }
        }
    }
}
