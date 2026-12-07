package com.fseven.padmouse

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 运行在 Shizuku UserService 进程（shell uid）内的注入实现。
 *
 * 通过反射获取隐藏的 InputManager#getInstance() 与 injectInputEvent(InputEvent, int)，
 * 以 shell 权限直接向系统注入触摸/滚轮事件。sendKey 与 shellExec 走 sh 命令。
 */
class PadMouseUserService : IPadMouse.Stub() {

    private val inputManager: Any? by lazy { resolveInputManager() }
    private val injectMethod: Method? by lazy { resolveInjectMethod() }

    /** 手柄读取器：捕获线程、热插拔重扫全部在 UserService 进程内。 */
    private val gamepadLock = Any()
    private var gamepadReader: GamepadReader? = null

    /** 保留监听器，独占开关变化时用新配置重建读取器。 */
    private var gamepadListener: IGamepadListener? = null

    /** App（经 Binder）注册的原始监听器；本地映射运行期间让位给进程内 listener。 */
    private var appGamepadListener: IGamepadListener? = null

    /** App 提供的加载路径，供 GamepadReader 显式 System.load 原生 ioctl 库。 */
    private var libPaths: NativeLibPaths? = null

    /** 用户设置：独占手柄（默认开启）。 */
    private var exclusiveMode = true

    /** 当前模式：true = 鼠标模式（独占 + 映射），false = 游戏模式（交还系统）。 */
    private var mouseMode = true

    /** 触摸手势状态，保证 MOVE/UP 复用 DOWN 的 downTime。 */
    private val gestureLock = Any()
    private var pointerDown = false
    private var downTime = 0L
    private var lastX = 0f
    private var lastY = 0f

    /** 鼠标键手势状态（M5）：保证 MOVE/UP 复用 DOWN 的 downTime 与 buttonState。 */
    private val mouseLock = Any()
    private var mouseDown = false
    private var mouseDownTime = 0L
    private var mouseButtonState = 0

    /** M12：UHID 虚拟鼠标；fd、上报与销毁全部在 shell 进程内。 */
    private val uhidLock = Any()
    /** 主屏设备（uniq 空、BUS_VIRTUAL）与副屏设备（uniq=副屏 id、BUS_USB）同时存在。 */
    private var primaryMouse: UhidMouse? = null
    private var secondaryMouse: UhidMouse? = null
    /** 0 = 主屏设备在发事件；1 = 副屏设备。 */
    private var activeIndex = 0

    /** 串行化 LT+RT 切屏（含补建设备时的 dumpsys 探测），避免与映射线程并发改设备状态。 */
    private val cursorDisplayLock = Any()

    /**
     * 最近一次 LT+RT 切屏结果，供 App 轮询消费后弹 Toast。
     * 格式 "<result>|<uptimeMillis>|<detail>"；UserService 在 shell 进程内没有 UI。
     */
    private val displaySwitchEventLock = Any()
    private var displaySwitchEvent: String? = null

    /**
     * App 注册的切屏回调：UserService 在 shell 进程内没有 UI，
     * 用 Messenger 主动唤醒 App（Binder 回调可唤醒被冻结的后台进程）后由 App 弹提示。
     * App 重启后重新 register 覆盖旧值；send 失败（进程已死）时自动清空。
     */
    private val displaySwitchCallbackLock = Any()
    private var displaySwitchCallback: Messenger? = null

