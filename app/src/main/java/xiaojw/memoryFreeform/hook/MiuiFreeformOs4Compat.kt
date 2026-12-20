package xiaojw.memoryFreeform.hook

import android.graphics.Rect
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import xiaojw.memoryFreeform.core.WindowSizing

/**
 * ★ fix196：**HyperOS 4.0 小窗位置兼容层**（3.0 的钩子一个都没删，只在 4.0 上多装这一层）。
 *
 * ## 为什么 3.0 的出生钩子在 4.0 上「看起来失效」
 *
 * 4.0（Android 17 / SDK 37）给小窗位置加了一条**系统自己的记忆通道**——
 * 反编译 `/system/framework/services.jar` + `/system_ext/framework/miui-services.jar` 实证：
 *
 * ```
 * LaunchParamsController.hasFreeformDesktopMemory(Task)Z
 * LaunchParamsController.getFreeformLastPosition(Task)Rect
 * LaunchParamsController.getFreeformLastScale(Task)F
 * ```
 *
 * 并被这三条启动链路消费（都在 4.0 新增/改写的代码里）：
 *
 * | 入口 | 位置 |
 * |---|---|
 * | `MiuiFreeformServiceImpl.addLaunchFreeformActivityOptionIfNeed` | 0x339 `hasFreeformDesktopMemory` → `setLaunchBounds(lastPosition)` |
 * | `MiuiFreeFormManagerService.updateBoundsAndScaleByOptions` | 0x014 先读系统记忆，命中就**顶掉** options 里的 launchBounds |
 * | `MiuiFreeFormManagerService.onStartActivity(Task, ActivityOptions, Intent, String)` | 0x1AE 读系统记忆覆盖缩放/朝向 |
 *
 * ⚠ 上表三条链路都包在 `MiuiDesktopModeUtils.isDesktopActive()` 里（普通手机不开"桌面模式"
 *   时整段跳过）——所以它是**桌面模式 / 平板 PC 模式 / 部分 launcher 拉起路径**上的覆盖源。
 *   另有一处**没有**桌面模式门控：`MiuiFreeFormActivityStack.<init>` 每次建栈都会问
 *   `hasFreeformDesktopMemory`，命中就用 `getFreeformLastScale` 作为窗口缩放。
 *
 * 而 3.0 的几何是 BirthHook 在 `TaskLaunchParamsModifier.onCalculate`（更早）和
 * `addLaunchFreeformActivityOptionIfNeed` 里注入的 —— 只要系统记忆命中，后面的链路就把
 * 我们的 launchBounds 换成系统记的那个值。表现就是用户说的「3.0 的位置 hook 在 4.0 无效」：
 * 窗口确实开了，但位置/大小是澎湃自己记的，不是我们记忆里的。
 *
 * ## 本层怎么做（只加，不改）
 *
 * **接管系统记忆通道**：只要我们同时有位置和缩放记忆，
 * `hasFreeformDesktopMemory` 就返回 true、`getFreeformLastPosition` 返回**我们的矩形**、
 * `getFreeformLastScale` 返回**我们的缩放**。这样 4.0 自己的每条链路（含侧边栏 / 最近任务 /
 * 桌面模式）拿到的都是我们的记忆，不再被系统记忆覆盖。
 *
 * 三个前提（缺一不认领，原样返回给系统）：
 *  - `MiuiFreeFormActivityStack.<init>` 在 hasMemory 为 true 时会直接
 *    `setFreeformScale(getFreeformLastScale())`，所以我们**必须**同时给得出缩放，
 *    否则系统会拿到 -1 一类未初始化值；
 *  - 「记住小窗大小」关掉时不认领（那条通道位置和大小绑定，关掉就交回系统）；
 *  - 窗口已经**在屏幕上**（mode==5 且 visible）时 `getFreeformLastPosition` 返回**当前 bounds**
 *    （等于不重摆），与 3.0 `isResumingExisting` 同语义（fix63：点一下已开的小窗，几何不许跳）。
 *
 * 几何统一走 [WindowSizing.clampRect] 收边，与 BirthHook / RecordHook 同口径。
 *
 * ## 为什么不会影响 3.0
 *
 * 整个类只在 `isOs4()` 为真时安装：
 *  - `Build.VERSION.SDK_INT >= 37`（Android 17），或
 *  - 系统属性 `ro.mi.os.version.name` 以 `OS4` / `OS5` 开头（HyperOS 4 可能仍跑 Android 16 底包）。
 * 3.0 上 `install()` 直接返回，一个挂点都不装 —— 行为与 fix195 完全一致。
 */
