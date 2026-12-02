// SPDX-License-Identifier: GPL-3.0-only
// 威马输入服务接口参考 WePlay perf30 (naojiren/diplay-wm)，适配 OpenHC 的投屏生命周期。
package io.github.gcbond.openhc.platform.media

import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.KeyEvent
import io.github.gcbond.openhc.platform.log.Log
import java.io.Closeable

/** 在安卓 6 投屏页订阅 EX5 的原厂媒体键。Binder 操作在后台执行，按键回到主线程。 */
class WmEx5MediaKeys(private val onRelease: (KeyEvent) -> Unit) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("OpenHC-WmKeys").apply { start() }
    private val worker = Handler(thread.looper)
    @Volatile private var closed = false
    @Volatile private var binding: Binding? = null
    private var reportedMissing = false
    private val reconnect = Runnable { connect() }

    init {
        worker.post(reconnect)
    }

    /** 主线程调用，立即拦下在途的旧连接回调。 */
    override fun close() {
        if (closed) return
        closed = true
        worker.removeCallbacks(reconnect)
        worker.post {
            detach()
            thread.quitSafely()
        }
    }

    private fun connect() {
        if (closed) return
        try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "Service.Input") as? IBinder
            if (binder == null) {
                if (!reportedMissing) Log.i(TAG, "等待威马 EX5 媒体键服务，期间使用标准媒体键")
                reportedMissing = true
                if (!closed) worker.postDelayed(reconnect, 10_000)
                return
            }
            if (binder.interfaceDescriptor != SERVICE_DESCRIPTOR) {
                Log.i(TAG, "原厂输入服务接口与威马 EX5 不匹配，使用标准媒体键")
                return
            }
            reportedMissing = false
            val current = Binding(binder)
            binding = current
            binder.linkToDeath(current, 0)
            for (code in TRACK_KEYS) {
                check(current.subscribe(REGISTER, code)) { "原厂服务拒绝订阅键码 $code" }
                current.registered += code
            }
            for (code in PLAYBACK_KEYS) {
                // 部分固件只支持左右键，每个播放键单独尝试。
                if (runCatching { current.subscribe(REGISTER, code) }.getOrDefault(false)) {
                    current.registered += code
                }
            }
            Log.i(TAG, "威马 EX5 已订阅媒体键 ${current.registered}")
        } catch (error: Exception) {
            Log.w(TAG, "威马 EX5 媒体键订阅失败", error)
            detach()
            if (!closed) worker.postDelayed(reconnect, 10_000)
        }
    }

    private fun detach() {
        val old = binding ?: return
        binding = null
        for (code in old.registered) runCatching { old.subscribe(UNREGISTER, code) }
        runCatching { old.remote.unlinkToDeath(old, 0) }
    }

    private inner class Binding(val remote: IBinder) : Binder(), IBinder.DeathRecipient {
        val registered = mutableSetOf<Int>()

        init {
            attachInterface(null, LISTENER_DESCRIPTOR)
        }

        override fun binderDied() {
            worker.post {
                if (closed || binding !== this) return@post
                detach()
                worker.postDelayed(reconnect, 1_000)
            }
        }

        fun subscribe(transaction: Int, code: Int): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR)
                data.writeStrongBinder(this)
                data.writeInt(code)
                if (!remote.transact(transaction, data, reply, 0)) return false
                reply.readException()
                return reply.readInt() != 0
            } finally {
                reply.recycle()
                data.recycle()
            }
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ON_KEY) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(LISTENER_DESCRIPTOR)
            val event = if (data.readInt() != 0) KeyEvent.CREATOR.createFromParcel(data) else null
            if (event != null && event.action == KeyEvent.ACTION_UP &&
                !event.isCanceled && event.hasNoModifiers() && event.keyCode in SUPPORTED_KEYS) {
                main.post { if (!closed && binding === this) onRelease(event) }
            }
            reply?.writeNoException()
            return true
        }
    }

    private companion object {
        const val TAG = "OpenHC-Keys"
        const val SERVICE_DESCRIPTOR = "com.yftech.inputmanager.IInputManager"
        const val LISTENER_DESCRIPTOR = "com.yftech.inputmanager.IInputListener"
        const val REGISTER = 1
        const val UNREGISTER = 2
        const val ON_KEY = 1
        val TRACK_KEYS = listOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT)
        val PLAYBACK_KEYS = listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)
        val SUPPORTED_KEYS = TRACK_KEYS + PLAYBACK_KEYS
    }
}