    /** M13：手柄 FF_RUMBLE 下发状态；到时自动 stop + destroy。 */
    private val rumbleLock = Any()
    private var lastRumbleAt = 0L
    private var activeEffectId = -1
    private var rumbleError: String? = null
    private val rumbleExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gamepad-rumble").apply { isDaemon = true }
    }

    // ---------------------------------------------------------------- 后台化地基：心跳探针（临时验证用）
    // 目的：验证 daemon UserService 进程在 App 进程死亡后是否仍存活。
    // 探针只在 UserService 进程内跑（HandlerThread + logcat），与映射逻辑无关。
    private val probeLock = Any()
    private var probeThread: HandlerThread? = null
    private var probeHandler: Handler? = null
    private var probeTick: Runnable? = null
    private var probeBeats = 0
    private var probeStartAt = 0L
    private var probeLastBeatAt = 0L

    /** 启动心跳：幂等，重复调用不会叠加线程。 */
    override fun startProbe() {
        synchronized(probeLock) {
            if (probeThread != null) return
            probeBeats = 0
            probeStartAt = SystemClock.uptimeMillis()
            probeLastBeatAt = probeStartAt
            val thread = HandlerThread("PadMouseProbe").apply { start() }
            val handler = Handler(thread.looper)
            val tick = object : Runnable {
                override fun run() {
                    beat()
                    handler.postDelayed(this, PROBE_INTERVAL_MS)
                }
            }
            probeThread = thread
            probeHandler = handler
            probeTick = tick
            // 立刻先打一拍，验证时无需等满 5 秒。
            handler.post(tick)
            Log.i(PROBE_TAG, "probe started pid=${Process.myPid()}")
        }
    }

    /** 停止心跳并释放线程。 */
    override fun stopProbe() {
        val (thread, handler, tick) = synchronized(probeLock) {
            val t = probeThread
            val h = probeHandler
            val k = probeTick
            probeThread = null
            probeHandler = null
            probeTick = null
            Triple(t, h, k)
        }
        tick?.let { handler?.removeCallbacks(it) }
        thread?.quitSafely()
        Log.i(PROBE_TAG, "probe stopped pid=${Process.myPid()} beats=$probeBeats")
    }

    /** 当前探针状态：pid/存活时长/心跳次数/最后一次心跳的 uptimeMillis。 */
    override fun readProbe(): String = synchronized(probeLock) {
        val now = SystemClock.uptimeMillis()
        val upMs = if (probeStartAt == 0L) 0L else now - probeStartAt
        "pid=${Process.myPid()} upMs=$upMs beats=$probeBeats lastBeatAt=$probeLastBeatAt"
    }

    private fun beat() {
        synchronized(probeLock) {
            probeBeats += 1
            probeLastBeatAt = SystemClock.uptimeMillis()
            val upSeconds = (probeLastBeatAt - probeStartAt) / 1000
            Log.i(
                PROBE_TAG,
                "beat=$probeBeats pid=${Process.myPid()} up=${upSeconds}s"
            )
        }
    }

    // ---------------------------------------------------------------- 进程内本地映射（Mapper 下沉）
    // 读手柄 → 映射 → 注入全部在 UserService 进程内闭环：
    // - 本地 IGamepadListener 直接喂 Mapper#onKey/onAxis；
    // - 本地 Injector 直接调用本类的注入方法（UHID / 触摸 / systemAction），不走 Binder。
    private val localMappingLock = Any()
    private var localMappingThread: HandlerThread? = null
    private var localMappingHandler: Handler? = null
    @Volatile
    private var localMapper: Mapper? = null
    private var localPreviousListener: IGamepadListener? = null
    @Volatile
    private var localMappingRunning = false
    private var localScreenW = 0
    private var localScreenH = 0
    private var localConfigRaw: String? = null

    /** 模式切换热键：App 通过配置串 modeToggle 下发；缺失时 BTN_THUMBL 单键兜底。 */
    @Volatile
    private var modeToggleBinding: ActionBinding = ActionBinding(DefaultBindings.BTN_THUMBL)
    /** 模式切换长按计时（在 localMappingHandler 上执行，与 Mapper 同线程）。 */
    private val modeToggleRunnable = Runnable { toggleMouseModeLocal() }
    /** 最近一次 createUhidMouse 传入的副屏 uniq；离开游戏模式时按此重建。 */
    private var lastUhidUniq = ""

    /** 直接调用本类注入方法的 Mapper 注入器；全部在当前进程内完成。 */
    private inner class LocalInjector : Mapper.Injector {
        override fun tap(x: Float, y: Float) = this@PadMouseUserService.tap(x, y)
        override fun rightClick(x: Float, y: Float) = this@PadMouseUserService.rightClick(x, y)
        override fun middleClick(x: Float, y: Float) = this@PadMouseUserService.middleClick(x, y)
        override fun touchDown(x: Float, y: Float) = down(x, y)
        override fun touchMove(x: Float, y: Float) = move(x, y)
        override fun touchUp(x: Float, y: Float) = up(x, y)
        override fun mouseDown(x: Float, y: Float, button: Int) =
            this@PadMouseUserService.mouseDown(x, y, button)
        override fun mouseUp(x: Float, y: Float, button: Int) =
            this@PadMouseUserService.mouseUp(x, y, button)
        override fun mouseMove(x: Float, y: Float, buttonState: Int) =
            this@PadMouseUserService.mouseMove(x, y, buttonState)
        override fun scroll(x: Float, y: Float, h: Float, v: Float) =
            this@PadMouseUserService.scroll(x, y, h, v)

        override fun systemAction(action: SystemAction) {
            runCatching { SystemActions { cmd -> shellExec(cmd) }.run(action) }
                .onFailure { Log.w(LOCAL_TAG, "系统动作 $action 失败", it) }
        }

        override fun uhidMove(dx: Int, dy: Int) = uhidMouseMove(dx, dy)
        override fun uhidButton(mask: Int) = uhidMouseButton(mask)
        override fun uhidWheel(delta: Int) = uhidMouseWheel(delta)
    }

    /** 进程内 Mapper 回调：LT+RT 组合键 → 主/副屏切换，不走 Binder。 */
    private inner class LocalMapperListener : Mapper.Listener {
        override fun onTriggerChord() = toggleCursorDisplayLocal()
    }

    /** 进程内手柄监听：按键喂 Mapper#onKey，轴事件喂 Mapper#onAxis。 */
    private inner class LocalGamepadListener : IGamepadListener.Stub() {
        override fun onEvent(type: Int, code: Int, value: Int) {
            if (type != EV_KEY) return
            // 模式切换热键优先消费：游戏模式下映射已停，仍要靠它切回鼠标模式。
            if (handleModeToggleKey(code, value)) return
            localMapper?.onKey(code, value)
        }

        override fun onAxis(code: Int, normalized: Float) {
            localMapper?.onAxis(code, normalized)
        }

        override fun onDeviceInfo(summary: String) {
            Log.i(LOCAL_TAG, "手柄设备: $summary")
        }
    }

    /**
     * 启动进程内映射：幂等，先停旧实例再按新配置重建。
     * screenW/H <= 0 时用 shell 权限从 DisplayManager（dumpsys display）读取主屏尺寸。
     */
    override fun startLocalMapping(config: String?, screenW: Int, screenH: Int) {
        synchronized(localMappingLock) {
            stopLocalMappingLocked()

            val (width, height) = if (screenW > 0 && screenH > 0) {
                screenW to screenH
            } else {
                primaryDisplaySize()
            }
            val parsed = decodeMapperConfig(config)
            val thread = HandlerThread("local-mapper").apply { start() }
            val handler = Handler(thread.looper)
            val mapper = Mapper(LocalInjector(), parsed, LocalMapperListener(), handler)
            val listener = LocalGamepadListener()

            localMappingThread = thread
            localMappingHandler = handler
            localMapper = mapper
            localMappingRunning = true
            localScreenW = width
            localScreenH = height
            localConfigRaw = config

            Log.i(
                LOCAL_TAG,
                "本地映射启动: screenW=$width screenH=$height uid=${Process.myUid()} pid=${Process.myPid()} " +
                    "configLen=${config?.length ?: 0}"
            )
            mapper.start(width, height)

            // 读取器换成本地 listener：事件不再经 Binder 回 App。
            synchronized(gamepadLock) {
                localPreviousListener = gamepadListener
                gamepadListener = listener
                gamepadReader?.stop()
                gamepadReader = GamepadReader(listener, exclusiveMode, mouseMode, libPaths)
                    .also { it.start() }
            }
            Log.i(
                LOCAL_TAG,
                "本地映射就绪: isLocalMappingRunning=${mapper.isRunning} " +
                    "screenW=$width screenH=$height exclusive=$exclusiveMode mouseMode=$mouseMode"
            )
        }
    }

    override fun stopLocalMapping() {
        synchronized(localMappingLock) { stopLocalMappingLocked() }
    }

    /** 停止本地映射并把读取器 listener 切回 App 注册的 AIDL listener。 */
    private fun stopLocalMappingLocked() {
        val mapper = localMapper
        val handler = localMappingHandler
        val thread = localMappingThread
        val wasRunning = localMappingRunning

        // 映射停止后不再响应长按计时，避免回调落在已退出的线程上。
        localMappingHandler?.removeCallbacks(modeToggleRunnable)

        localMapper = null
        localMappingHandler = null
        localMappingThread = null
        localMappingRunning = false

        if (mapper != null) {
            if (handler != null) {
                // 在映射线程上停，保证 releaseAll 与 tick 不并发；quitSafely 会先处理该消息。
                handler.post { mapper.stop() }
            } else {
                mapper.stop()
            }
        }
        thread?.quitSafely()

        synchronized(gamepadLock) {
            val fallback = localPreviousListener ?: appGamepadListener
            localPreviousListener = null
            gamepadListener = fallback
            gamepadReader?.stop()
            gamepadReader = if (fallback != null) {
                GamepadReader(fallback, exclusiveMode, mouseMode, libPaths).also { it.start() }
            } else {
                null
            }
        }

        localScreenW = 0
        localScreenH = 0
        localConfigRaw = null
        if (wasRunning) Log.i(LOCAL_TAG, "本地映射停止 pid=${Process.myPid()}")
    }

    override fun updateLocalMappingConfig(config: String?) {
        synchronized(localMappingLock) {
            localConfigRaw = config
            val parsed = decodeMapperConfig(config)
            val handler = localMappingHandler
            val target = localMapper
            if (handler != null) {
                handler.post { target?.updateConfig(parsed) }
            } else {
                target?.updateConfig(parsed)
            }
            Log.i(LOCAL_TAG, "本地映射配置更新 configLen=${config?.length ?: 0}")
        }
    }

    override fun isLocalMappingRunning(): Boolean = synchronized(localMappingLock) {
        localMappingRunning && localMapper?.isRunning == true
    }

    override fun localMappingStatus(): String = synchronized(localMappingLock) {
        "running=$localMappingRunning mapperRunning=${localMapper?.isRunning == true} " +
            "screen=${localScreenW}x$localScreenH threadAlive=${localMappingThread?.isAlive == true} " +
            "pid=${Process.myPid()} configLen=${localConfigRaw?.length ?: 0}"
    }

    /** 调试自启：仅当标记文件存在时，用默认配置 + 主屏尺寸启动本地映射。 */
    private fun debugAutoStartLocalMapping() {
        val flag = File(DEBUG_LOCAL_MAPPING_FLAG)
        if (!flag.exists()) return
        val (width, height) = primaryDisplaySize()
        val config = encodeMapperConfig(MapperConfig())
        Log.i(
            LOCAL_TAG,
            "检测到调试开关 $DEBUG_LOCAL_MAPPING_FLAG，自动启动本地映射 screenW=$width screenH=$height"
        )
        startLocalMapping(config, width, height)
        Log.i(LOCAL_TAG, "调试自启结果: ${localMappingStatus()}")
    }

    /** 主屏尺寸：优先解析 dumpsys display 的 displayId 0 行，回退 wm size。 */
    private fun primaryDisplaySize(): Pair<Int, Int> = runCatching {
        val dump = shellExec("dumpsys display")
        val line = dump.lineSequence()
            .firstOrNull { it.contains("DisplayInfo{") && it.contains("displayId 0") }
        val match = line?.let { Regex("real\\s+(\\d+)\\s*x\\s*(\\d+)").find(it) }
        if (match != null) {
            val w = match.groupValues[1].toInt()
            val h = match.groupValues[2].toInt()
            if (w > 0 && h > 0) return@runCatching w to h
        }
        val wm = shellExec("wm size")
        val fallback = Regex("(\\d+)x(\\d+)").findAll(wm).lastOrNull()
        if (fallback != null) {
            val w = fallback.groupValues[1].toInt()
            val h = fallback.groupValues[2].toInt()
            if (w > 0 && h > 0) return@runCatching w to h
        }
        0 to 0
    }.getOrDefault(0 to 0)

    // ---------------------------------------------------------------- 配置编解码（k=v;...）

    /** 编码 MapperConfig 全部字段；绑定用逗号分隔，值内不含 ; 与 =。 */
    private fun encodeMapperConfig(config: MapperConfig): String {
        val parts = ArrayList<String>()
        fun put(key: String, value: Any) {
            parts.add("$key=$value")
        }
        put("deadzone", config.deadzone)
        put("speedPxPerSec", config.speedPxPerSec)
        put("exponent", config.exponent)
        put("longPressMs", config.longPressMs)
        put("triggerThreshold", config.triggerThreshold)
        put("scrollNotchesPerSecond", config.scrollNotchesPerSecond)
        put("moveAxisX", config.moveAxisX)
        put("moveAxisY", config.moveAxisY)
        put("scrollAxisX", config.scrollAxisX)
        put("scrollAxisY", config.scrollAxisY)
        put("systemDebounceMs", config.systemDebounceMs)
        put("chordGraceMs", config.chordGraceMs)
        put(
            "buttonBindings",
            config.buttonBindings.entries.joinToString(",") { "${it.key}:${it.value.name}" }
        )
        put(
            "axisBindings",
            config.axisBindings.entries.joinToString(",") { "${it.key}:${it.value.name}" }
        )
        put(
            "systemBindings",
            config.systemBindings.entries.joinToString(",") {
                "${it.key.name}:${it.value.code}:${it.value.direction}:${it.value.chordCode}"
            }
        )
        return parts.joinToString(";")
    }

    /** 解码配置串；缺失字段沿用默认值，未知 key 跳过，非法值忽略。 */
    private fun decodeMapperConfig(raw: String?): MapperConfig {
        var config = MapperConfig()
        if (raw.isNullOrBlank()) return config
        for (part in raw.split(';')) {
            if (part.isBlank()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            config = when (key) {
                "deadzone" -> value.toFloatOrNull()?.let { config.copy(deadzone = it) } ?: config
                "speedPxPerSec" -> value.toFloatOrNull()?.let { config.copy(speedPxPerSec = it) } ?: config
                "exponent" -> value.toFloatOrNull()?.let { config.copy(exponent = it) } ?: config
                "longPressMs" -> value.toLongOrNull()?.let { config.copy(longPressMs = it) } ?: config
                "triggerThreshold" ->
                    value.toFloatOrNull()?.let { config.copy(triggerThreshold = it) } ?: config
                "scrollNotchesPerSecond" ->
                    value.toFloatOrNull()?.let { config.copy(scrollNotchesPerSecond = it) } ?: config
                "moveAxisX" -> value.toIntOrNull()?.let { config.copy(moveAxisX = it) } ?: config
                "moveAxisY" -> value.toIntOrNull()?.let { config.copy(moveAxisY = it) } ?: config
                "scrollAxisX" -> value.toIntOrNull()?.let { config.copy(scrollAxisX = it) } ?: config
                "scrollAxisY" -> value.toIntOrNull()?.let { config.copy(scrollAxisY = it) } ?: config
                "systemDebounceMs" ->
                    value.toLongOrNull()?.let { config.copy(systemDebounceMs = it) } ?: config
                "chordGraceMs" -> value.toLongOrNull()?.let { config.copy(chordGraceMs = it) } ?: config
                "buttonBindings" -> config.copy(buttonBindings = decodeButtonBindings(value))
                "axisBindings" -> config.copy(axisBindings = decodeAxisBindings(value))
                "systemBindings" -> config.copy(systemBindings = decodeSystemBindings(value))
                "modeToggle" -> {
                    parseModeToggleBinding(value)?.let { modeToggleBinding = it }
                    config
                }
                else -> config
            }
        }
        return config
    }

    private fun decodeButtonBindings(value: String): Map<Int, MouseAction> {
        val result = LinkedHashMap<Int, MouseAction>()
        for (item in value.split(',')) {
            val idx = item.indexOf(':')
            if (idx <= 0) continue
            val code = item.substring(0, idx).toIntOrNull() ?: continue
            val action = runCatching { MouseAction.valueOf(item.substring(idx + 1)) }.getOrNull()
                ?: continue
            result[code] = action
        }
        return result
    }

    private fun decodeAxisBindings(value: String): Map<Int, MouseAction> {
        val result = LinkedHashMap<Int, MouseAction>()
        for (item in value.split(',')) {
            val idx = item.indexOf(':')
            if (idx <= 0) continue
            val code = item.substring(0, idx).toIntOrNull() ?: continue
            val action = runCatching { MouseAction.valueOf(item.substring(idx + 1)) }.getOrNull()
                ?: continue
            result[code] = action
        }
        return result
    }

    /** 解析 modeToggle=<code>:<direction>:<chordCode>；格式不对时返回 null。 */
    private fun parseModeToggleBinding(value: String): ActionBinding? {
        val pieces = value.split(':')
        if (pieces.size != 3) return null
        val code = pieces[0].toIntOrNull() ?: return null
        val direction = pieces[1].toIntOrNull() ?: return null
        val chordCode = pieces[2].toIntOrNull() ?: 0
        return ActionBinding(code, direction, chordCode)
    }

    private fun decodeSystemBindings(value: String): Map<SystemAction, ActionBinding> {
        val result = LinkedHashMap<SystemAction, ActionBinding>()
        for (item in value.split(',')) {
            val pieces = item.split(':')
            if (pieces.size != 4) continue
            val action = runCatching { SystemAction.valueOf(pieces[0]) }.getOrNull() ?: continue
            val code = pieces[1].toIntOrNull() ?: continue
            val direction = pieces[2].toIntOrNull() ?: continue
            val chordCode = pieces[3].toIntOrNull() ?: 0
            result[action] = ActionBinding(code, direction, chordCode)
        }
        return result
    }

    override fun tap(x: Float, y: Float) {
        try {
            down(x, y)
            up(x, y)
        } catch (t: Throwable) {
            // 兜底：反射注入不可用时退回 shell 的 input 命令（同 uid 能力）。
            val result = shellExec("input tap ${x.toInt()} ${y.toInt()}")
            if (result.isBlank() || result.startsWith("ERROR")) throw t
        }
    }

    override fun down(x: Float, y: Float) {
        synchronized(gestureLock) {
            val now = SystemClock.uptimeMillis()
            pointerDown = true
            downTime = now
            lastX = x
            lastY = y
            injectTouch(MotionEvent.ACTION_DOWN, now, x, y)
        }
    }

    override fun move(x: Float, y: Float) {
        synchronized(gestureLock) {
            val now = SystemClock.uptimeMillis()
            if (!pointerDown) {
                // 没有 DOWN 的孤立 MOVE：用当前时间作为 downTime 尽力注入。
                downTime = now
                lastX = x
                lastY = y
            }
            injectTouch(MotionEvent.ACTION_MOVE, now, x, y)
        }
    }

    override fun up(x: Float, y: Float) {
        synchronized(gestureLock) {
            val now = SystemClock.uptimeMillis()
            if (!pointerDown) downTime = now
            pointerDown = false
            lastX = x
            lastY = y
            injectTouch(MotionEvent.ACTION_UP, now, x, y)
        }
    }

    override fun scroll(x: Float, y: Float, h: Float, v: Float) {
        val now = SystemClock.uptimeMillis()
        // MotionEvent#setAxisValue 为隐藏 API，这里走公开的 PointerCoords#setAxisValue。
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
                setAxisValue(MotionEvent.AXIS_HSCROLL, h)
                setAxisValue(MotionEvent.AXIS_VSCROLL, v)
            }
        )
        val event = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL,
            1, properties, coords,
            0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0
        )
        try {
            inject(event)
        } finally {
            event.recycle()
        }
    }

    override fun rightClick(x: Float, y: Float) {
        clickMouse(x, y, MotionEvent.BUTTON_SECONDARY)
    }

    override fun middleClick(x: Float, y: Float) {
        clickMouse(x, y, MotionEvent.BUTTON_TERTIARY)
    }

    override fun mouseDown(x: Float, y: Float, button: Int) {
        synchronized(mouseLock) {
            val now = SystemClock.uptimeMillis()
            val first = !mouseDown
            if (first) {
                mouseDown = true
                mouseDownTime = now
            }
            mouseButtonState = mouseButtonState or button
            injectMouse(
                if (first) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE,
                mouseDownTime, now, x, y, mouseButtonState
            )
        }
    }

    override fun mouseUp(x: Float, y: Float, button: Int) {
        synchronized(mouseLock) {
            val now = SystemClock.uptimeMillis()
            if (!mouseDown) mouseDownTime = now
            mouseButtonState = mouseButtonState and button.inv()
            // UP 事件携带释放后的 buttonState（通常为 0）。
            injectMouse(MotionEvent.ACTION_UP, mouseDownTime, now, x, y, mouseButtonState)
            mouseDown = false
            mouseButtonState = 0
        }
    }

    override fun mouseMove(x: Float, y: Float, buttonState: Int) {
        synchronized(mouseLock) {
            val now = SystemClock.uptimeMillis()
            val down = mouseDown || buttonState != 0
            if (down && !mouseDown) {
                mouseDown = true
                mouseDownTime = now
            }
            if (down) mouseButtonState = buttonState
            injectMouse(
                if (down) MotionEvent.ACTION_MOVE else MotionEvent.ACTION_HOVER_MOVE,
                if (down) mouseDownTime else now,
                now, x, y, buttonState
            )
        }
    }

    override fun sendKey(keyCode: Int) {
        val result = shellExec("input keyevent $keyCode")
        if (result.startsWith("ERROR")) throw IllegalStateException(result)
    }

    override fun setNativeLibPaths(nativeLibraryDir: String?, codeCacheDir: String?, apkPath: String?) {
        synchronized(gamepadLock) {
            libPaths = NativeLibPaths(nativeLibraryDir, codeCacheDir, apkPath)
        }
    }

    override fun startGamepadCapture(listener: IGamepadListener?) {
        val target = listener ?: return
        synchronized(gamepadLock) {
            appGamepadListener = target
            // 本地映射运行期间读取器归进程内 listener 所有；App 监听器仅记录，切回时恢复。
            if (localMappingRunning) {
                Log.i(LOCAL_TAG, "本地映射运行中，保留进程内 listener（App listener 已记录）")
                return
            }
            gamepadReader?.stop()
            gamepadListener = target
            gamepadReader = GamepadReader(target, exclusiveMode, mouseMode, libPaths)
                .also { it.start() }
        }
    }

    override fun stopGamepadCapture() {
        // 若本地映射由调试开关自启，停止捕获时一并停掉映射，避免残留线程。
        synchronized(gamepadLock) { appGamepadListener = null }
        stopLocalMapping()
        synchronized(gamepadLock) {
            gamepadReader?.stop()
            gamepadReader = null
            gamepadListener = null
            // 停止后回到鼠标模式，下次启动不会残留「游戏模式」。
            mouseMode = true
        }
        // 捕获停止通常意味着服务收尾：一并销毁虚拟鼠标，避免系统里残留设备。
        destroyUhidMouse()
    }

    /**
     * 设置独占开关：读取器必须重建（先 ungrab 关闭旧 fd，再按新配置重开）。
     * 运行中的映射不受影响，只有抓取行为变化。
     */
    override fun setExclusiveMode(enabled: Boolean) {
        synchronized(gamepadLock) {
            if (exclusiveMode == enabled) return
            exclusiveMode = enabled
            val target = gamepadListener ?: return
            gamepadReader?.stop()
            gamepadReader = GamepadReader(target, exclusiveMode, mouseMode, libPaths)
                .also { it.start() }
        }
    }

    override fun isExclusiveActive(): Boolean {
        val reader = synchronized(gamepadLock) { gamepadReader } ?: return false
        return reader.isExclusiveActive()
    }

    override fun getExclusiveError(): String {
        val reader = synchronized(gamepadLock) { gamepadReader } ?: return ""
        return reader.exclusiveError() ?: ""
    }

    /** 鼠标模式 / 游戏模式切换：只释放或恢复 EVIOCGRAB，fd 始终保持打开。 */
    override fun setMouseMode(mouseMode: Boolean) {
        synchronized(gamepadLock) {
            this.mouseMode = mouseMode
            gamepadReader?.setMouseMode(mouseMode)
        }
        // 游戏模式不允许 UHID 继续占用设备；切回鼠标模式后由 App 重新 create。
        if (!mouseMode) destroyUhidMouse()
    }

    override fun isGameMode(): Boolean = synchronized(gamepadLock) { !mouseMode }

    // ---------------------------------------------------------------- 本地模式切换（热键下沉）

    /**
     * 模式切换热键：命中绑定且按下时开始 800ms 长按计时，松开取消（短按不动作）。
     * 返回 true 表示事件已被消费，不再喂给 Mapper，避免同时触发按键动作。
     */
    private fun handleModeToggleKey(code: Int, value: Int): Boolean {
        val binding = modeToggleBinding
        if (!binding.matchesKey(code)) return false
        val handler = localMappingHandler ?: return false
        when (value) {
            1 -> {
                handler.removeCallbacks(modeToggleRunnable)
                handler.postDelayed(modeToggleRunnable, SettingsRepository.MODE_TOGGLE_LONG_PRESS_MS)
            }

            0 -> handler.removeCallbacks(modeToggleRunnable)
        }
        return true
    }

    private fun toggleMouseModeLocal() {
        val gameMode = synchronized(gamepadLock) { !mouseMode }
        if (gameMode) leaveGameModeLocal() else enterGameModeLocal()
    }

    /** 鼠标 → 游戏：停映射、只 ungrab（fd 保留）、销毁虚拟鼠标，手柄立刻还给游戏。 */
    private fun enterGameModeLocal() {
        if (synchronized(gamepadLock) { !mouseMode }) return
        val mapper = localMapper ?: return
        mapper.stop()
        setMouseMode(false)
        destroyUhidMouse()
        Log.i(LOCAL_TAG, "进入游戏模式 pid=${Process.myPid()}")
        rumble(MODE_TOGGLE_RUMBLE_MS, MODE_TOGGLE_RUMBLE_STRENGTH)
    }

    /** 游戏 → 鼠标：按最近的 uniq 重建 UHID，重新抓取并恢复映射。 */
    private fun leaveGameModeLocal() {
        if (synchronized(gamepadLock) { mouseMode }) return
        val mapper = localMapper ?: return
        val uhidStatus = createUhidMouse(lastUhidUniq)
        val uhidOk = uhidStatus.startsWith("active=true")
        if (!uhidOk) Log.w(LOCAL_TAG, "离开游戏模式重建 UHID 失败: $uhidStatus")
        setMouseMode(true)
        val (width, height) = if (localScreenW > 0 && localScreenH > 0) {
            localScreenW to localScreenH
        } else {
            primaryDisplaySize()
        }
        localScreenW = width
        localScreenH = height
        mapper.start(width.coerceAtLeast(1), height.coerceAtLeast(1))
        Log.i(LOCAL_TAG, "离开游戏模式 pid=${Process.myPid()} uhid=$uhidOk")
        rumble(MODE_TOGGLE_RUMBLE_MS, MODE_TOGGLE_RUMBLE_STRENGTH)
    }

    // ---------------------------------------------------------------- M12 UHID 虚拟鼠标

    override fun createUhidMouse(uniq: String): String = synchronized(uhidLock) {
        lastUhidUniq = uniq
        destroyLocked()
        // 主屏设备必须用主屏自己的 uniqueId，不能用空串：
        // 空 uniq 在系统里表示「未指定」，会关联到最近的活动显示（往往是副屏），
        // 导致切回主屏时光标仍留在副屏。
        val primaryUniq = primaryDisplayUniqueId()
        val primary = UhidMouse()
        val primaryStatus = primary.create(primaryUniq, secondary = false)
        primaryMouse = if (primaryStatus.startsWith("active=true")) primary else null
        if (primaryMouse == null) runCatching { primary.destroy() }

        // 副屏设备：uniq 非空时才创建。两个设备同时存在，切换只改活跃指针。
        if (uniq.isNotEmpty()) {
            val secondary = UhidMouse()
            val secStatus = secondary.create(uniq, secondary = true)
            secondaryMouse = if (secStatus.startsWith("active=true")) secondary else null
            if (secondaryMouse == null) runCatching { secondary.destroy() }
        } else {
            secondaryMouse = null
        }
        activeIndex = 0
        Log.i(
            "PadMouseUser",
            "UHID 双设备：primary=${primaryMouse != null}($primaryUniq) secondary=${secondaryMouse != null}($uniq)"
        )
        primaryMouse?.status() ?: "ERROR: 主屏设备创建失败"
    }

    /** 主屏（displayId 0）的 uniqueId；空串表示取不到。 */
    private fun primaryDisplayUniqueId(): String = runCatching {
        displayInfoPairs().firstOrNull { it.first == 0 }?.second.orEmpty()
    }.getOrDefault("")

    /** 一条 DisplayInfo 的关键字段。 */
    private data class DisplayRecord(val id: Int, val uniqueId: String, val type: String)

    /**
     * 解析 dumpsys display，取出所有 DisplayInfo（displayId / uniqueId / type）。
     *
     * 必须按行解析：每条 DisplayInfo{...} 是完整的一行（2000+ 字符），
     * 里面同时含 displayId、uniqueId 和 type。跨行正则会因中间夹着
     * mBaseDisplayInfo / mOverrideDisplayInfo 两份完整输出而永远匹配不到。
     */
    private fun displayRecords(): List<DisplayRecord> = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys display 2>/dev/null"))
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor()
        val idRe = Regex("displayId\\s+(\\d+)")
        val uniqRe = Regex("uniqueId\\s+\"([^\"]+)\"")
        val typeRe = Regex("\\btype\\s+(INTERNAL|EXTERNAL|VIRTUAL|OVERLAY|WIFI)")
        out.lineSequence()
            .filter { it.contains("DisplayInfo{") }
            .mapNotNull { line ->
                val id = idRe.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val uniq = uniqRe.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                val type = typeRe.findAll(line).lastOrNull()?.groupValues?.get(1) ?: "?"
                DisplayRecord(id, uniq, type)
            }
            .distinctBy { it.id }
            .toList()
    }.getOrDefault(emptyList())

    /** 解析 dumpsys display，取出所有 (displayId, uniqueId)。 */
    private fun displayInfoPairs(): List<Pair<Int, String>> =
        displayRecords().map { it.id to it.uniqueId }

    /**
     * dumpsys window displays 中当前有前台窗口（mCurrentFocus / mFocusedApp 非 null）
     * 的非 0 displayId，按出现顺序返回。
     */
    private fun focusedDisplayIds(): List<Int> = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys window displays 2>/dev/null"))
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor()
        val idRe = Regex("mDisplayId=(\\d+)")
        var currentId = -1
        val ids = LinkedHashSet<Int>()
        out.lineSequence().forEach { line ->
            val idMatch = idRe.find(line)
            if (idMatch != null) {
                currentId = idMatch.groupValues[1].toIntOrNull() ?: -1
                return@forEach
            }
            val focus = line.trim()
            val value = when {
                focus.startsWith("mCurrentFocus=") -> focus.removePrefix("mCurrentFocus=").trim()
                focus.startsWith("mFocusedApp=") -> focus.removePrefix("mFocusedApp=").trim()
                else -> return@forEach
            }
            if (currentId > 0 && value.isNotEmpty() && !value.equals("null", ignoreCase = true)) {
                ids.add(currentId)
            }
        }
        ids.toList()
    }.getOrDefault(emptyList())

    /** 切换活跃 UHID 并清空两台设备按键，避免切屏瞬间旧设备残留按下。 */
    private fun switchActiveLocked(target: Int) {
        if (target != activeIndex) activeMouseLocked()?.setButtons(0)
        activeIndex = target
        activeMouseLocked()?.setButtons(0)
    }

    override fun setActiveUhid(which: Int) {
        synchronized(uhidLock) {
            switchActiveLocked(if (which == 1 && secondaryMouse != null) 1 else 0)
            Log.i("PadMouseUser", "活跃设备 → ${if (activeIndex == 1) "副屏" else "主屏"}")
        }
    }

    override fun secondaryUhidReady(): Boolean = synchronized(uhidLock) {
        secondaryMouse?.status()?.startsWith("active=true") == true
    }

    /**
     * LT + RT 同时按下 → 主屏/副屏切换（本地映射进程内闭环，不经 Binder）。
     *
     * 设备 DisplayId 在创建时由 uniq 决定，运行时改不了，所以已建好的设备只切换活跃指针；
     * 仅当副屏设备缺失（眼镜后插）时才用当前探测到的 uniq 补建双设备。
     * createUhidMouse 会把 activeIndex 归零，补建后需重新指向副屏。
     */
    private fun toggleCursorDisplayLocal() {
        synchronized(cursorDisplayLock) {
            if (synchronized(uhidLock) { primaryMouse } == null) {
                val diag = displayDiagnostics()
                Log.w(LOCAL_TAG, "光标切屏失败: UHID 主屏设备未创建\n" + diag)
                recordDisplaySwitchEvent(-1, diag)
                notifyDisplaySwitch(-1, null, diag)
                return
            }
            if (synchronized(uhidLock) { activeIndex } == 1) {
                // 副屏 → 主屏：切换指针并清空两台设备按键。
                synchronized(uhidLock) { switchActiveLocked(0) }
            } else {
                // 主屏 → 副屏。
                if (synchronized(uhidLock) { secondaryMouse } == null) {
                    // 眼镜后插：此刻补建副屏设备。dumpsys 探测不持 uhidLock，避免阻塞注入。
                    val uniq = externalDisplayUniqueId()
                    if (uniq.isBlank()) {
                        val diag = displayDiagnostics()
                        Log.w(LOCAL_TAG, "光标切屏失败: 未检测到副屏\n" + diag)
                        recordDisplaySwitchEvent(-1, diag)
                        notifyDisplaySwitch(-1, null, diag)
                        rumble(CURSOR_DISPLAY_FAIL_RUMBLE_MS, CURSOR_DISPLAY_FAIL_RUMBLE_STRENGTH)
                        return
                    }
                    createUhidMouse(uniq)
                    if (synchronized(uhidLock) { secondaryMouse } == null) {
                        val diag = displayDiagnostics()
                        Log.w(LOCAL_TAG, "光标切屏失败: 副屏 UHID 创建失败\n" + diag)
                        recordDisplaySwitchEvent(-1, diag)
                        notifyDisplaySwitch(-1, null, diag)
                        rumble(CURSOR_DISPLAY_FAIL_RUMBLE_MS, CURSOR_DISPLAY_FAIL_RUMBLE_STRENGTH)
                        return
                    }
                }
                synchronized(uhidLock) { switchActiveLocked(1) }
            }
            val onSecondary = synchronized(uhidLock) { activeIndex } == 1
            val result = if (onSecondary) 1 else 0
            // 副屏带上屏编号（1-based）+ 非 0 屏总数，供 App 显示「副屏 2/2」。
            val pick = if (onSecondary) pickDisplay() else null
            recordDisplaySwitchEvent(result)
            notifyDisplaySwitch(result, pick)
            // 预热：一进一出零位移，让系统把新活跃设备绑定到目标显示。
            uhidMouseMove(1, 0)
            uhidMouseMove(-1, 0)
            Log.i(LOCAL_TAG, "光标切屏 → " + if (onSecondary) "副屏" else "主屏")
        }
    }

    /** 一块可切屏目标：uniqueId + displayId + 1-based 序号 + 非 0 屏总数。 */
    private data class DisplayPick(
        val uniqueId: String,
        val displayId: Int,
        val index: Int,
        val total: Int,
    )

    /**
     * 选出要切的副屏：EXTERNAL → 有前台窗口 → 首个非 0。
     * index 为 1-based（在「非 0 屏」列表中的位置），total 为非 0 屏数量。
     */
    private fun pickDisplay(records: List<DisplayRecord> = displayRecords().filter { it.id != 0 }): DisplayPick? {
        if (records.isEmpty()) return null
        val focused = focusedDisplayIds()
        val chosen = records.firstOrNull { it.type == "EXTERNAL" && it.uniqueId.isNotBlank() }
            ?: records.firstOrNull { focused.contains(it.id) && it.uniqueId.isNotBlank() }
            ?: records.firstOrNull { it.uniqueId.isNotBlank() }
            ?: return null
        return DisplayPick(chosen.uniqueId, chosen.id, records.indexOf(chosen) + 1, records.size)
    }

    override fun registerDisplaySwitchCallback(callback: Messenger?) {
        if (callback == null) return
        synchronized(displaySwitchCallbackLock) { displaySwitchCallback = callback }
        Log.i(LOCAL_TAG, "切屏回调已注册")
    }

    override fun unregisterDisplaySwitchCallback(callback: Messenger?) {
        synchronized(displaySwitchCallbackLock) {
            val current = displaySwitchCallback
            if (current == null || callback == null || current.binder === callback.binder) {
                displaySwitchCallback = null
            }
        }
        Log.i(LOCAL_TAG, "切屏回调已注销")
    }

    /**
     * 主动回调 App 弹切屏提示（替代 App 轮询：Binder 可唤醒被 MIUI 冻结的后台进程）。
     *
     * App 进程已死（无回调或 send 抛 DeadObjectException）时，回调发不出去，
     * 改用 shell 显式广播唤醒 app 的 DisplaySwitchReceiver 弹悬浮提示。
     * app 活着（send 成功）时不发广播，避免双弹。
     */
    private fun notifyDisplaySwitch(result: Int, pick: DisplayPick?, detail: String = "") {
        val target = synchronized(displaySwitchCallbackLock) { displaySwitchCallback }
        if (target == null) {
            // 没有注册回调：app 进程不在（或尚未注册），走广播唤醒。
            broadcastDisplaySwitch(result, pick)
            return
        }
        val message = Message.obtain(null, MSG_DISPLAY_SWITCH_PUSH).apply {
            arg1 = result
            arg2 = pick?.displayId ?: 0
            data = Bundle().apply {
                putInt(KEY_DISPLAY_INDEX, pick?.index ?: 0)
                putInt(KEY_DISPLAY_TOTAL, pick?.total ?: 0)
                putString(KEY_DISPLAY_DETAIL, detail)
            }
        }
        runCatching { target.send(message) }.onFailure { error ->
            Log.w(LOCAL_TAG, "切屏回调发送失败，清除回调并改走广播", error)
            synchronized(displaySwitchCallbackLock) {
                if (displaySwitchCallback === target) displaySwitchCallback = null
            }
            broadcastDisplaySwitch(result, pick)
        }
    }

    /**
     * shell 显式广播唤醒 app 的 DisplaySwitchReceiver（--include-stopped-packages 可投递给 stopped 包）。
     *
     * MIUI Greezer 冻结后台 app 时会扣下广播（Greezer Denial ... need cached broadcast），
     * 冻结进程既收不到广播也弹不出提示。所以先探明 app 状态再决定路径：
     * - 前台：前台进程不被冻结，直接广播（force-stop 会关掉界面，禁止）；
     * - 后台存活（可能已冻结）：am force-stop 让旧进程退出，再广播触发冷启动；
     * - 已死：直接广播冷启动。
     * force-stop 只杀 app 主进程，:input 是独立 shell 进程，不受影响。
     *
     * 后台线程执行，am 命令要几百毫秒，不能卡住映射线程。
     */
    private fun broadcastDisplaySwitch(result: Int, pick: DisplayPick?) {
        val text = displaySwitchText(result, pick)
        val cmd = "am broadcast -n com.fseven.padmouse/.DisplaySwitchReceiver" +
            " -a com.fseven.padmouse.action.DISPLAY_SWITCH" +
            " --es text \"$text\" --include-stopped-packages"
        Thread({
            val foreground = appInForeground()
            val pid = shellExec("pidof $APP_PACKAGE")
            val alive = pid.any { it.isDigit() }
            when {
                foreground -> Log.i(
                    LOCAL_TAG,
                    "切屏唤醒: 前台直达（不 force-stop）pid=${pid.take(32)}"
                )

                alive -> {
                    val stop = shellExec("am force-stop $APP_PACKAGE")
                    Log.i(
                        LOCAL_TAG,
                        "切屏唤醒: 后台存活→force-stop 后冷启动广播 pid=${pid.take(32)}" +
                            " stop=${stop.lineSequence().firstOrNull().orEmpty()}"
                    )
                    // 等旧进程真正退出，避免广播投递给正在被杀的进程而丢失提示。
                    runCatching { Thread.sleep(APP_RESTART_WAIT_MS) }
                }

                else -> Log.i(
                    LOCAL_TAG,
                    "切屏唤醒: app 已死→直接冷启动广播 pid=${pid.take(32)}"
                )
            }
            val out = shellExec(cmd)
            Log.i(LOCAL_TAG, "切屏广播已发送: $text -> ${out.lineSequence().firstOrNull().orEmpty()}")
        }, "display-switch-wakeup").apply { isDaemon = true }.start()
    }

    /** app 是否在前台：resumed/topResumed activity 属于本包。dump 很大，先 grep 再判断。 */
    private fun appInForeground(): Boolean = runCatching {
        val dump = shellExec(
            "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'"
        )
        dump.contains(APP_PACKAGE)
    }.getOrDefault(false)

    /** 与 App 内提示文案保持一致（单行，失败不带换行诊断）。 */
    private fun displaySwitchText(result: Int, pick: DisplayPick?): String = when (result) {
        1 -> "光标已切到副屏" +
            if (pick != null && pick.index > 0 && pick.total > 0) " ${pick.index}/${pick.total}" else ""
        0 -> "光标已切到主屏"
        else -> "未检测到副屏"
    }

    /** 记录一次切屏结果（覆盖未消费的旧事件，避免重复弹窗；AIDL 兼容保留）。 */
    private fun recordDisplaySwitchEvent(result: Int, detail: String = "") {
        synchronized(displaySwitchEventLock) {
            displaySwitchEvent = "$result|" + SystemClock.uptimeMillis() + "|" + detail
        }
    }

    /** App 轮询：取出并清空最近一次切屏事件；无事件返回空串。 */
    override fun consumeDisplaySwitchEvent(): String = synchronized(displaySwitchEventLock) {
        val event = displaySwitchEvent
        displaySwitchEvent = null
        event ?: ""
    }

    /**
     * 查外接屏（副屏）的 uniqueId。
     *
     * Display.getUniqueId() 是 hidden API，普通 App 反射会被 hiddenapi 拦截；
     * 这里跑在 shell 进程里，直接执行 dumpsys display 解析，最稳。
     */
    override fun externalDisplayUniqueId(): String = runCatching {
        val records = displayRecords().filter { it.id != 0 }
        Log.i(
            "PadMouseUser",
            "display uniqueIds=" + records.joinToString { "${it.id}:${it.type}:${it.uniqueId}" }
        )
        // 选屏规则与切屏提示共用一份（EXTERNAL → 有前台窗口 → 首个非 0）。
        pickDisplay(records)?.uniqueId.orEmpty()
    }.getOrDefault("")

    /** 诊断文本：把解析到的每块屏（id/类型/uniqueId/是否 presentation）拼成一行行。 */
    override fun displayDiagnostics(): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys display 2>/dev/null"))
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor()
        val idRe = Regex("displayId\\s+(\\d+)")
        val uniqRe = Regex("uniqueId\\s+\"([^\"]+)\"")
        val typeRe = Regex("type\\s+(INTERNAL|EXTERNAL|VIRTUAL|OVERLAY|WIFI)")
        val nameRe = Regex("DisplayInfo\\{\"([^\"]*)\"")
        val lines = out.lineSequence()
            .filter { it.contains("DisplayInfo{") }
            .mapNotNull { line ->
                val id = idRe.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                val uniq = uniqRe.find(line)?.groupValues?.get(1) ?: "<无 uniqueId>"
                val type = typeRe.find(line)?.groupValues?.get(1) ?: "?"
                val name = nameRe.find(line)?.groupValues?.get(1) ?: "?"
                val pres = if (line.contains("FLAG_PRESENTATION")) "PRESENTATION" else "-"
                "id=$id [$type] \"$name\" uniq=$uniq $pres"
            }
            .distinct()
            .toList()
        Log.i("PadMouseUser", "displayDiagnostics:\n" + lines.joinToString("\n"))
        if (lines.isEmpty()) "没有解析到任何 DisplayInfo（dumpsys display 输出格式可能变了）"
        else "检测到 ${lines.size} 条屏幕信息:\n" + lines.joinToString("\n")
    }.getOrDefault("诊断失败")

    override fun destroyUhidMouse() {
        synchronized(uhidLock) { destroyLocked() }
    }

    private fun destroyLocked() {
        primaryMouse?.destroy()
        primaryMouse = null
        secondaryMouse?.destroy()
        secondaryMouse = null
        activeIndex = 0
    }

    private fun activeMouseLocked(): UhidMouse? =
        if (activeIndex == 1) secondaryMouse else primaryMouse

    override fun uhidMouseMove(dx: Int, dy: Int) {
        synchronized(uhidLock) { activeMouseLocked()?.move(dx, dy) }
    }

    override fun uhidMouseButton(buttonMask: Int) {
        synchronized(uhidLock) { activeMouseLocked()?.setButtons(buttonMask) }
    }

    override fun uhidMouseWheel(delta: Int) {
        synchronized(uhidLock) { activeMouseLocked()?.wheel(delta) }
    }

    override fun uhidStatus(): String = synchronized(uhidLock) {
        activeMouseLocked()?.status() ?: "active=false (not created)"
    }

    override fun describeGamepads(): String {
        val reader = synchronized(gamepadLock) { gamepadReader }
        return reader?.describe() ?: GamepadReader.describeOnce()
    }

    // ---------------------------------------------------------------- M13 手柄震动（FF_RUMBLE）

    /**
     * 直接向手柄写 FF_RUMBLE：EVIOCSFF 分配 effect → EV_FF 启动。
     *
     * 连续触发节流 60ms（避免点击抖动把内核 effect 表打满）；strength 0 直接跳过。
     * 成功返回 effect id（>= 0）；负值表示失败（-1 不可用、-3 参数、-4 节流）。
     */
    override fun rumble(durationMs: Int, strength: Int): Int {
        if (durationMs <= 0 || strength <= 0) return -3
        synchronized(rumbleLock) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRumbleAt < RUMBLE_THROTTLE_MS) return -4
            lastRumbleAt = now
        }
        val reader = synchronized(gamepadLock) { gamepadReader }
            ?: return unavailableRumble("未启动手柄读取")
        val target = reader.rumbleTarget()
            ?: return unavailableRumble(
                reader.hapticsStatus().removePrefix(HAPTICS_PREFIX).ifBlank { "设备不支持 FF_RUMBLE" }
            )
        if (!NativeIoctl.ensureLoaded(libPaths)) {
            return unavailableRumble("原生 ioctl 库不可用：" + (NativeIoctl.loadError ?: "未知原因"))
        }
        val effectId = try {
            NativeIoctl.nativeRumble(target.fd, durationMs, strength)
        } catch (t: Throwable) {
            return unavailableRumble(t.javaClass.simpleName + ": " + (t.message ?: "nativeRumble 调用失败"))
        }
        if (effectId < 0) {
            return unavailableRumble(errnoText(-effectId))
        }
        synchronized(rumbleLock) {
            rumbleError = null
            activeEffectId = effectId
        }
        // 到期回收：先写 EV_FF 0 停震，再 EVIOCRMFF 释放 effect。
        rumbleExecutor.schedule({
            runCatching { NativeIoctl.nativeRumbleStop(target.fd, effectId) }
            runCatching { NativeIoctl.nativeRumbleDestroy(target.fd, effectId) }
            synchronized(rumbleLock) {
                if (activeEffectId == effectId) activeEffectId = -1
            }
        }, durationMs.toLong() + RUMBLE_STOP_DELAY_MS, TimeUnit.MILLISECONDS)
        return effectId
    }

    override fun rumbleStop(effectId: Int) {
        if (effectId < 0) return
        val reader = synchronized(gamepadLock) { gamepadReader } ?: return
        val target = reader.rumbleTarget() ?: return
        runCatching { NativeIoctl.nativeRumbleStop(target.fd, effectId) }
        synchronized(rumbleLock) {
            if (activeEffectId == effectId) activeEffectId = -1
        }
    }

    override fun hapticsStatus(): String {
        val reader = synchronized(gamepadLock) { gamepadReader }
            ?: return HAPTICS_PREFIX + "未启动手柄读取"
        val deviceStatus = reader.hapticsStatus()
        if (deviceStatus.isNotBlank()) return deviceStatus
        synchronized(rumbleLock) {
            rumbleError?.let { return HAPTICS_PREFIX + it }
        }
        return ""
    }

    /** 记录失败原因供 hapticsStatus() 展示，并返回失败码。 */
    private fun unavailableRumble(reason: String): Int {
        synchronized(rumbleLock) { rumbleError = reason }
        return -1
    }

    /** errno → 可读原因。 */
    private fun errnoText(errno: Int): String = when (errno) {
        1 -> "EPERM(1)"
        6 -> "ENXIO(6)"
        13 -> "EACCES(13)"
        16 -> "EBUSY(16)"
        19 -> "ENODEV(19)"
        22 -> "EINVAL(22)"
        25 -> "ENOTTY(25)"
        else -> "errno=" + errno
    }

    override fun shellExec(cmd: String): String {
        return try {
            val process = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exit = process.waitFor()
            if (exit == 0) output else if (output.isEmpty()) "ERROR: exit=$exit" else "$output\nERROR: exit=$exit"
        } catch (t: Throwable) {
            "ERROR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun selfTest(): String {
        val sb = StringBuilder()
        sb.append("uid=").append(Process.myUid()).append(" (shell=2000)  pid=").append(Process.myPid())
        sb.append('\n')
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append("  android=").append(Build.VERSION.RELEASE).append(" (sdk ").append(Build.VERSION.SDK_INT).append(")")
        sb.append('\n')

        val manager = inputManager
        sb.append("InputManager: ").append(manager?.javaClass?.name ?: "null（反射 getInstance 失败）")
        sb.append('\n')

        val method = injectMethod
        if (method == null) {
            sb.append("injectInputEvent: 未找到（反射失败）")
        } else {
            val accessible = try {
                method.isAccessible = true
                true
            } catch (t: Throwable) {
                false
            }
            sb.append("injectInputEvent: ").append(method.declaringClass.name)
                .append("#" ).append(method.name)
                .append(" 可调用=").append(accessible)
        }
        sb.append('\n')

        sb.append("sh: ").append(if (File("/system/bin/sh").exists()) "ok" else "missing")
        sb.append('\n')

        val inputCmd = shellExec("command -v input")
        sb.append("input 命令: ").append(if (inputCmd.isBlank()) "missing" else inputCmd)
        sb.append('\n')

        sb.append("结论: ").append(
            if (manager != null && method != null) "可注入" else "不可注入（检查 Shizuku 授权/系统版本）"
        )
        return sb.toString()
    }

    /** 独立的右键/中键点击：DOWN + UP 一对，不干扰按住手势状态。 */
    private fun clickMouse(x: Float, y: Float, button: Int) {
        synchronized(mouseLock) {
            val now = SystemClock.uptimeMillis()
            injectMouse(MotionEvent.ACTION_DOWN, now, now, x, y, button)
            injectMouse(MotionEvent.ACTION_UP, now, now + 1, x, y, 0)
        }
    }

    /** 以 SOURCE_MOUSE 注入带 buttonState 的指针事件。 */
    private fun injectMouse(
        action: Int,
        downTime: Long,
        eventTime: Long,
        x: Float,
        y: Float,
        buttonState: Int,
    ) {
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            }
        )
        val event = MotionEvent.obtain(
            downTime, eventTime, action,
            1, properties, coords,
            0, buttonState, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0
        )
        try {
            inject(event)
        } finally {
            event.recycle()
        }
    }

    private fun injectTouch(action: Int, eventTime: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            inject(event)
        } finally {
            event.recycle()
        }
    }

    private fun inject(event: InputEvent): Boolean {
        val method = injectMethod
            ?: throw IllegalStateException("injectInputEvent 不可用：${selfTest()}")
        val target = inputManager
            ?: throw IllegalStateException("InputManager 实例不可用：${selfTest()}")
        try {
            return method.invoke(target, event, INJECT_MODE_ASYNC) as? Boolean ?: false
        } catch (e: InvocationTargetException) {
            throw (e.targetException as? Exception) ?: e
        }
    }

    /** 反射 InputManager#getInstance()；失败时退回 ServiceManager + IInputManager.Stub。 */
    private fun resolveInputManager(): Any? {
        try {
            val clazz = Class.forName("android.hardware.input.InputManager")
            val getInstance = clazz.getDeclaredMethod("getInstance")
            getInstance.isAccessible = true
            getInstance.invoke(null)?.let { return it }
        } catch (_: Throwable) {
            // 继续尝试 IInputManager。
        }
        return try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getDeclaredMethod("getService", String::class.java)
            val binder = getService.invoke(null, "input") as? IBinder ?: return null
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            asInterface.isAccessible = true
            asInterface.invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    /** 反射查找 injectInputEvent(InputEvent, int)。 */
    private fun resolveInjectMethod(): Method? {
        val target = inputManager ?: return null
        val signature = arrayOf<Class<*>>(InputEvent::class.java, Int::class.javaPrimitiveType!!)
        try {
            val method = target.javaClass.getMethod("injectInputEvent", *signature)
            method.isAccessible = true
            return method
        } catch (_: Throwable) {
            // Proxy/隐藏接口场景退回 IInputManager 接口声明。
        }
        return try {
            val iface = Class.forName("android.hardware.input.IInputManager")
            val method = iface.getMethod("injectInputEvent", *signature)
            method.isAccessible = true
            method
        } catch (_: Throwable) {
            null
        }
    }

    init {
        // 调试自启（本卡验收用）：标记文件存在时用默认配置 + 主屏尺寸启动进程内映射。
        runCatching { debugAutoStartLocalMapping() }
            .onFailure { Log.w(LOCAL_TAG, "调试自启本地映射失败", it) }
    }

    companion object {
        /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC */
        private const val INJECT_MODE_ASYNC = 0

        /** M13 手柄震动：连续触发节流 >= 60ms，避免内核 effect 表抖动。 */
        private const val RUMBLE_THROTTLE_MS = 60L

        /** 到期回收前多等一点，确保内核 replay.length 已走完。 */
        private const val RUMBLE_STOP_DELAY_MS = 20L

        private const val HAPTICS_PREFIX = "手柄震动不可用："

        /** 心跳探针 logcat tag（固定，方便 adb logcat -s PadMouseProbe 过滤）。 */
        private const val PROBE_TAG = "PadMouseProbe"

        /** 心跳间隔。 */
        private const val PROBE_INTERVAL_MS = 5_000L

        /** 本地映射日志 tag（验收：adb logcat | grep PadMouseLocalMapping）。 */
        private const val LOCAL_TAG = "PadMouseLocalMapping"

        /** 调试自启标记文件：存在则 UserService 构造时自动启动本地映射。 */
        private const val DEBUG_LOCAL_MAPPING_FLAG = "/data/local/tmp/padmouse_local_mapping"

        /** Linux input-event-codes：EV_KEY。 */
        private const val EV_KEY = 1

        /** 模式切换震动反馈时长（卡要求 120ms）。 */
        private const val MODE_TOGGLE_RUMBLE_MS = 120

        /** 震动强度（uint16 的 strong/weak magnitude）。 */
        private const val MODE_TOGGLE_RUMBLE_STRENGTH = 0x8000

        /** 切屏失败震动反馈（未接眼镜时提示一次）。 */
        private const val CURSOR_DISPLAY_FAIL_RUMBLE_MS = 200

        /** 切屏失败震动强度：双马达满幅。 */
        private const val CURSOR_DISPLAY_FAIL_RUMBLE_STRENGTH = 0xFFFF

        /** 宿主 app 包名：广播唤醒 / 进程探活用。 */
        private const val APP_PACKAGE = "com.fseven.padmouse"

        /** 后台存活时 force-stop 后等待旧进程退出的时间，避免广播投递给将死进程。 */
        private const val APP_RESTART_WAIT_MS = 400L

        /** App 切屏回调：消息 what。 */
        internal const val MSG_DISPLAY_SWITCH_PUSH = 1

        /** 回调 data key：1-based 屏序号 / 非 0 屏总数 / 失败诊断文本。 */
        internal const val KEY_DISPLAY_INDEX = "index"
        internal const val KEY_DISPLAY_TOTAL = "total"
        internal const val KEY_DISPLAY_DETAIL = "detail"
    }
}
