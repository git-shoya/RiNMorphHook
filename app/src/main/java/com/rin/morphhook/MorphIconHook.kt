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

        @Volatile
        private var cachedIconScale: Float = -1f
        @Volatile
        private var effectiveIconScale: Float = 1.16f
        @Volatile
        private var lastScaledIconPx: Int = 0
        private val inLayoutSizeHook = ThreadLocal<Int>()
        private val inAllAppsDepth = ThreadLocal<Int>()

        private fun getIconScale(): Float {
            val cur = cachedIconScale
            if (cur > 0f) return cur
            val loaded = runCatching {
                val app = android.app.AndroidAppHelper.currentApplication()
                if (app != null) {
                    android.provider.Settings.Global.getFloat(app.contentResolver, "rin_icon_scale", 1.16f)
                } else 1.16f
            }.getOrDefault(1.16f).coerceIn(0.80f, 1.35f)
            cachedIconScale = loaded
            effectiveIconScale = loaded
            return loaded
        }

        private fun currentTargetIconPx(fallback: Int = 181): Int {
            val px = lastScaledIconPx
            if (px > 0) return px
            return Math.round(fallback * getIconScale()).coerceIn(96, 244)
        }

        private fun currentOneCellMaxPx(): Int {
            return (currentTargetIconPx(181) * 1.12f).toInt().coerceAtLeast(220)
        }

        @Volatile
        private var baseOrigIconPx: Int = 181
        private val scaledFolderBoxSizes = java.util.concurrent.ConcurrentHashMap<String, IntArray>()
        private val scaledFolderParamsCache = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun hasOpaqueCorners(bmp: Bitmap): Boolean {
            val w = bmp.width
            val h = bmp.height
            if (w < 16 || h < 16 || bmp.isRecycled) return false
            if (android.os.Build.VERSION.SDK_INT >= 26 && bmp.config == Bitmap.Config.HARDWARE) return false
            return runCatching {
                val pts = arrayOf(
                    intArrayOf(1, 1),
                    intArrayOf(w - 2, 1),
                    intArrayOf(1, h - 2),
                    intArrayOf(w - 2, h - 2)
                )
                var opaque = 0
                for (pt in pts) {
                    if (android.graphics.Color.alpha(bmp.getPixel(pt[0], pt[1])) > 180) opaque++
                }
                opaque >= 3
            }.getOrDefault(false)
        }

        private fun applySquircleMask(src: Bitmap, outSize: Int): Bitmap {
            val size = outSize.coerceIn(64, 300)
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            val path = android.graphics.Path()
            val half = size / 2f
            val r = half - 0.5f
            val exp = 2.0 / 4.6
            val steps = 96
            for (i in 0..steps) {
                val t = (2.0 * Math.PI * i) / steps
                val ct = Math.cos(t)
                val st = Math.sin(t)
                val x = (half + r * Math.signum(ct) * Math.pow(Math.abs(ct), exp)).toFloat()
                val y = (half + r * Math.signum(st) * Math.pow(Math.abs(st), exp)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
            paint.color = android.graphics.Color.WHITE
            canvas.drawPath(path, paint)
            paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(src, null, android.graphics.Rect(0, 0, size, size), paint)
            return out
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.launcher3" &&
            lpparam.packageName != "com.bbk.launcher2"
        ) return

        val cl = lpparam.classLoader
        XposedBridge.log("$TAG Loaded v8.52 into ${lpparam.packageName}")

        // v8.38: Global grid icon sizing (default 1.16x; override via: settings put global rin_icon_scale 1.22)
        val envMainCls = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain", cl
        )
        val a3GdhCls = XposedHelpers.findClassIfExists("a3.gdh", cl)
        val vbGdhCls = XposedHelpers.findClassIfExists("vb.gdh", cl)
        val j3Logged = AtomicBoolean(false)

        if (envMainCls != null) {
            runCatching {
                XposedBridge.hookAllMethods(envMainCls, "j3", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val orig = param.result as? Int ?: return
                        if (orig <= 0) return
                        if ((inAllAppsDepth.get() ?: 0) > 0) return
                        val scale = getIconScale()
                        if (Math.abs(scale - 1.0f) < 0.005f) {
                            lastScaledIconPx = orig
                            effectiveIconScale = 1.0f
                            return
                        }
                        baseOrigIconPx = orig
                        val cellW = runCatching { XposedHelpers.getIntField(param.thisObject, "t") }.getOrDefault(0)
                        var scaled = Math.round(orig * scale)
                        if (cellW > 120) {
                            scaled = scaled.coerceAtMost((cellW * 0.90f).toInt())
                        } else {
                            val screenW = runCatching { android.content.res.Resources.getSystem().displayMetrics.widthPixels }.getOrDefault(1080)
                            scaled = scaled.coerceAtMost((screenW / 4f * 0.84f).toInt())
                        }
                        scaled = scaled.coerceIn(96, 244)
                        lastScaledIconPx = scaled
                        effectiveIconScale = scaled.toFloat() / orig.toFloat()
                        param.result = scaled
                        if (j3Logged.compareAndSet(false, true)) {
                            XposedBridge.log("$TAG Global icon scale active: orig=${orig}px -> ${scaled}px (req=$scale eff=${"%.3f".format(effectiveIconScale)} cellW=$cellW)")
                        }
                    }
                })
            }
        }

        // v8.40: Keep App Drawer icons at stock size (avoid overlapping labels)
        val allAppsScopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                inAllAppsDepth.set((inAllAppsDepth.get() ?: 0) + 1)
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                val d = ((inAllAppsDepth.get() ?: 1) - 1).coerceAtLeast(0)
                inAllAppsDepth.set(d)
            }
        }
        for (clsName in listOf(
            "com.bbk.launcher2.ui.allapps.AllAppsGridAdapter",
            "com.bbk.launcher2.ui.icon.AllAppIcon"
        )) {
            val c = XposedHelpers.findClassIfExists(clsName, cl) ?: continue
            for (mName in listOf("onBindViewHolder", "onCreateViewHolder", "o3", "A6", "onMeasure")) {
                runCatching { XposedBridge.hookAllMethods(c, mName, allAppsScopeHook) }
            }
        }

                if (a3GdhCls != null) {
            val layoutScaleHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    inLayoutSizeHook.set((inLayoutSizeHook.get() ?: 0) + 1)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val depth = ((inLayoutSizeHook.get() ?: 1) - 1).coerceAtLeast(0)
                    inLayoutSizeHook.set(depth)
                    if (depth > 0) return
                    val orig = param.result as? Int ?: return
                    if (orig <= 0) return
                    val eff = effectiveIconScale
                    if (Math.abs(eff - 1.0f) < 0.005f) return
                    param.result = Math.round(orig * eff).coerceIn(96, 244)
                }
            }
            runCatching { XposedBridge.hookAllMethods(a3GdhCls, "gdc", layoutScaleHook) }
            runCatching { XposedBridge.hookAllMethods(a3GdhCls, "gdl", layoutScaleHook) }
        }

        if (vbGdhCls != null) {
            runCatching {
                XposedBridge.hookAllMethods(vbGdhCls, "gdb", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val orig = param.result as? Int ?: return
                        if (orig <= 0) return
                        val eff = effectiveIconScale
                        if (Math.abs(eff - 1.0f) < 0.005f) return
                        param.result = Math.round(orig * eff).coerceIn(96, 244)
                    }
                })
            }
        }

        // v8.39: Fix square dock icons (scale theme mask + squircle-mask opaque-corner Hotseat bitmaps)
        val iconMgrCls = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", cl
        )
        val hotseatLogged = AtomicInteger(0)
        if (iconMgrCls != null) {
            runCatching {
                XposedBridge.hookAllMethods(iconMgrCls, "getOldExistThemeMaskIcon", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val bmp = param.result as? Bitmap ?: return
                        if (effectiveIconScale <= 1.01f || bmp.isRecycled) return
                        val targetPx = currentTargetIconPx(baseOrigIconPx)
                        if (bmp.width in 64 until targetPx) {
                            param.result = Bitmap.createScaledBitmap(bmp, targetPx, targetPx, true)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(iconMgrCls, "getExploreHotseatIcon", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val bmp = param.result as? Bitmap ?: return
                        if (bmp.isRecycled || bmp.width < 48 || bmp.height < 48) return
                        val opaque = hasOpaqueCorners(bmp)
                        val targetPx = if (effectiveIconScale > 1.01f) currentTargetIconPx(baseOrigIconPx) else bmp.width
                        if (opaque) {
                            param.result = applySquircleMask(bmp, targetPx)
                            if (hotseatLogged.incrementAndGet() <= 12) {
                                XposedBridge.log("$TAG Dock squircle masked ${bmp.width}x${bmp.height} -> ${targetPx}x${targetPx}")
                            }
                        } else if (effectiveIconScale > 1.01f && bmp.width < targetPx && Math.abs(bmp.width - bmp.height) <= 8) {
                            param.result = Bitmap.createScaledBitmap(bmp, targetPx, targetPx, true)
                        }
                    }
                })
            }
        }

        // v8.39: Scale OriginFolder inner grid & icon size (q7.gda via e7.gdb.p / e7.gdb.o)
        val e7GdbCls = XposedHelpers.findClassIfExists("e7.gdb", cl)
        val q7GdaCls = XposedHelpers.findClassIfExists("q7.gda", cl)
        val folderGridLogged = AtomicInteger(0)
        if (e7GdbCls != null && q7GdaCls != null) {
            val scaleFolderParams = fun(orig: Any, morphState: Int): Any {
                if (effectiveIconScale <= 1.01f) return orig
                if (morphState !in 3..6) return orig

                val oldW = XposedHelpers.getIntField(orig, "gda")
                val oldH = XposedHelpers.getIntField(orig, "gdb")
                if (oldW <= 0 || oldH <= 0) return orig
                val origGdc = XposedHelpers.getIntField(orig, "gdc")
                val rotMode = if (origGdc == oldW) 0 else 1

                val cacheKey = "${System.identityHashCode(orig)}_v848_$rotMode"
                scaledFolderParamsCache[cacheKey]?.let { return it }

                val cols = XposedHelpers.getIntField(orig, "gde")
                val rows = XposedHelpers.getIntField(orig, "gdf")
                val oldPadX = XposedHelpers.getIntField(orig, "gdj")
                val oldPadY = XposedHelpers.getIntField(orig, "gdk")
                val smallPadX = XposedHelpers.getIntField(orig, "gdx")
                val smallPadY = XposedHelpers.getIntField(orig, "gdy")
                val dFlag = XposedHelpers.getBooleanField(orig, "d")
                val oldGapX = XposedHelpers.getIntField(orig, "gdn")

                val is3x3 = morphState == 6 && cols == 3 && rows == 3
                val newPadX = if (is3x3) 16 else if (morphState >= 4) (oldPadX * 0.65f).toInt().coerceIn(14, 24) else (oldPadX * 0.78f).toInt().coerceAtLeast(8)
                val newPadY = if (is3x3) 22 else if (morphState >= 4) (oldPadY * 0.65f).toInt().coerceIn(14, 26) else (oldPadY * 0.78f).toInt().coerceAtLeast(8)
                val newGapX = if (is3x3) 10 else if (morphState >= 4) (oldGapX * 0.65f).toInt().coerceIn(8, 16) else (oldGapX * 0.78f).toInt().coerceAtLeast(6)
                val newE = 0.94f

                val rebuilt = runCatching {
                    val inst = XposedHelpers.newInstance(
                        q7GdaCls,
                        oldW, oldH, cols, rows,
                        newPadX, newPadY, smallPadX, smallPadY,
                        dFlag, newE, newGapX
                    )
                    XposedHelpers.callMethod(inst, "gdc")
                    XposedHelpers.callMethod(inst, "gdn", rotMode)
                    val gdt = XposedHelpers.getIntField(inst, "gdt")
                    val gdu = XposedHelpers.getIntField(inst, "gdu")
                    if (gdt < 48 || gdu < 48) {
                        orig
                    } else {
                        if (folderGridLogged.incrementAndGet() <= 8) {
                            XposedBridge.log("$TAG Folder q7.gda v8.47 state=$morphState (${cols}x${rows}) box=${oldW}x${oldH} cell=${gdt}x${gdu}")
                        }
                        inst
                    }
                }.getOrNull() ?: return orig

                scaledFolderParamsCache[cacheKey] = rebuilt
                return rebuilt
            }

            runCatching {
                XposedBridge.hookAllMethods(e7GdbCls, "p", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val orig = param.result ?: return
                        val state = param.args.getOrNull(3) as? Int ?: return
                        param.result = scaleFolderParams(orig, state)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(e7GdbCls, "o", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val orig = param.result ?: return
                        val state = param.args.getOrNull(2) as? Int ?: return
                        param.result = scaleFolderParams(orig, state)
                    }
                })
            }
        }


        // v8.52: Cached SquareIcon.d9() transparent-border trim for closed-folder preview icons
        runCatching {
            val squareIconCls = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.exploredesktop.ui.icon.SquareIcon", cl
            )
            val trimCache = java.util.Collections.synchronizedMap(
                java.util.WeakHashMap<android.graphics.Bitmap, android.graphics.Bitmap>()
            )
            if (squareIconCls != null) {
                XposedBridge.hookAllMethods(squareIconCls, "e9", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        if (!self.javaClass.name.contains("OriginFolderClickIcon")) return
                        val bmp = param.result as? android.graphics.Bitmap ?: return
                        if (bmp.isRecycled || bmp.width <= 16 || bmp.height <= 16) return

                        trimCache[bmp]?.let { cached ->
                            if (!cached.isRecycled) {
                                param.result = cached
                                return
                            }
                        }

                        val w = bmp.width
                        val h = bmp.height
                        val pixels = IntArray(w * h)
                        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

                        var minX = w
                        var minY = h
                        var maxX = -1
                        var maxY = -1
                        var y = 0
                        while (y < h) {
                            val rowOff = y * w
                            var x = 0
                            while (x < w) {
                                if ((pixels[rowOff + x] ushr 24) > 12) {
                                    if (x < minX) minX = x
                                    if (x > maxX) maxX = x
                                    if (y < minY) minY = y
                                    if (y > maxY) maxY = y
                                }
                                x += 2
                            }
                            y += 2
                        }
                        if (maxX <= minX || maxY <= minY) {
                            trimCache[bmp] = bmp
                            return
                        }

                        val cw = maxX - minX + 1
                        val ch = maxY - minY + 1
                        val targetMax = w * 0.94f
                        if (maxOf(cw, ch) >= targetMax * 0.97f) {
                            trimCache[bmp] = bmp
                            return
                        }

                        val scale = targetMax / maxOf(cw, ch).toFloat()
                        val dstW = cw * scale
                        val dstH = ch * scale
                        val left = (w - dstW) / 2f
                        val top = (h - dstH) / 2f

                        val out = android.graphics.Bitmap.createBitmap(
                            w, h, android.graphics.Bitmap.Config.ARGB_8888
                        )
                        val canvas = android.graphics.Canvas(out)
                        val paint = android.graphics.Paint(
                            android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG
                        )
                        canvas.drawBitmap(
                            bmp,
                            android.graphics.Rect(minX, minY, maxX + 1, maxY + 1),
                            android.graphics.RectF(left, top, left + dstW, top + dstH),
                            paint
                        )
                        trimCache[bmp] = out
                        param.result = out
                    }
                })
            }
        }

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

        // 3. Scope helpers (v8.50: skip OriginFolderIcon / pb.c0 so folders keep native Global drag animations)
        val scopeStack = ThreadLocal<java.util.ArrayDeque<Boolean>>()
        fun isFolderMorphCall(param: XC_MethodHook.MethodHookParam): Boolean {
            val self = param.thisObject ?: return false
            val clsName = self.javaClass.name
            if (clsName == "pb.c0") return true
            if (clsName.endsWith("MorphResizeView")) {
                val folderIcon = runCatching { XposedHelpers.getObjectField(self, "gdn") }.getOrNull()
                if (folderIcon != null) return true
            }
            val args = param.args
            if (args != null) {
                for (a in args) {
                    if (a != null && a.javaClass.name.contains("OriginFolderIcon")) return true
                }
            }
            return false
        }

        val scopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val stack = scopeStack.get() ?: java.util.ArrayDeque<Boolean>().also { scopeStack.set(it) }
                if (isFolderMorphCall(param)) {
                    stack.push(false)
                    return
                }
                stack.push(true)
                morphScopeDepth.set((morphScopeDepth.get() ?: 0) + 1)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val stack = scopeStack.get()
                val didInc = if (stack != null && !stack.isEmpty()) stack.pop() else true
                if (!didInc) return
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
                    if (folderPresenterClass != null && folderPresenterClass.isInstance(self)) return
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

            // v8.36: Block P5/z5 1x1 resets, cache f/g/h, try native IconRedrawManager, fallback to solid adaptive squircle
            val morphCardLogged = AtomicInteger(0)
            val p5BlockedLogged = AtomicInteger(0)
            val clean1x1Cache = Collections.synchronizedMap(WeakHashMap<Any, Bitmap>())
            val folderIconCls = XposedHelpers.findClassIfExists("com.bbk.launcher2.ui.folder.FolderIcon", cl)

            fun matchesSpanShape(w: Int, h: Int, sx: Int, sy: Int): Boolean {
                if (w <= 0 || h <= 0) return false
                val oneMax = currentOneCellMaxPx()
                val multiMin = (currentTargetIconPx(181) * 1.22f).toInt().coerceAtLeast(220)
                if (sx <= 1 && sy <= 1) return w <= oneMax && h <= oneMax
                if (sx > 1 && sy == 1) return w > multiMin && w > (h * 1.25f)
                if (sx == 1 && sy > 1) return h > multiMin && h > (w * 1.25f)
                return w > multiMin && h > multiMin && Math.abs(w - h) <= (maxOf(w, h) * 0.35f)
            }

            fun extractAdaptiveBgColor(bmp: Bitmap, ctx: Context): Int {
                val w = bmp.width
                val h = bmp.height
                val counts = HashMap<Int, Int>()
                val sumR = HashMap<Int, Long>()
                val sumG = HashMap<Int, Long>()
                val sumB = HashMap<Int, Long>()

                fun sample(px: Int, py: Int) {
                    if (px !in 0 until w || py !in 0 until h) return
                    val c = bmp.getPixel(px, py)
                    if (android.graphics.Color.alpha(c) < 220) return
                    val r = android.graphics.Color.red(c)
                    val g = android.graphics.Color.green(c)
                    val b = android.graphics.Color.blue(c)
                    val key = ((r and 0xF0) shl 16) or ((g and 0xF0) shl 8) or (b and 0xF0)
                    counts[key] = (counts[key] ?: 0) + 1
                    sumR[key] = (sumR[key] ?: 0L) + r
                    sumG[key] = (sumG[key] ?: 0L) + g
                    sumB[key] = (sumB[key] ?: 0L) + b
                }

                // Sample mid-edge bands (30%..70% along each side at 10% and 16% inset) to skip transparent rounded corners
                for (insetPct in intArrayOf(10, 16)) {
                    val ix = (w * insetPct / 100).coerceIn(1, (w - 2).coerceAtLeast(1))
                    val iy = (h * insetPct / 100).coerceIn(1, (h - 2).coerceAtLeast(1))
                    for (t in 30..70 step 4) {
                        val sxp = (w * t / 100).coerceIn(0, w - 1)
                        val syp = (h * t / 100).coerceIn(0, h - 1)
                        sample(sxp, iy)
                        sample(sxp, (h - 1 - iy).coerceIn(0, h - 1))
                        sample(ix, syp)
                        sample((w - 1 - ix).coerceIn(0, w - 1), syp)
                    }
                }

                val best = counts.maxByOrNull { it.value }
                if (best != null && best.value >= 4) {
                    val n = best.value.toLong()
                    val r = ((sumR[best.key] ?: 0L) / n).toInt().coerceIn(0, 255)
                    val g = ((sumG[best.key] ?: 0L) / n).toInt().coerceIn(0, 255)
                    val b = ((sumB[best.key] ?: 0L) / n).toInt().coerceIn(0, 255)
                    return android.graphics.Color.rgb(r, g, b)
                }

                val night = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                return if (night) android.graphics.Color.rgb(34, 34, 38) else android.graphics.Color.rgb(244, 244, 248)
            }

            fun drawableToBitmap(d: Drawable): Bitmap {
                if (d is BitmapDrawable && d.bitmap != null && !d.bitmap.isRecycled) return d.bitmap
                return runCatching {
                    val gdjClass = XposedHelpers.findClassIfExists("u7.gdj", cl)
                    if (gdjClass != null) XposedHelpers.callStaticMethod(gdjClass, "gdg", d) as? Bitmap else null
                }.getOrNull() ?: run {
                    val w = d.intrinsicWidth.takeIf { it > 0 } ?: 144
                    val h = d.intrinsicHeight.takeIf { it > 0 } ?: 144
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        val canvas = Canvas(bmp)
                        d.setBounds(0, 0, w, h)
                        d.draw(canvas)
                    }
                }
            }

            fun resolveClean1x1Bitmap(self: Any, fallbackDrawable: Drawable): Bitmap {
                clean1x1Cache[self]?.takeIf { !it.isRecycled && it.width <= currentOneCellMaxPx() && it.height <= currentOneCellMaxPx() }?.let { return it }
                val fromIconMgr = runCatching {
                    val info = XposedHelpers.callMethod(self, "D5")
                    val mgrCls = XposedHelpers.findClassIfExists(
                        "com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", cl
                    )
                    if (info != null && mgrCls != null) {
                        val mgr = XposedHelpers.callStaticMethod(mgrCls, "getInstance")
                        val d = XposedHelpers.callMethod(mgr, "getDrawable", info, true) as? Drawable
                        if (d != null) drawableToBitmap(d) else null
                    } else null
                }.getOrNull()?.takeIf { !it.isRecycled && it.width <= currentOneCellMaxPx() && it.height <= currentOneCellMaxPx() }
                if (fromIconMgr != null) {
                    clean1x1Cache[self] = fromIconMgr
                    return fromIconMgr
                }
                val bmp = drawableToBitmap(fallbackDrawable)
                if (bmp.width <= currentOneCellMaxPx() && bmp.height <= currentOneCellMaxPx()) {
                    clean1x1Cache[self] = bmp
                }
                return bmp
            }

            fun tryNativeRedraw(ctx: Context, self: Any, sx: Int, sy: Int): Bitmap? {
                val comp = runCatching {
                    XposedHelpers.callMethod(self, "getComponentName") as? android.content.ComponentName
                }.getOrNull() ?: return null
                // 1. Try presenter.e4 first
                val viaE4 = runCatching {
                    XposedHelpers.callStaticMethod(
                        presenterClass, "e4",
                        self, false, comp.packageName, comp.className, sx, sy, 0, 1
                    ) as? Bitmap
                }.getOrNull()?.takeIf { !it.isRecycled && matchesSpanShape(it.width, it.height, sx, sy) }
                if (viaE4 != null) return viaE4

                // 2. Try IconRedrawManager.createIconBitmap directly
                return runCatching {
                    val gdjCls = XposedHelpers.findClassIfExists("u7.gdj", cl)
                    val gdqCls = XposedHelpers.findClassIfExists("u7.gdq", cl)
                    val bcGdjCls = XposedHelpers.findClassIfExists("bc.gdj", cl)
                    val style = gdqCls?.let {
                        runCatching { XposedHelpers.callStaticMethod(it, "gdj") as? Int }.getOrNull()
                    } ?: 1
                    var mgr = gdjCls?.let {
                        runCatching { XposedHelpers.getStaticObjectField(it, "gdc") }.getOrNull()
                    }
                    if (mgr == null && bcGdjCls != null && gdqCls != null) {
                        val themePath = runCatching {
                            XposedHelpers.callStaticMethod(gdqCls, "gdn") as? String
                        }.getOrNull()
                        if (!themePath.isNullOrEmpty()) {
                            mgr = runCatching {
                                XposedHelpers.callStaticMethod(bcGdjCls, "gda", themePath, style)
                            }.getOrNull()
                        }
                    }
                    if (mgr != null) {
                        XposedHelpers.callMethod(
                            mgr, "createIconBitmap",
                            ctx, comp.packageName, comp.className,
                            false, sx, sy, false, -1, style, false, false
                        ) as? Bitmap
                    } else null
                }.getOrNull()?.takeIf { !it.isRecycled && matchesSpanShape(it.width, it.height, sx, sy) }
            }

            fun upgradeMorphDrawable(self: Any, spanArg: Any?, drawable: Drawable): BitmapDrawable? {
                val iconView = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull()
                if (iconView != null && folderIconCls != null && folderIconCls.isInstance(iconView)) return null

                val sx = if (spanArg != null) runCatching { XposedHelpers.getIntField(spanArg, "gdc") }.getOrDefault(1) else 1
                val sy = if (spanArg != null) runCatching { XposedHelpers.getIntField(spanArg, "gdd") }.getOrDefault(1) else 1
                val isMultiCell = sx > 1 || sy > 1

                if (drawable is BitmapDrawable && matchesSpanShape(drawable.intrinsicWidth, drawable.intrinsicHeight, sx, sy)) {
                    return null
                }

                val ctx = runCatching {
                    XposedHelpers.getObjectField(self, "gda") as? Context
                }.getOrNull() ?: return null

                val kClass = XposedHelpers.findClassIfExists(
                    "com.bbk.launcher2.launcherCommon.util.k", cl
                )
                fun wrapBmp(bmp: Bitmap): BitmapDrawable {
                    return runCatching {
                        if (kClass != null) {
                            XposedHelpers.newInstance(kClass, ctx.resources, bmp) as? BitmapDrawable
                        } else null
                    }.getOrNull() ?: BitmapDrawable(ctx.resources, bmp)
                }

                if (!isMultiCell) {
                    val cleanBmp = resolveClean1x1Bitmap(self, drawable)
                    return if (drawable is BitmapDrawable && drawable.bitmap === cleanBmp) null else wrapBmp(cleanBmp)
                }

                val cleanBmp = resolveClean1x1Bitmap(self, drawable)
                val cellLayout = runCatching { XposedHelpers.callMethod(self, "k5") }.getOrNull()
                val cellW = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getCellWidth") as? Int }.getOrNull() } ?: 253).coerceAtLeast(150)
                val cellH = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getCellHeight") as? Int }.getOrNull() } ?: 281).coerceAtLeast(160)
                val gapW = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getWidthGap") as? Int }.getOrNull() } ?: 16).coerceAtLeast(0)
                val gapH = (cellLayout?.let { runCatching { XposedHelpers.callMethod(it, "getHeightGap") as? Int }.getOrNull() } ?: 16).coerceAtLeast(0)

                val target1x1 = currentTargetIconPx(181)
                val baseW = maxOf(cleanBmp.width, target1x1).coerceIn(136, (cellW - 12).coerceAtLeast(184))
                val baseH = maxOf(cleanBmp.height, target1x1).coerceIn(136, (cellW - 12).coerceAtLeast(184))
                val maxW = (cellW * sx + gapW * (sx - 1) - 12).coerceAtLeast(baseW)
                val maxH = (cellH * sy + gapH * (sy - 1) - 56).coerceAtLeast(baseH)
                val cardW = (baseW + (sx - 1) * (cellW + gapW)).coerceIn(baseW, maxW)
                val cardH = (baseH + (sy - 1) * (cellH + gapH)).coerceIn(baseH, maxH)

                val nativeCard = tryNativeRedraw(ctx, self, sx, sy)
                val mode = if (nativeCard != null) "nativeRedraw" else "adaptiveSolid"
                val cardBmp = nativeCard ?: Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888).also { bmp ->
                    val c = Canvas(bmp)
                    val bgColor = extractAdaptiveBgColor(cleanBmp, ctx)
                    val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = bgColor
                    }
                    val radius = (minOf(cardW, cardH) * 0.25f).coerceIn(38f, 84f)
                    val rect = android.graphics.RectF(0f, 0f, cardW.toFloat(), cardH.toFloat())
                    c.drawRoundRect(rect, radius, radius, bgPaint)

                    val scaleRatio = if (sx > 1 && sy > 1) 0.78f else 0.84f
                    val iconSide = (minOf(cardW, cardH) * scaleRatio).toInt().coerceAtLeast(100)
                    val left = (cardW - iconSide) / 2
                    val top = (cardH - iconSide) / 2
                    val dst = android.graphics.Rect(left, top, left + iconSide, top + iconSide)
                    val bmpPaint = android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG
                    )
                    c.drawBitmap(cleanBmp, null, dst, bmpPaint)
                }

                val cardWrapped = wrapBmp(cardBmp)
                // Cache into presenter f (2x1), g (1x2), h (2x2) and mark mSupportMorph=true so A5/B5 never fall back to P5
                runCatching {
                    when {
                        sx == 2 && sy == 1 -> XposedHelpers.setObjectField(self, "f", cardWrapped)
                        sx == 1 && sy == 2 -> XposedHelpers.setObjectField(self, "g", cardWrapped)
                        sx == 2 && sy == 2 -> XposedHelpers.setObjectField(self, "h", cardWrapped)
                    }
                    XposedHelpers.setBooleanField(self, "i", true)
                }
                if (morphCardLogged.incrementAndGet() <= 25) {
                    XposedBridge.log("$TAG Built morph [$mode] ${cardBmp.width}x${cardBmp.height} span=${sx}x${sy} src=${cleanBmp.width}x${cleanBmp.height}")
                }
                return cardWrapped
            }

            // Block r7.gdk.P5() from resetting 3rd-party desktop/hotseat icons back to 1x1 or mutating spanArg
            runCatching {
                XposedBridge.hookAllMethods(presenterClass, "P5", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val iconView = runCatching { XposedHelpers.callMethod(self, "C5") }.getOrNull()
                        if (iconView != null && folderIconCls != null && folderIconCls.isInstance(iconView)) return
                        val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                        val container = runCatching { XposedHelpers.callMethod(info, "getContainer") as? Long }.getOrNull() ?: return
                        if (container != -100L && container != -101L) return

                        runCatching { XposedHelpers.setBooleanField(self, "i", true) }
                        val existing = iconView?.let {
                            runCatching { XposedHelpers.callMethod(it, "getIcon") as? Drawable }.getOrNull()
                        }
                        param.result = existing
                        if (p5BlockedLogged.incrementAndGet() <= 20) {
                            XposedBridge.log("$TAG Blocked r7.gdk.P5() 1x1 reset for span=${param.args.getOrNull(0)}")
                        }
                    }
                })
            }

            // Keep mSupportMorph (r7.gdk.i) = true after z5() for desktop/hotseat app icons
            runCatching {
                XposedBridge.hookAllMethods(presenterClass, "z5", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val info = runCatching { XposedHelpers.callMethod(self, "D5") }.getOrNull() ?: return
                        val container = runCatching { XposedHelpers.callMethod(info, "getContainer") as? Long }.getOrNull() ?: return
                        if (container == -100L || container == -101L) {
                            runCatching { XposedHelpers.setBooleanField(self, "i", true) }
                        }
                    }
                })
            }

            // Prevent pb.w1.X5() ("don't support big icon:") from resetting multi-cell icons to 1x1 on launcher reload
            val inBindItems = ThreadLocal<Int>()
            val wsPresenterCls = XposedHelpers.findClassIfExists("pb.w1", cl)
            val gmGdaForBind = XposedHelpers.findClassIfExists("gm.gda", cl)
            if (wsPresenterCls != null && gmGdaForBind != null) {
                runCatching {
                    XposedBridge.hookAllMethods(wsPresenterCls, "X5", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            inBindItems.set((inBindItems.get() ?: 0) + 1)
                        }
                        override fun afterHookedMethod(param: MethodHookParam) {
                            inBindItems.set(((inBindItems.get() ?: 1) - 1).coerceAtLeast(0))
                        }
                    })
                    XposedBridge.hookAllMethods(gmGdaForBind, "r", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if ((inBindItems.get() ?: 0) > 0) {
                                param.result = false
                            }
                        }
                    })
                }
            }

            for (drawGetter in listOf("f", "B5")) {
                XposedBridge.hookAllMethods(presenterClass, drawGetter, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val drawable = param.result as? Drawable ?: return
                        val self = param.thisObject ?: return
                        val upgraded = upgradeMorphDrawable(self, param.args.getOrNull(0), drawable)
                        if (upgraded != null) {
                            param.result = upgraded
                            if (drawableWrapLogged.compareAndSet(false, true)) {
                                XposedBridge.log(
                                    "$TAG Wrapped ${drawable.javaClass.name} -> ${upgraded.javaClass.name} (${upgraded.intrinsicWidth}x${upgraded.intrinsicHeight})"
                                )
                            }
                        }
                    }
                })
            }

            for (mName in listOf("O5", "t4", "i", "d5", "L5", "M5", "Z4", "S4", "P4", "J5")) {
                runCatching { XposedBridge.hookAllMethods(presenterClass, mName, scopeHook) }
            }
        }

        // v8.50: Do not wrap pb.c0 in scopeHook; stock Global already supports folder morphing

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
                    val targetView = param.args.getOrNull(0)
                    if (targetView != null && targetView.javaClass.name.contains("OriginFolderIcon")) {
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
                            // v8.37: Keep launcher's target (gda, gdb) so left/up resizing expands in the dragged direction
                            val p4Sx = runCatching { XposedHelpers.getIntField(span, "gdc") }.getOrDefault(1)
                            val p4Sy = runCatching { XposedHelpers.getIntField(span, "gdd") }.getOrDefault(1)
                            if (p4Sx <= 1 && p4Sy <= 1) {
                                presenterTargetSpan.remove(self)
                            } else {
                                val p4Cx = runCatching { XposedHelpers.getIntField(span, "gda") }.getOrDefault(0)
                                val p4Cy = runCatching { XposedHelpers.getIntField(span, "gdb") }.getOrDefault(0)
                                presenterTargetSpan[self] = intArrayOf(p4Cx, p4Cy, p4Sx, p4Sy)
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
                                    runCatching { XposedHelpers.callMethod(lp, "gdl", sx) }
                                    runCatching { XposedHelpers.callMethod(lp, "gdm", sy) }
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
                                runCatching { XposedHelpers.callMethod(lp, "gdl", sx) }
                                runCatching { XposedHelpers.callMethod(lp, "gdm", sy) }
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
                            val pres = runCatching { XposedHelpers.getObjectField(self, "gdh") }.getOrNull()
                            if (pres != null) {
                                if (snap[2] <= 1 && snap[3] <= 1) {
                                    presenterTargetSpan.remove(pres)
                                } else {
                                    presenterTargetSpan[pres] = intArrayOf(snap[0], snap[1], snap[2], snap[3])
                                }
                            }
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
                                    runCatching { XposedHelpers.callMethod(lp, "gdl", sx) }
                                    runCatching { XposedHelpers.callMethod(lp, "gdm", sy) }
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

        // v8.49: Keep gm.gda.y()=false (phone) in q1.gda.gdg() so 1x2 & 2x1 folder drag candidates are included
        val morphResizeHelperClass = XposedHelpers.findClassIfExists("q1.gda", cl)
        if (morphResizeHelperClass != null) {
            val gdgLogged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(morphResizeHelperClass, "gdg", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (gdgLogged.incrementAndGet() <= 6) {
                            val list = runCatching {
                                XposedHelpers.getObjectField(param.thisObject, "gda") as? List<*>
                            }.getOrNull()
                            val spans = list?.mapNotNull { item ->
                                runCatching {
                                    val gdw = XposedHelpers.callMethod(item, "gdc")
                                    val sx = XposedHelpers.getIntField(gdw, "gdc")
                                    val sy = XposedHelpers.getIntField(gdw, "gdd")
                                    "${sx}x${sy}"
                                }.getOrNull()
                            }?.distinct()?.joinToString(",")
                            XposedBridge.log("$TAG q1.gda.gdg() candidates=${list?.size ?: -1} spans=[$spans]")
                        }
                    }
                })
            }
            // v8.51: Replace strict contains()+80% check in q1.gda.gdb(Rect) with IoU matching to remove drag dead zones
            val gdbLogged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(morphResizeHelperClass, "gdb", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dragRect = param.args.getOrNull(0) as? android.graphics.Rect ?: return
                        if (dragRect.width() <= 0 || dragRect.height() <= 0) return
                        val list = runCatching {
                            XposedHelpers.getObjectField(param.thisObject, "gda") as? List<*>
                        }.getOrNull() ?: return
                        if (list.isEmpty()) return

                        val dragArea = dragRect.width().toFloat() * dragRect.height().toFloat()
                        var bestSpan: Any? = null
                        var bestIou = 0f
                        var secondIou = 0f

                        for (item in list) {
                            if (item == null) continue
                            val candRect = runCatching {
                                XposedHelpers.callMethod(item, "gdd") as? android.graphics.Rect
                            }.getOrNull() ?: continue
                            val candSpan = runCatching {
                                XposedHelpers.callMethod(item, "gdc")
                            }.getOrNull() ?: continue
                            val cx = runCatching { XposedHelpers.getIntField(candSpan, "gda") }.getOrDefault(0)
                            val cy = runCatching { XposedHelpers.getIntField(candSpan, "gdb") }.getOrDefault(0)
                            if (cx < 0 || cy < 0) continue

                            val cw = candRect.width()
                            val ch = candRect.height()
                            if (cw <= 0 || ch <= 0) continue

                            val il = maxOf(dragRect.left, candRect.left)
                            val it = maxOf(dragRect.top, candRect.top)
                            val ir = minOf(dragRect.right, candRect.right)
                            val ib = minOf(dragRect.bottom, candRect.bottom)
                            if (ir <= il || ib <= it) continue

                            val interArea = (ir - il).toFloat() * (ib - it).toFloat()
                            val unionArea = dragArea + (cw.toFloat() * ch.toFloat()) - interArea
                            if (unionArea <= 0f) continue
                            val iou = interArea / unionArea

                            if (iou > bestIou) {
                                secondIou = bestIou
                                bestIou = iou
                                bestSpan = candSpan
                            } else if (iou > secondIou) {
                                secondIou = iou
                            }
                        }

                        if (bestSpan != null && bestIou >= 0.48f && (bestIou - secondIou) >= 0.03f) {
                            param.result = bestSpan
                            if (gdbLogged.incrementAndGet() <= 10) {
                                XposedBridge.log("$TAG q1.gda.gdb() IoU=${"%.2f".format(bestIou)} (2nd=${"%.2f".format(secondIou)}) -> $bestSpan")
                            }
                        } else {
                            param.result = null
                        }
                    }
                })
            }
        }

        // v8.34: Keep touch routing intact & bypass ItemIcon.o3 1x1 clamp cleanly with (0,0,w,h) bounds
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
        }

        val itemIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherIcon.ui.icon.ItemIcon", cl
        )
        if (itemIconClass != null && morphIconClass != null) {
            val o3Logged = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(itemIconClass, "o3", object : XC_MethodHook() {
                    private fun resolveSpan(iconView: View): Pair<Int, Int> {
                        val presenter = runCatching { XposedHelpers.callMethod(iconView, "getPresenter") }.getOrNull()
                        val snap = presenter?.let { presenterTargetSpan[it] }
                        if (snap != null && (snap[2] > 1 || snap[3] > 1)) {
                            return snap[2] to snap[3]
                        }
                        val lp = iconView.layoutParams
                        if (lp != null) {
                            val lx = runCatching { XposedHelpers.getIntField(lp, "gdh") }.getOrNull()
                                ?: runCatching { XposedHelpers.getIntField(lp, "cellHSpan") }.getOrNull()
                            val ly = runCatching { XposedHelpers.getIntField(lp, "gdi") }.getOrNull()
                                ?: runCatching { XposedHelpers.getIntField(lp, "cellVSpan") }.getOrNull()
                            if (lx != null && ly != null && lx in 1..4 && ly in 1..4 && (lx > 1 || ly > 1)) {
                                return lx to ly
                            }
                        }
                        val cs = runCatching { XposedHelpers.callMethod(iconView, "getCellAndSpan") }.getOrNull()
                        if (cs != null) {
                            val sx = runCatching { XposedHelpers.getIntField(cs, "gdc") }.getOrDefault(1)
                            val sy = runCatching { XposedHelpers.getIntField(cs, "gdd") }.getOrDefault(1)
                            if (sx > 1 || sy > 1) return sx to sy
                        }
                        return 1 to 1
                    }

                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        if (!morphIconClass.isInstance(iconView)) return
                        val (sx, sy) = resolveSpan(iconView)
                        val argD = param.args.getOrNull(0) as? Drawable
                        val oneMax = currentOneCellMaxPx()
                        val isLargeArg = argD != null && (argD.intrinsicWidth > oneMax || argD.intrinsicHeight > oneMax)
                        if (sx <= 1 && sy <= 1 && !isLargeArg) return
                        val oldI1 = runCatching { XposedHelpers.getBooleanField(iconView, "I1") }.getOrDefault(false)
                        param.setObjectExtra("rin_o3_old_i1", oldI1)
                        param.setObjectExtra("rin_o3_span", intArrayOf(sx, sy))
                        runCatching { XposedHelpers.setBooleanField(iconView, "I1", true) }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val iconView = param.thisObject as? View ?: return
                        val res = param.result as? Drawable ?: return
                        val oldI1 = param.getObjectExtra("rin_o3_old_i1") as? Boolean
                        if (oldI1 == null) {
                            // Expand cached 1x1 square drawables to scaled targetPx (skip tiny thumbnails inside OriginFolder)
                            if (!iconView.javaClass.name.contains("OriginFolderClickIcon") && !iconView.javaClass.name.contains("AllAppIcon")) {
                                val targetPx = currentTargetIconPx(baseOrigIconPx)
                                val container = runCatching { XposedHelpers.callMethod(iconView, "getItemContainer") as? Long }.getOrNull() ?: -100L
                                if (container == -101L && res.javaClass.name == "u7.gds") {
                                    val bmp = runCatching { XposedHelpers.getObjectField(res, "gda") as? Bitmap }.getOrNull()
                                    if (bmp != null && !bmp.isRecycled && hasOpaqueCorners(bmp)) {
                                        val masked = applySquircleMask(bmp, bmp.width)
                                        runCatching { XposedHelpers.setObjectField(res, "gda", masked) }
                                    }
                                }
                                if (effectiveIconScale > 1.01f) {
                                    val iw = res.intrinsicWidth
                                    val ih = res.intrinsicHeight
                                    if (iw in 100 until targetPx && ih in 100 until targetPx && Math.abs(iw - ih) <= 8) {
                                        res.setBounds(0, 0, targetPx, targetPx)
                                    }
                                }
                            }
                            return
                        }
                        runCatching { XposedHelpers.setBooleanField(iconView, "I1", oldI1) }
                        val span = param.getObjectExtra("rin_o3_span") as? IntArray ?: return
                        val iw = res.intrinsicWidth
                        val ih = res.intrinsicHeight
                        if (iw > 0 && ih > 0) {
                            // Never use non-zero left/top; TextView centers top compoundDrawables itself.
                            res.setBounds(0, 0, iw, ih)
                            val oneMax = currentOneCellMaxPx()
                            if (res.javaClass.name == "u7.gds" && (iw > oneMax || ih > oneMax)) {
                                runCatching { XposedHelpers.setFloatField(res, "gdb", 1.0f) }
                            }
                            if (o3Logged.incrementAndGet() <= 20) {
                                XposedBridge.log("$TAG o3 preserved ${iw}x${ih} bounds=${res.bounds} span=${span[0]}x${span[1]} cls=${res.javaClass.simpleName}")
                            }
                        }
                    }
                })
            }
        }

        // 5. Fix NullPointerException in nb.gdk.gdd() when resizing folders
        val folderMorphAnimClass = XposedHelpers.findClassIfExists("nb.gdk", cl)
        if (folderMorphAnimClass != null) {
            // v8.49: Do not force gm.gda.y()=true (tablet) in nb.gdk
            // v8.48: Pause morphScopeDepth inside e7.gdb.p/o and nb.gdk.gdh so gm.gda.x() stays true and Global r(...) keys hit
            val savedDepthE7 = ThreadLocal<Int>()
            val savedDepthGdh = ThreadLocal<Int>()
            val gdhLogged = AtomicInteger(0)
            if (e7GdbCls != null) {
                val e7PauseHook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val prev = morphScopeDepth.get() ?: 0
                        savedDepthE7.set(prev)
                        if (prev > 0) morphScopeDepth.set(0)
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val prev = savedDepthE7.get() ?: 0
                        if (prev > 0) morphScopeDepth.set(prev)
                        savedDepthE7.set(0)
                    }
                }
                runCatching { XposedBridge.hookAllMethods(e7GdbCls, "p", e7PauseHook) }
                runCatching { XposedBridge.hookAllMethods(e7GdbCls, "o", e7PauseHook) }
            }
            runCatching {
                XposedBridge.hookAllMethods(folderMorphAnimClass, "gdh", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val prev = morphScopeDepth.get() ?: 0
                        savedDepthGdh.set(prev)
                        if (prev > 0) morphScopeDepth.set(0)
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val prev = savedDepthGdh.get() ?: 0
                        if (prev > 0) morphScopeDepth.set(prev)
                        savedDepthGdh.set(0)

                        val self = param.thisObject ?: return
                        val arg0 = param.args.getOrNull(0) as? Int
                        val arg1 = param.args.getOrNull(1) as? Int
                        var gdkObj = runCatching { XposedHelpers.getObjectField(self, "gdk") }.getOrNull()
                        var gdlObj = runCatching { XposedHelpers.getObjectField(self, "gdl") }.getOrNull()
                        if ((gdkObj == null || gdlObj == null) && e7GdbCls != null) {
                            val gddCls = XposedHelpers.findClassIfExists("u7.gdd", cl)
                            val gdqCls = XposedHelpers.findClassIfExists("u7.gdq", cl)
                            val e7Inst = runCatching { XposedHelpers.callStaticMethod(e7GdbCls, "l") }.getOrNull()
                            val env = if (gddCls != null) runCatching { XposedHelpers.callStaticMethod(gddCls, "gdq") }.getOrNull() else null
                            val layoutType = if (env != null) runCatching { XposedHelpers.callMethod(env, "k") as? Int }.getOrNull() else null
                            val iconSize = if (gdqCls != null) runCatching { XposedHelpers.callStaticMethod(gdqCls, "gdi") as? Int }.getOrNull() else null
                            if (e7Inst != null && layoutType != null && iconSize != null) {
                                val st0 = arg0 ?: runCatching { XposedHelpers.getIntField(self, "gdf") }.getOrNull()
                                val st1 = arg1 ?: runCatching { XposedHelpers.getIntField(self, "gde") }.getOrNull()
                                if (gdkObj == null && st0 != null) {
                                    val fb = runCatching { XposedHelpers.callMethod(e7Inst, "o", layoutType, iconSize, st0) }.getOrNull()
                                    if (fb != null) {
                                        XposedHelpers.setObjectField(self, "gdk", fb)
                                        gdkObj = fb
                                    }
                                }
                                if (gdlObj == null && st1 != null) {
                                    val fb = runCatching { XposedHelpers.callMethod(e7Inst, "o", layoutType, iconSize, st1) }.getOrNull()
                                    if (fb != null) {
                                        XposedHelpers.setObjectField(self, "gdl", fb)
                                        gdlObj = fb
                                    }
                                }
                            }
                        }
                        if (gdhLogged.incrementAndGet() <= 12) {
                            XposedBridge.log("$TAG nb.gdk.gdh($arg0,$arg1) gdk=${gdkObj != null} gdl=${gdlObj != null}")
                        }
                    }
                })
            }
            // v8.52: Smooth 350ms folder morph without Frame-0 stall skip or per-frame logging
            val animDiagCount = AtomicInteger(0)
            runCatching {
                XposedBridge.hookAllMethods(folderMorphAnimClass, "gdd", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject ?: return
                        val va = runCatching {
                            XposedHelpers.getObjectField(self, "gdo") as? android.animation.ValueAnimator
                        }.getOrNull() ?: return

                        val sysScale = runCatching {
                            XposedHelpers.callStaticMethod(
                                android.animation.ValueAnimator::class.java,
                                "getDurationScale"
                            ) as? Float
                        }.getOrNull() ?: 1f

                        val targetDur = if (sysScale in 0.1f..0.95f) {
                            Math.round(350f / sysScale).toLong().coerceIn(350L, 700L)
                        } else {
                            350L
                        }
                        va.duration = targetDur
                        runCatching { va.currentPlayTime = 0L }

                        if (animDiagCount.incrementAndGet() <= 6) {
                            XposedBridge.log("$TAG nb.gdk.gdd() v8.52 dur=${va.duration} sysScale=$sysScale running=${va.isRunning}")
                        }
                    }
                })
            }
            // Mirror pb.c0$gda.gdb() (tap) by setting BlurView morphSpan on drag start (pb.c0$gdd.gdb())
            val dragStartListenerCls = XposedHelpers.findClassIfExists("pb.c0\$gdd", cl)
            if (dragStartListenerCls != null) {
                runCatching {
                    XposedBridge.hookAllMethods(dragStartListenerCls, "gdb", object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            val presenter = runCatching { XposedHelpers.getObjectField(self, "gdd") }.getOrNull() ?: return
                            val folderIcon = runCatching { XposedHelpers.getObjectField(presenter, "s") }.getOrNull() ?: return
                            val blurView = runCatching { XposedHelpers.callMethod(folderIcon, "getNewBlurView") }.getOrNull() ?: return
                            val srcSpan = runCatching { XposedHelpers.getObjectField(presenter, "p") }.getOrNull() ?: return
                            runCatching { XposedHelpers.callMethod(blurView, "setMorphSpan", srcSpan) }
                        }
                    })
                }
            }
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
                        val (_, _, sx, sy) = match.value
                        val argSx = runCatching { XposedHelpers.getIntField(gdkArg, "gdc") }.getOrDefault(1)
                        val argSy = runCatching { XposedHelpers.getIntField(gdkArg, "gdd") }.getOrDefault(1)
                        if (argSx <= 1 && argSy <= 1 && (sx > 1 || sy > 1)) {
                            runCatching {
                                XposedHelpers.setIntField(gdkArg, "gdc", sx)
                                XposedHelpers.setIntField(gdkArg, "gdd", sy)
                            }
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
                        val spanArg = param.args.getOrNull(1) ?: return
                        val info = runCatching { XposedHelpers.callMethod(presenter, "D5") }.getOrNull()
                        val container = info?.let { runCatching { XposedHelpers.callMethod(it, "getContainer") as? Long }.getOrNull() }
                        if (container != null && container != -100L && container != -101L) {
                            presenterTargetSpan.remove(presenter)
                            return
                        }

                        val argCx = runCatching { XposedHelpers.getIntField(spanArg, "gda") }.getOrDefault(0)
                        val argCy = runCatching { XposedHelpers.getIntField(spanArg, "gdb") }.getOrDefault(0)
                        var sx = runCatching { XposedHelpers.getIntField(spanArg, "gdc") }.getOrDefault(1)
                        var sy = runCatching { XposedHelpers.getIntField(spanArg, "gdd") }.getOrDefault(1)

                        if (sx > 1 || sy > 1) {
                            // Keep new (argCx, argCy) from drag-and-drop or directional resize
                            presenterTargetSpan[presenter] = intArrayOf(argCx, argCy, sx, sy)
                        } else {
                            val snap = presenterTargetSpan[presenter] ?: return
                            if (snap[2] <= 1 && snap[3] <= 1) return
                            sx = snap[2]
                            sy = snap[3]
                            runCatching {
                                XposedHelpers.setIntField(spanArg, "gdc", sx)
                                XposedHelpers.setIntField(spanArg, "gdd", sy)
                            }
                            presenterTargetSpan[presenter] = intArrayOf(argCx, argCy, sx, sy)
                        }

                        val curD = param.args.getOrNull(0) as? Drawable
                        val multiMin = (currentTargetIconPx(181) * 1.22f).toInt().coerceAtLeast(220)
                        val oneMax = currentOneCellMaxPx()
                        val shapeOk = curD != null && when {
                            sx > 1 && sy == 1 -> curD.intrinsicWidth > multiMin && curD.intrinsicWidth > curD.intrinsicHeight * 1.25f
                            sx == 1 && sy > 1 -> curD.intrinsicHeight > multiMin && curD.intrinsicHeight > curD.intrinsicWidth * 1.25f
                            sx > 1 && sy > 1 -> curD.intrinsicWidth > multiMin && curD.intrinsicHeight > multiMin &&
                                Math.abs(curD.intrinsicWidth - curD.intrinsicHeight) <= maxOf(curD.intrinsicWidth, curD.intrinsicHeight) * 0.35f
                            else -> true
                        }
                        if ((sx > 1 || sy > 1) && !shapeOk) {
                            val upgraded = runCatching { XposedHelpers.callMethod(presenter, "f", spanArg) as? Drawable }.getOrNull()
                            if (upgraded != null && (upgraded.intrinsicWidth > oneMax || upgraded.intrinsicHeight > oneMax)) {
                                param.args[0] = upgraded
                            }
                        }
                        XposedBridge.log("$TAG Y8 before span=($argCx,$argCy:${sx}x${sy}) d=${(param.args.getOrNull(0) as? Drawable)?.let { "${it.intrinsicWidth}x${it.intrinsicHeight}" }}")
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