object MiuiFreeformOs4Compat {

    private const val TAG = "SingleHand/OS4"

    private const val FREEFORM_MODE = 5

    /** 记忆里的缩放合法区间（与 RecordHook 的 SCALE_MAX_SANE 同口径）。 */
    private const val SCALE_MIN_SANE = 0.05f
    private const val SCALE_MAX_SANE = 0.95f

    /** 结果缓存最多记多久（调试浮层 / 自检用，不参与决策）。 */
    private const val PROBE_THROTTLE_MS = 500L

    @Volatile private var profile = "-"
    @Volatile private var lastHit = "-"

    private val hitsPos = AtomicInteger()
    private val hitsScale = AtomicInteger()
    private val calls = AtomicInteger()
    /** ★ fix196g：侧边栏「小窗」转换路径（launchMiniFreeFormWindowVersion2）调用/命中数。 */
    private val miniCalls = AtomicInteger()
    private val miniHits = AtomicInteger()

    /** ★ fix196h：最近一次 getFreeformLastPosition 给出的值（诊断用，独立于 lastHit 免被覆盖）。 */
    @Volatile private var lastPos = "-"
    private val probeLog = java.util.ArrayDeque<String>()

    /** 启动后的短暂几何看护：taskId → (包名, 目标矩形, 截止时间)。 */
    private data class Watch(val pkg: String, val target: Rect, val until: Long)
    private val launchWatch = java.util.concurrent.ConcurrentHashMap<Int, Watch>()

    /** 已安装挂点数（自检用）。 */
    private val installed = AtomicInteger()

