package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.core.hisight.HiSightInput

/**
 * 车机媒体键（方向盘、媒体按钮）→ 发给手机的按键。纯逻辑，不引用安卓类，可在电脑上测。
 *
 * 发给手机的是投屏回控连接上的按键包（安卓键码，修饰位 0），按下、抬起各一个包，手机照普通媒体键处理。
 * 前台窗口、媒体会话和威马原厂服务的输入都交到这里：
 * - 按键事件（[onKey]）：前台窗口收到的、媒体按钮会话收到的，带真实的按下和抬起；
 * - 威马原厂服务只报告松开，缺少按下时合成一次完整按键。
 * - 播放控制命令（[onCommand]）：媒体按钮会话的「播放、暂停、下一首……」，没有按下抬起之分，合成一对。
 *
 * 规则：
 * - 只管 [KEY_CODES] 里的媒体键，别的键不处理（交还系统）。
 * - 没有能发键的连接（[ready] 为 false）时不处理，车机自己的媒体照常。
 * - 按下照转；自动重复的按下不转，但算处理过（不让系统再派一次）。同一个键还没抬起又来一次按下：先补抬起再按下。
 * - 抬起只在转过它的按下时才转；孤立的抬起（它的按下给了系统）交还系统，让系统那边的按下、抬起配成对。
 * - 同一个按键事件（键码、动作、事件时间都相同）从两个入口各到一次时只转一次。
 * - 播放控制命令合成「按下 + 抬起」；这个键正按着时不合成（按键事件那边会发）。
 *
 * 不是线程安全的：调用方在同一个线程上串行调用。
 */
class MediaKeyForwarder(private val uptimeMs: () -> Long = { System.nanoTime() / 1_000_000L }) {

    /** 收到按键的入口。 */
    enum class Source(val label: String) {
        WINDOW("前台窗口"),
        SESSION("媒体会话"),
        WM_FACTORY("威马原厂服务"),
    }

    /** 媒体按钮会话的播放控制命令，以及它对应的安卓键码。 */
    enum class Command(val keyCode: Int) {
        PLAY(KEYCODE_MEDIA_PLAY),
        PAUSE(KEYCODE_MEDIA_PAUSE),
        PLAY_PAUSE(KEYCODE_MEDIA_PLAY_PAUSE),
        NEXT(KEYCODE_MEDIA_NEXT),
        PREVIOUS(KEYCODE_MEDIA_PREVIOUS),
        STOP(KEYCODE_MEDIA_STOP),
    }

    /**
     * 处理结果：[handled] 为 true 时调用方要把这个事件吃掉（不再交给系统）；[keys] 按顺序发给手机；
     * [note] 是给日志的一句说明。
     */
    class Result(val handled: Boolean, val keys: List<HiSightInput.Key>, val note: String)

    /** 现在有没有能发键的连接。变成 false 时清掉按下状态（连接收尾时会自己抬起还按着的键）。 */
    var ready: Boolean = false
        set(value) {
            field = value
            if (!value) {
                pressed.clear()
                recent.clear()
            }
        }

    private data class PhysicalKey(val code: Int, val device: Int, val scan: Int)
    private data class Event(val key: PhysicalKey, val down: Boolean, val downTime: Long, val eventTime: Long)
    private data class Seen(val at: Long, var factory: Boolean)

    private val pressed = mutableMapOf<Int, Event>()
    private val recent = LinkedHashMap<Event, Seen>()

