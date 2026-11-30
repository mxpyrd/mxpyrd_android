package cn.mxpy.rd

import android.content.pm.ActivityInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import mxpyrdcore.Mxpyrdcore
import mxpyrdcore.Listener
import mxpyrdcore.Session

/**
 * Bridges Flutter <-> Go core (mxpyrdcore, built with gomobile) and feeds the
 * compressed video into a MediaCodec that renders straight into a Flutter
 * texture.
 */
class MainActivity : FlutterActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var events: EventChannel.EventSink? = null
    private var session: Session? = null
    private var producer: TextureRegistry.SurfaceProducer? = null
    private var decoder: VideoDecoder? = null

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        EventChannel(engine.dartExecutor.binaryMessenger, "mxpyrd/events").setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, sink: EventChannel.EventSink) { events = sink }
            override fun onCancel(arguments: Any?) { events = null }
        })
        MethodChannel(engine.dartExecutor.binaryMessenger, "mxpyrd/core").setMethodCallHandler { call, result ->
            val s = session
            fun i(k: String) = (call.argument<Number>(k) ?: 0).toLong()
            try {
                when (call.method) {
                    "version" -> result.success(Mxpyrdcore.Version)
                    "deviceName" -> result.success(deviceName())
                    "isCellular" -> result.success(isCellular())
                    "peerKind" -> result.success(try { Mxpyrdcore.parsePeerKind(call.argument<String>("peer") ?: "") } catch (e: Exception) { "" })
                    "parseShare" -> result.success(Mxpyrdcore.parseShareText(call.argument<String>("t") ?: ""))
                    "orientation" -> {
                        // 0 自动旋转（忽略系统方向锁定） 1 跟随系统 2 横屏 3 竖屏
                        requestedOrientation = when (i("m").toInt()) {
                            0 -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            3 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                        result.success(null)
                    }
                    "keepScreenOn" -> {
                        if (call.argument<Boolean>("on") == true) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        result.success(null)
                    }
                    "connect" -> result.success(connect(engine, call.argument<String>("peer") ?: "", call.argument<String>("password") ?: "", call.arguments as Map<*, *>))
                    "close" -> { closeSession(); result.success(null) }
                    "stats" -> result.success(s?.statsText() ?: "")
                    "mouseMove" -> { s?.mouseMove(i("x"), i("y")); result.success(null) }
                    "button" -> { s?.mouseButton(i("b"), call.argument<Boolean>("down") == true, i("x"), i("y")); result.success(null) }
                    "click" -> { s?.click(i("b"), i("x"), i("y")); result.success(null) }
                    "wheel" -> { s?.wheel(i("d")); result.success(null) }
                    "key" -> { s?.key(i("vk"), call.argument<Boolean>("down") == true); result.success(null) }
                    "combo" -> { s?.combo(call.argument<String>("vks") ?: ""); result.success(null) }
                    "typeText" -> { val t = call.argument<String>("t") ?: ""; Thread { s?.typeText(t) }.start(); result.success(null) }
                    "clipboard" -> { s?.sendClipboard(call.argument<String>("t") ?: ""); result.success(null) }
                    "sas" -> { s?.sendSAS(); result.success(null) }
                    "lock" -> { s?.lockScreen(); result.success(null) }
                    "quality" -> { s?.setQuality(i("q")); result.success(null) }
                    "monitor" -> { s?.selectMonitor(i("i")); result.success(null) }
                    "requestKey" -> { decoder?.reset(); s?.requestKey(); result.success(null) }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("core", e.message, null)
            }
        }
    }

    private fun emit(type: String, data: Map<String, Any?>) {
        main.post { events?.success(HashMap(data).apply { put("type", type) }) }
    }

    private fun connect(engine: FlutterEngine, peer: String, password: String, a: Map<*, *>): Long {
        closeSession()
        val p = engine.renderer.createSurfaceProducer()
        producer = p
        val dec = VideoDecoder(p, { emit("log", mapOf("message" to it)) }) { session?.requestKey() }
        decoder = dec
        p.setCallback(object : TextureRegistry.SurfaceProducer.Callback {
            override fun onSurfaceAvailable() { emit("log", mapOf("message" to "画面纹理已恢复，请求关键帧")); dec.surfaceChanged(); session?.requestKey() }
            override fun onSurfaceCleanup() { emit("log", mapOf("message" to "画面纹理被回收（切到后台）")); dec.surfaceLost() }
        })

        val o = Mxpyrdcore.newOptions()
        o.mode = a["mode"] as? String ?: "auto"
        o.server = a["server"] as? String ?: ""
        o.token = a["token"] as? String ?: ""
        o.serverKey = a["serverKey"] as? String ?: ""
        o.stun = a["stun"] as? String ?: ""
        o.punchTimeout = (a["punchTimeout"] as? Number ?: 0).toLong()
        o.codec = a["codec"] as? String ?: "auto"
        o.h265 = (a["h265"] as? Boolean ?: true) && VideoDecoder.hasHevc()
        o.noUDP = a["noUDP"] as? Boolean ?: false
        o.maxKbps = (a["maxKbps"] as? Number ?: 0).toLong()
        o.maxWidth = (a["maxWidth"] as? Number ?: 0).toLong()
        o.fps = (a["fps"] as? Number ?: 30).toLong()
        o.deviceName = a["deviceName"] as? String ?: "Android"

        val s = Mxpyrdcore.newSession(object : Listener {
            override fun onState(state: Long, message: String) = emit("state", mapOf("state" to state.toInt(), "message" to message))
            override fun onScreen(width: Long, height: Long, monitors: Long) = emit("screen", mapOf("width" to width.toInt(), "height" to height.toInt(), "monitors" to monitors.toInt()))
            override fun onVideoFormat(codec: Long, width: Long, height: Long) {
                dec.configure(codec.toInt(), width.toInt(), height.toInt())
                emit("format", mapOf("codec" to codec.toInt(), "width" to width.toInt(), "height" to height.toInt()))
            }
            override fun onVideo(data: ByteArray, key: Boolean) = dec.push(data, key)
            override fun onCursor(nx: Long, ny: Long, shape: Long) = emit("cursor", mapOf("x" to nx.toInt(), "y" to ny.toInt(), "shape" to shape.toInt()))
            override fun onClipboard(text: String) = emit("clipboard", mapOf("text" to text))
            override fun onLog(message: String) = emit("log", mapOf("message" to message))
        })
        session = s
        s.connect(peer, password, o)
        return p.id()
    }

    private fun closeSession() {
        session?.close()
        session = null
        decoder?.release()
        decoder = null
        producer?.release()
        producer = null
    }

    override fun onDestroy() {
        closeSession()
        super.onDestroy()
    }

    private fun deviceName(): String {
        val n = try { Settings.Global.getString(contentResolver, "device_name") } catch (e: Exception) { null }
        return if (!n.isNullOrBlank()) n else "${Build.MANUFACTURER} ${Build.MODEL}"
    }

    private fun isCellular(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}