    // ---------------------------------------------------------------- 安装

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val os4 = detectOs4()
        profile = if (os4) "os4(${android.os.Build.VERSION.SDK_INT}/${osName()})"
        else "os3-or-below(${android.os.Build.VERSION.SDK_INT}/${osName()})"
        if (!os4) {
            log("4.0 兼容层跳过：$profile —— 3.0 链路保持 fix195 原样")
            writeState()
            return
        }
        installMemoryChannel(lpparam)
        installSidebarMiniFreeformSite(lpparam)
        installRecentsFreeformSite(lpparam)
        startFlusher()
        log("4.0 兼容层已安装：$profile sites=${installed.get()}")
        writeState()
    }

    /**
     * 接管 4.0 的系统小窗记忆通道。
     *
     * 三个方法都是 `LaunchParamsController`（services.jar）上 MIUI 加的私有方法，
     * 4.0 的启动链路靠它们决定「这次小窗出生摆哪儿、缩放多少」。
     * 挂钩后：有我们的记忆 → 用我们的；没有 → 原样返回（系统自己决定）。
     */
    private fun installMemoryChannel(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cls = runCatching {
            XposedHelpers.findClass("com.android.server.wm.LaunchParamsController", lpparam.classLoader)
        }.getOrNull()
        if (cls == null) {
            log("LaunchParamsController 不存在（4.0 结构变了？）—— 兼容层未生效")
            lastHit = "no-LaunchParamsController"
            return
        }

        hookOne(cls, "hasFreeformDesktopMemory") { param ->
            val task = param.args.getOrNull(0) ?: return@hookOne
            calls.incrementAndGet()
            val pkg = pkgOfTask(task)
            if (pkg == null) {
                lastHit = "miss:no-pkg ${task.javaClass.name}"
                return@hookOne
            }
            val r = memoryRect(task)
            if (r == null) {
                lastHit = "miss:no-rect pkg=$pkg vis=${isVisibleFreeform(task)} b=${boundsOf(task)}"
                return@hookOne
            }
            // ⚠ 只有「位置 + 缩放」都能给得出来时才认领：4.0 的
            //   MiuiFreeFormActivityStack.<init> 会在 hasMemory 为 true 时直接
            //   setFreeformScale(getFreeformLastScale())，若我们给了 true 却给不出缩放，
            //   系统拿到的是 -1 这类未初始化值 —— 得不偿失。给不出就返回 false，让 3.0 的
            //   出生钩子照旧生效（4.0 这条通道不参与）。
            val s = memoryScale(task)
            if (s == null) {
                lastHit = "miss:no-scale pkg=$pkg"
                return@hookOne
            }
            param.result = true
            hitsPos.incrementAndGet()
            lastHit = "hit pkg=$pkg rect=$r s=$s"
        }
        hookOne(cls, "getFreeformLastPosition") { param ->
            val task = param.args.getOrNull(0) ?: return@hookOne
            if (memoryScale(task) == null) return@hookOne
            val r = memoryRect(task) ?: return@hookOne
            param.result = Rect(r)
            lastPos = "${pkgOfTask(task)} rect=$r"
            lastHit = "lastPos ${pkgOfTask(task)} rect=$r"
        }
        hookOne(cls, "getFreeformLastScale") { param ->
            val task = param.args.getOrNull(0) ?: return@hookOne
            val s = memoryScale(task) ?: return@hookOne
            param.result = s
            hitsScale.incrementAndGet()
            lastHit = "lastScale ${pkgOfTask(task)} s=$s"
        }
    }

    /**
     * ★ fix196g：**侧边栏「小窗」转换路径**——4.0 从系统侧边栏/工具栏开小窗的真实链路。
     *
     * 反编译实证（`miui-services.jar`）：
     * ```
     * ActivityTaskManagerServiceImpl.launchMiniFreeFormWindowVersion2(taskId, corner, reason, fromRect)
     *   → addFreeFormActivityStackFromStartSmallFreeform(task, corner, reason, fromRect)
     *       → getPossibleBounds(...) 算默认矩形 → setFreeformScale(系统 mini 缩放)
     *   → RootWindowContainer.enterMiuiFreeformTask(task, transition)
     *       → task.setWindowingMode(5)
     *       → DisplayContentStubImpl.setFreeformTaskInitialBounds(task)   ← 在这里挂钩
     *           → getMiniFreeformBounds(taskId, stableRect, rotated) → task.setBounds(系统默认)
     *       → task.setMiuiFreeformMode(1, true, true)
     * ```
     * 这条链路**不走 Activity 启动**（是已有 task 直接切成小窗）：BirthHook 的
     * `TaskLaunchParamsModifier.onCalculate` 看到的是之前那次全屏启动（`ff=false → not-ff`），
     * 自然的记忆通道也不参与 —— 所以侧边栏第二次/对已有 task 打开时位置永远是系统默认。
     *
     * 挂点选在 `DisplayContentStubImpl.setFreeformTaskInitialBounds(Task)`（**4.0 独有类**，
     * 3.0 没有，类找不到就不装，3.0 零影响）：after 里拿到刚被设成系统默认几何的 `rootTask`，
     * 有该包（当前方向）记忆就补一次 `task.setBounds(记忆矩形)`，并把 `MiuiFreeFormActivityStack`
     * 的缩放同步成记忆缩放（仅「记住小窗大小」开着时）。
     */
    private fun installSidebarMiniFreeformSite(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cls = runCatching {
            XposedHelpers.findClass("com.android.server.wm.DisplayContentStubImpl", lpparam.classLoader)
        }.getOrNull()
        if (cls == null) {
            log("DisplayContentStubImpl 不存在（4.0 结构变了？）—— 侧边栏小窗路径未挂")
            return
        }
        val m = cls.declaredMethods.firstOrNull {
            it.name == "setFreeformTaskInitialBounds" && it.parameterTypes.size == 1
        }
        if (m == null) {
            log("setFreeformTaskInitialBounds 未找到 —— 侧边栏小窗路径未挂")
            return
        }
        runCatching { m.isAccessible = true }
        runCatching {
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { applySidebarMemory(param) }
                }
            })
            installed.incrementAndGet()
            log("setFreeformTaskInitialBounds hooked")
        }.onFailure { log("setFreeformTaskInitialBounds hook failed ${it.message}") }
    }

    /** 侧边栏小窗：把刚被系统摆好的初始几何换成我们的记忆（位置 + 可选缩放）。 */
    private fun applySidebarMemory(param: XC_MethodHook.MethodHookParam) {
        val task = param.args.getOrNull(0) ?: return
        miniCalls.incrementAndGet()
        val pkg = pkgOfTask(task) ?: run { lastHit = "mini:no-pkg"; return }
        val target = targetRect(pkg) ?: run {
            lastHit = "mini:no-target pkg=$pkg"
            probe("MINI no-target pkg=$pkg")
            return
        }
        val before = boundsOf(task)
        runCatching { XposedHelpers.callMethod(task, "setBounds", Rect(target)) }
            .onSuccess {
                miniHits.incrementAndGet()
                lastHit = "mini-set pkg=$pkg ${before ?: "-"} -> ${target.left},${target.top},${target.right},${target.bottom}"
            }
            .onFailure { lastHit = "mini-set-fail pkg=$pkg ${it.message}" }

        // 记忆缩放（仅「记住小窗大小」开着且有合法缩放记录时）
        val s = memoryScaleOf(pkg)
        if (s != null) {
            runCatching {
                val atm = XposedHelpers.getObjectField(task, "mAtmService")
                val svc = XposedHelpers.getObjectField(atm, "mMiuiFreeFormManagerService")
                val id = XposedHelpers.callMethod(task, "getRootTaskId") as? Int ?: return@runCatching
                val stack = runCatching {
                    XposedHelpers.callMethod(svc, "getMiuiFreeFormActivityStackForMiuiFB", id)
                }.getOrNull() ?: run {
                    val map = XposedHelpers.getObjectField(svc, "mFreeFormActivityStacks") as? Map<*, *>
                    map?.get(id)
                }
                if (stack != null) {
                    XposedHelpers.callMethod(stack, "setFreeformScale", s)
                    lastHit = "$lastHit s=$s"
                }
            }.onFailure { log("mini setScale fail ${it.message}") }
        }
    }

    /**
     * ★ fix196h：**从最近任务/侧边栏「快捷小窗」启动已有 task 的链路**。
     *
     * 4.0 实测（真机探针）：侧边栏开一个已在后台的 App 时，
     * `ActivityTaskSupervisorImpl.scheduleStartActivityFromRecents(task, idx, options)`：
     * ```
     *   options.launchWindowingMode == 5 && !task.inFreeformWindowingMode()
     *   → MiuiFreeFormManagerService.updateBoundsAndScaleByOptions(options, task)
     *       → hasFreeformDesktopMemory(task) / getFreeformLastPosition(task) / getFreeformLastScale(task)
     *   → MiuiFreeFormManagerService.onStartActivity(task, options, intent, pkg)
     *   → ActivityStarter.startActivityInner(...) 用 options 把 task 变成小窗
     * ```
     * 但实测窗口仍落在默认矩形（`162,261`），所以这里做两件事：
     * 1. `updateBoundsAndScaleByOptions` / `onStartActivity` 的 after 里**再压一次**
     *    `options.setLaunchBounds(我们的记忆)` + `setFreeformScale(记忆缩放)` —— 不依赖系统
     *    记忆通道的分支走向；
     * 2. 给该 task 挂 4 秒的**一次性几何看护**（[onTaskSetBounds]）：期间系统若又把窗口
     *    设成学得的默认矩形（`memoryfreeform_default_rect`），当场改回记忆矩形。
     *    只在「启动后 4 秒内 + 恰好等于默认矩形」这两个条件同时成立时动手，用户自己拖到
     *    任何其它位置都不干预（不会重演之前守护打架导致拖不动的问题）。
     */
    private fun installRecentsFreeformSite(lpparam: XC_LoadPackage.LoadPackageParam) {
        val svc = runCatching {
            XposedHelpers.findClass("com.android.server.wm.MiuiFreeFormManagerService", lpparam.classLoader)
        }.getOrNull()
        if (svc == null) {
            log("MiuiFreeFormManagerService 不存在 —— recents 小窗路径未挂")
            return
        }
        runCatching {
            val ubo = svc.declaredMethods.firstOrNull {
                it.name == "updateBoundsAndScaleByOptions" && it.parameterTypes.size == 2
            }
            if (ubo != null) {
                ubo.isAccessible = true
                XposedBridge.hookMethod(ubo, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { onUpdateBoundsHook(param) }
                    }
                })
                installed.incrementAndGet()
            } else log("updateBoundsAndScaleByOptions 未找到")
        }.onFailure { log("updateBoundsAndScaleByOptions hook failed ${it.message}") }
        runCatching {
            val osa = svc.declaredMethods.firstOrNull {
                it.name == "onStartActivity" && it.parameterTypes.size == 4
            }
            if (osa != null) {
                osa.isAccessible = true
                XposedBridge.hookMethod(osa, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { onMffsStartActivityHook(param) }
                    }
                })
                installed.incrementAndGet()
            } else log("onStartActivity/4 未找到")
        }.onFailure { log("onStartActivity hook failed ${it.message}") }
        runCatching {
            val taskCls = XposedHelpers.findClass("com.android.server.wm.Task", lpparam.classLoader)
            val sb = taskCls.declaredMethods.firstOrNull {
                it.name == "setBounds" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Rect::class.java
            }
            if (sb != null) {
                sb.isAccessible = true
                XposedBridge.hookMethod(sb, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { onTaskSetBoundsHook(param) }
                    }
                })
                installed.incrementAndGet()
            } else log("Task.setBounds(Rect) 未找到")
        }.onFailure { log("Task.setBounds hook failed ${it.message}") }
    }

    private fun onUpdateBoundsHook(param: XC_MethodHook.MethodHookParam) {
        val options = param.args.getOrNull(0) ?: return
        val task = param.args.getOrNull(1) ?: return
        val pkg = pkgOfTask(task) ?: return
        val oB = runCatching { XposedHelpers.callMethod(options, "getLaunchBounds") as? Rect }.getOrNull()
        val oS = runCatching {
            val inj = XposedHelpers.callMethod(options, "getActivityOptionsInjector")
            XposedHelpers.callMethod(inj, "getFreeformScale") as? Float
        }.getOrNull()
        val tB = boundsOf(task)
        val target = targetRect(pkg)
        probe("UBO pkg=$pkg optB=${rectStr(oB)} optS=$oS taskB=${rectStr(tB)} wm=${wmOf(task)} mem=${rectStr(target)}")
        if (target != null) {
            overrideOptions(options, target, memoryScaleOf(pkg))
            armWatch(task, pkg, target)
        }
    }

    private fun onMffsStartActivityHook(param: XC_MethodHook.MethodHookParam) {
        val task = param.args.getOrNull(0) ?: return
        val options = param.args.getOrNull(1)
        val pkg = pkgOfTask(task) ?: return
        val mode = options?.let {
            runCatching { XposedHelpers.callMethod(it, "getLaunchWindowingMode") as? Int }.getOrNull()
        }
        val oB = options?.let {
            runCatching { XposedHelpers.callMethod(it, "getLaunchBounds") as? Rect }.getOrNull()
        }
        probe("OSTART pkg=$pkg mode=$mode optB=${rectStr(oB)} taskB=${rectStr(boundsOf(task))} wm=${wmOf(task)}")
        if (mode != FREEFORM_MODE) return
        val target = targetRect(pkg) ?: return
        if (options != null) overrideOptions(options, target, memoryScaleOf(pkg))
        armWatch(task, pkg, target)
        applyToExistingTask(task, pkg, target)
    }

    /**
     * ★ fix196i：真机探针显示侧边栏开窗到 `onStartActivity` 时，**task 已经是 freeform(5) 且
     * 已落在默认矩形 `162,261`**（系统在更早一步就把它切成了小窗）—— 此时再只改 options
     * 不会生效。所以直接看这个已存在的 freeform task：
     *  - 当前 bounds == 记忆 → 已正确；
     *  - 当前 bounds == 学得默认矩形（刚被系统摆好的新窗）或任务不可见（隐藏态恢复）→ 当场 setBounds(记忆)；
     *  - 可见且不在默认位（用户自己拖过/已开着的窗）→ 不动（fix63 语义）。
     */
    private fun applyToExistingTask(task: Any, pkg: String, target: Rect) {
        if (wmOf(task) != FREEFORM_MODE) return
        val cur = boundsOf(task) ?: return
        if (cur == target) return
        val def = defaultRect()
        if (!((def != null && cur == def) || !isVisibleFreeform(task))) return
        val tid = runCatching { XposedHelpers.getIntField(task, "mTaskId") }.getOrNull()
        probe("TASK-SET tid=$tid pkg=$pkg ${rectStr(cur)} -> ${rectStr(target)}")
        runCatching { XposedHelpers.callMethod(task, "setBounds", Rect(target)) }
        miniHits.incrementAndGet()
    }

    private fun defaultRect(): Rect? {
        val sz = readDisplaySize() ?: return null
        val land = sz[0] > sz[1]
        val d = HookContract.readMemoryRect(
            HookContract.DEFAULT_RECT_PATH, HookContract.defaultKey(land)
        ) ?: return null
        return Rect(d[0], d[1], d[2], d[3])
    }

    private fun overrideOptions(options: Any, target: Rect, scale: Float?) {
        runCatching { XposedHelpers.callMethod(options, "setLaunchBounds", Rect(target)) }
        if (scale != null) runCatching {
            val inj = XposedHelpers.callMethod(options, "getActivityOptionsInjector")
            runCatching { XposedHelpers.callMethod(inj, "setFreeformScale", scale) }
                .onFailure {
                    val f = inj.javaClass.declaredFields.firstOrNull { it.name == "mFreeformScale" }
                    if (f != null) { f.isAccessible = true; f.setFloat(inj, scale) } else throw it
                }
        }
    }

    private fun armWatch(task: Any, pkg: String, target: Rect) {
        val tid = runCatching { XposedHelpers.getIntField(task, "mTaskId") }.getOrNull() ?: return
        launchWatch[tid] = Watch(pkg, Rect(target), System.currentTimeMillis() + 4000L)
        probe("WATCH tid=$tid pkg=$pkg target=${rectStr(target)}")
    }

    /** Task.setBounds after：仅看护「启动后 4 秒内、被设成学得默认矩形」的那一下。 */
    private fun onTaskSetBoundsHook(param: XC_MethodHook.MethodHookParam) {
        val task = param.thisObject ?: return
        if (launchWatch.isEmpty()) return
        val tid = runCatching { XposedHelpers.getIntField(task, "mTaskId") }.getOrNull() ?: return
        val w = launchWatch[tid] ?: return
        val now = System.currentTimeMillis()
        if (now > w.until) { launchWatch.remove(tid); return }
        val b = boundsOf(task) ?: return
        if (b.left == w.target.left && b.top == w.target.top &&
            b.right == w.target.right && b.bottom == w.target.bottom) {
            launchWatch.remove(tid)
            return
        }
        if (wmOf(task) != FREEFORM_MODE) return
        val sz = readDisplaySize() ?: return
        val land = sz[0] > sz[1]
        val def = HookContract.readMemoryRect(HookContract.DEFAULT_RECT_PATH, HookContract.defaultKey(land)) ?: return
        if (b.left == def[0] && b.top == def[1] && b.right == def[2] && b.bottom == def[3]) {
            probe("GUARD-SET tid=$tid pkg=${w.pkg} default=${rectStr(b)} -> ${rectStr(w.target)}")
            launchWatch.remove(tid)
            runCatching { XposedHelpers.callMethod(task, "setBounds", Rect(w.target)) }
        }
    }

    private fun probe(line: String) {
        runCatching {
            synchronized(probeLog) {
                probeLog.addLast(line)
                while (probeLog.size > 24) probeLog.removeFirst()
            }
        }
    }

    private fun rectStr(r: Rect?): String =
        if (r == null) "-" else "${r.left},${r.top},${r.right},${r.bottom}"

    private fun wmOf(task: Any): Int? =
        runCatching { XposedHelpers.callMethod(task, "getWindowingMode") as? Int }.getOrNull()

    /** 记忆位置（收边后；「记住大小」关掉时宽高用学得默认，与 BirthHook 同口径）。 */
    private fun targetRect(pkg: String): Rect? {
        val sz = readDisplaySize() ?: return null
        val land = sz[0] > sz[1]
        val mem = HookContract.readMemoryRect(
            HookContract.WINDOW_MEMORY_PATH, HookContract.memoryKey(pkg, land)
        ) ?: return null
        var w = mem[2] - mem[0]
        var h = mem[3] - mem[1]
        if (!HookContract.rememberSizeEnabled()) {
            val drect = HookContract.readMemoryRect(
                HookContract.DEFAULT_RECT_PATH, HookContract.defaultKey(land)
            )
            if (drect != null && drect[2] - drect[0] >= 200 && drect[3] - drect[1] >= 200) {
                w = drect[2] - drect[0]
                h = drect[3] - drect[1]
            }
        }
        val fs = HookContract.effectiveScale(pkg, land)
        val fit = WindowSizing.clampRect(
            intArrayOf(mem[0], mem[1], mem[0] + w, mem[1] + h),
            sz[0], sz[1], if (land) statusBarHeightSystem() else 0, fs,
            bottomSafe = WindowSizing.GESTURE_BOTTOM_GAP,
            sideSafe = WindowSizing.sideSafeSystemPx()
        ) ?: return null
        return Rect(fit[0], fit[1], fit[2], fit[3])
    }

    private fun memoryScaleOf(pkg: String): Float? {
        if (!HookContract.rememberSizeEnabled()) return null
        val sz = readDisplaySize() ?: return null
        val land = sz[0] > sz[1]
        val s = HookContract.readWindowScale(pkg, land) ?: return null
        return if (s in SCALE_MIN_SANE..SCALE_MAX_SANE) s else null
    }

    private fun parseRect(raw: String, key: String): IntArray? {
        for (l in raw.lineSequence()) {
            val i = l.indexOf('=')
            if (i <= 0 || l.substring(0, i).trim() != key) continue
            val v = l.substring(i + 1).split(",").mapNotNull { it.trim().toIntOrNull() }
            if (v.size == 4 && v[2] > v[0] && v[3] > v[1]) return intArrayOf(v[0], v[1], v[2], v[3])
        }
        return null
    }

    /** 按「类 + 方法名 + 1 个参数」挂 after 钩子（不校验参数类型，抗 ROM 改签名）。 */
    private inline fun hookOne(
        cls: Class<*>,
        method: String,
        crossinline body: (XC_MethodHook.MethodHookParam) -> Unit
    ) {
        var any = false
        var c: Class<*>? = cls
        while (c != null && c.name != "java.lang.Object") {
            for (m in c.declaredMethods) {
                if (m.name != method || m.parameterTypes.size != 1) continue
                any = true
                runCatching { m.isAccessible = true }
                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runCatching { body(param) }
                        }
                    })
                    installed.incrementAndGet()
                }.onFailure { log("$method hook failed ${it.message}") }
            }
            c = c.superclass
        }
        if (!any) log("$method: no 1-arg method")
    }

    // ---------------------------------------------------------------- 取值

    /**
     * 系统记忆通道要返回的矩形：
     *  - 窗口已经在小窗里且可见（mode==5 && visible）→ **当前 bounds**（等于不重摆，fix63 语义）；
     *  - 否则 → 我们记忆里该包当前方向那条（收边后）。
     */
    private fun memoryRect(task: Any): Rect? {
        if (isVisibleFreeform(task)) {
            return boundsOf(task)?.let { Rect(it) }
        }
        return ourRect(task)
    }

    /** 我们记忆里的位置（按当前方向取键，收边口径与 BirthHook 一致）。 */
    private fun ourRect(task: Any): Rect? {
        val pkg = pkgOfTask(task) ?: return null
        return targetRect(pkg)
    }

    /** 我们记忆里的缩放；「记住小窗大小」关掉时返回 null（让系统自己决定）。 */
    private fun memoryScale(task: Any): Float? {
        val pkg = pkgOfTask(task) ?: return null
        return memoryScaleOf(pkg)
    }

    // ---------------------------------------------------------------- 反射

    private fun isVisibleFreeform(task: Any): Boolean {
        val mode = runCatching { XposedHelpers.callMethod(task, "getWindowingMode") as? Int }
            .getOrNull()
        if (mode != FREEFORM_MODE) return false
        return runCatching { XposedHelpers.callMethod(task, "isVisible") as? Boolean }
            .getOrNull() == true
    }

    private fun boundsOf(task: Any): Rect? =
        runCatching { XposedHelpers.callMethod(task, "getBounds") as? Rect }.getOrNull()

    /**
     * 从 Task 取包名。
     *
     * ★ fix196：4.0 上 `MiuiFreeFormActivityStack.<init>` 问 hasMemory 时，Task 往往还在
     * 建栈早期 —— `realActivity` / `intent` 可能都还没赋值。除了原有四道，这里再补
     * `mChildren` 递归（子 Task 的包名）与 `intent.getComponent()`，尽最大可能认出包名，
     * 认不出就返回 null（不认领，交给系统，绝不瞎猜）。
     */
    private fun pkgOfTask(t: Any, depth: Int = 0): String? {
        for (f in listOf("realActivity", "origActivity")) {
            val c = runCatching { XposedHelpers.getObjectField(t, f) }.getOrNull()
            val p = runCatching { XposedHelpers.callMethod(c, "getPackageName") as? String }
                .getOrNull()
            if (!p.isNullOrEmpty()) return p
        }
        for (f in listOf("mTopActivity", "topActivity")) {
            val c = runCatching { XposedHelpers.getObjectField(t, f) }.getOrNull()
            val p = runCatching { XposedHelpers.callMethod(c, "getPackageName") as? String }
                .getOrNull()
            if (!p.isNullOrEmpty()) return p
        }
        val i = runCatching { XposedHelpers.getObjectField(t, "intent") }.getOrNull()
        val comp = runCatching { XposedHelpers.callMethod(i, "getComponent") }.getOrNull()
        val pc = runCatching { XposedHelpers.callMethod(comp, "getPackageName") as? String }
            .getOrNull()
        if (!pc.isNullOrEmpty()) return pc
        val pi = runCatching { XposedHelpers.callMethod(i, "getPackage") as? String }.getOrNull()
        if (!pi.isNullOrEmpty()) return pi
        val pn = runCatching { XposedHelpers.callMethod(t, "getPackageName") as? String }
            .getOrNull()
        if (!pn.isNullOrEmpty()) return pn
        if (depth < 2) {
            val kids = runCatching { XposedHelpers.getObjectField(t, "mChildren") }.getOrNull()
            val n = runCatching { XposedHelpers.callMethod(kids, "size") as? Int }.getOrNull() ?: 0
            for (i2 in 0 until n.coerceAtMost(8)) {
                val kid = runCatching { XposedHelpers.callMethod(kids, "get", i2) }.getOrNull()
                pkgOfTask(kid ?: continue, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun readDisplaySize(): IntArray? {
        val at = runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: return null
        val ctx = runCatching { XposedHelpers.callMethod(at, "getSystemContext") }
            .getOrNull() as? android.content.Context ?: return null
        val dm = ctx.resources?.displayMetrics ?: return null
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return null
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }

    private fun statusBarHeightSystem(): Int = runCatching {
        val r = android.content.res.Resources.getSystem()
        val id = r.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) r.getDimensionPixelSize(id).coerceIn(0, 200) else 0
    }.getOrDefault(0)

    // ---------------------------------------------------------------- 版本识别

    /** HyperOS 4 = Android 17（SDK 37）或 `ro.mi.os.version.name` 以 OS4/OS5 开头。 */
    private fun detectOs4(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 37) return true
        val n = osName()
        return n.startsWith("OS4", ignoreCase = true) || n.startsWith("OS5", ignoreCase = true)
    }

    private fun osName(): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java).invoke(null, "ro.mi.os.version.name") as? String
    }.getOrNull().orEmpty()

    // ---------------------------------------------------------------- 自检

    private fun startFlusher() {
        Thread({
            while (true) {
                runCatching { Thread.sleep(2_000L) }.getOrNull() ?: return@Thread
                runCatching { writeState() }
            }
        }, "memoryfreeform-os4-flush").apply { isDaemon = true }.start()
    }

    private fun writeState() {
        runCatching {
            val sb = StringBuilder()
            sb.append("profile=$profile installed=${installed.get()}\n")
            sb.append("calls=${calls.get()} posHits=${hitsPos.get()} scaleHits=${hitsScale.get()}\n")
            sb.append("mini calls=${miniCalls.get()} hits=${miniHits.get()}\n")
            sb.append("lastPos=$lastPos\n")
            sb.append("last=$lastHit\n")
            synchronized(probeLog) {
                if (probeLog.isNotEmpty()) {
                    sb.append("--- recent ---\n")
                    for (l in probeLog) sb.append(l).append("\n")
                }
            }
            val f = File(HookContract.OS4_STATE_PATH)
            val tmp = File(HookContract.OS4_STATE_PATH + ".tmp")
            tmp.writeText(sb.toString())
            runCatching { tmp.setReadable(true, false) }
            tmp.renameTo(f)
        }
    }

    private fun log(msg: String) {
        XposedBridge.log("$TAG $msg")
    }
}