    fun onKey(
        keyCode: Int, down: Boolean, repeatCount: Int, eventTime: Long,
        downTime: Long = 0, deviceId: Int = 0, scanCode: Int = 0, source: Source = Source.WINDOW,
    ): Result {
        if (keyCode !in KEY_CODES) return Result(false, emptyList(), "不是媒体键")
        if (!ready) return Result(false, emptyList(), "没有能发键的连接，交还系统")
        val factory = source == Source.WM_FACTORY
        if (factory && (down || keyCode !in WM_KEYS)) return Result(false, emptyList(), "忽略原厂非媒体松开事件")
        if (down && repeatCount > 0) return Result(true, emptyList(), "自动重复，不转")

        val event = Event(PhysicalKey(keyCode, deviceId, scanCode), down, downTime, eventTime)
        val now = uptimeMs()
        val entries = recent.entries.iterator()
        while (entries.hasNext()) {
            if (now - entries.next().value.at < DUPLICATE_WINDOW_MS) break
            entries.remove()
        }
        recent[event]?.let {
            if (factory) it.factory = true
            return Result(true, emptyList(), "同一事件已经处理")
        }

        val held = pressed[keyCode]
        if (down) {
            // 原厂松开有时早于窗口派发的按下；长按时窗口和会话也可能各派发一次初始按下。
            if (event == held || recent.any { (up, seen) ->
                    seen.factory && up.key == event.key && !up.down && up.downTime == downTime && up.eventTime >= eventTime
                }) return Result(true, emptyList(), "同一次按下已经处理")
        } else if (held == null && !factory) {
            // 普通孤立松开仍交回系统。不要记入 recent，同一事件稍后可能由原厂服务确认。
            return Result(false, emptyList(), "没转过它的按下，交还系统")
        }

        recent[event] = Seen(now, factory)
        if (recent.size > RECENT_EVENTS) recent.remove(recent.keys.first())
        if (down) {
            pressed[keyCode] = event
            val keys = ArrayList<HiSightInput.Key>(2)
            if (held != null) keys += key(HiSightInput.Key.Action.UP, keyCode)
            keys += key(HiSightInput.Key.Action.DOWN, keyCode)
            return Result(true, keys, if (held != null) "上一次没抬起，先补抬起" else "转发")
        }
        if (pressed.remove(keyCode) != null) return Result(true, listOf(key(HiSightInput.Key.Action.UP, keyCode)), "转发")
        return press(keyCode)
    }

    /** 一个播放控制命令：合成「按下 + 抬起」。 */
    fun onCommand(command: Command): Result {
        if (!ready) return Result(false, emptyList(), "没有能发键的连接")
        val code = command.keyCode
        if (code in pressed) return Result(true, emptyList(), "这个键正按着，不再合成")
        return press(code)
    }

    private fun press(code: Int) =
        Result(true, listOf(key(HiSightInput.Key.Action.DOWN, code), key(HiSightInput.Key.Action.UP, code)), "合成按下 + 抬起")

    private fun key(action: HiSightInput.Key.Action, keyCode: Int) = HiSightInput.Key(action, keyCode, 0)

    companion object {
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_STOP = 86
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_MEDIA_REWIND = 89
        const val KEYCODE_MEDIA_FAST_FORWARD = 90
        const val KEYCODE_MEDIA_PLAY = 126
        const val KEYCODE_MEDIA_PAUSE = 127

        /** 转给手机的媒体键（安卓键码）。 */
        val KEY_CODES: Set<Int> = setOf(
            KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_STOP, KEYCODE_MEDIA_NEXT, KEYCODE_MEDIA_PREVIOUS,
            KEYCODE_MEDIA_REWIND, KEYCODE_MEDIA_FAST_FORWARD, KEYCODE_MEDIA_PLAY, KEYCODE_MEDIA_PAUSE,
        )

        private val WM_KEYS = setOf(KEYCODE_MEDIA_PREVIOUS, KEYCODE_MEDIA_NEXT, KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_PLAY, KEYCODE_MEDIA_PAUSE)
        private const val RECENT_EVENTS = 32
        private const val DUPLICATE_WINDOW_MS = 200L

        /** 日志里的键名，例如「下一首(87)」。 */
        fun label(keyCode: Int): String {
            val name = when (keyCode) {
                KEYCODE_MEDIA_PLAY_PAUSE -> "播放暂停"
                KEYCODE_MEDIA_STOP -> "停止"
                KEYCODE_MEDIA_NEXT -> "下一首"
                KEYCODE_MEDIA_PREVIOUS -> "上一首"
                KEYCODE_MEDIA_REWIND -> "快退"
                KEYCODE_MEDIA_FAST_FORWARD -> "快进"
                KEYCODE_MEDIA_PLAY -> "播放"
                KEYCODE_MEDIA_PAUSE -> "暂停"
                else -> "键"
            }
            return "$name($keyCode)"
        }
    }
}
