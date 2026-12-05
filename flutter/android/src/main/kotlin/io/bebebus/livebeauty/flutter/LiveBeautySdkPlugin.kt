package io.bebebus.livebeauty.flutter

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.bebebus.livebeauty.LiveBeautyProcessor
import io.bebebus.livebeauty.LiveBeautySticker
import io.bebebus.livebeauty.StickerAnchor
import io.bebebus.livebeauty.VideoEffectsConfig
import io.bebebus.livebeauty.VirtualBackgroundMode
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result

/**
 * Process-wide registry exposing the shared [LiveBeautyProcessor] to host RTC / camera
 * plugins (Agora, Zego, TRTC, WebRTC, CameraX, MediaCodec) inside the same Flutter app.
 */
object LiveBeautyEngineRegistry {
    @Volatile
    var sharedProcessor: LiveBeautyProcessor? = null

    @Volatile
    internal var activeEventEmitter: ((Map<String, Any>) -> Unit)? = null

    internal fun emitEvent(payload: Map<String, Any>) {
        activeEventEmitter?.invoke(payload)
    }
}

class LiveBeautySdkPlugin : FlutterPlugin, MethodCallHandler, EventChannel.StreamHandler {
    private lateinit var appContext: Context
    private lateinit var methodChannel: MethodChannel
    private lateinit var eventChannel: EventChannel
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var eventSink: EventChannel.EventSink? = null

    private val emitterRef: (Map<String, Any>) -> Unit = { payload ->
        mainHandler.post {
            eventSink?.success(payload)
        }
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        methodChannel = MethodChannel(binding.binaryMessenger, "io.bebebus.livebeauty/controller")
        methodChannel.setMethodCallHandler(this)
        eventChannel = EventChannel(binding.binaryMessenger, "io.bebebus.livebeauty/events")
        eventChannel.setStreamHandler(this)
        LiveBeautyEngineRegistry.activeEventEmitter = emitterRef
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methodChannel.setMethodCallHandler(null)
        eventChannel.setStreamHandler(null)
        eventSink = null
        if (LiveBeautyEngineRegistry.activeEventEmitter === emitterRef) {
            LiveBeautyEngineRegistry.activeEventEmitter = null
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
        LiveBeautyEngineRegistry.activeEventEmitter = emitterRef
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    private fun ensureProcessor(): LiveBeautyProcessor {
        LiveBeautyEngineRegistry.sharedProcessor?.let { return it }
        // v3.10.1 (#23): Delegate callbacks through LiveBeautyEngineRegistry so detached plugin instances
        // are not leaked and Hot Restart / FlutterEngine re-attach continues receiving native events.
        val created = LiveBeautyProcessor(
            appContext = appContext,
            onFailure = { LiveBeautyEngineRegistry.emitEvent(mapOf("type" to "engineFailed")) },
            onFaceFailure = { LiveBeautyEngineRegistry.emitEvent(mapOf("type" to "faceTrackingFailed")) },
            onLoadReduced = { level -> LiveBeautyEngineRegistry.emitEvent(mapOf("type" to "loadReduced", "level" to level)) },
            onLegsHidden = { hidden -> LiveBeautyEngineRegistry.emitEvent(mapOf("type" to "legsHiddenChanged", "hidden" to hidden)) },
            onLowLight = { lowLight -> LiveBeautyEngineRegistry.emitEvent(mapOf("type" to "lowLightChanged", "lowLight" to lowLight)) },
        )
        LiveBeautyEngineRegistry.sharedProcessor = created
        return created
    }

    private fun parseStrictInt(value: Any?): Int? {
        return when (value) {
            is Byte -> value.toInt()
            is Short -> value.toInt()
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
            is Float -> {
                if (!value.isFinite() || kotlin.math.floor(value.toDouble()) != value.toDouble()) null
                else if (value.toDouble() < Int.MIN_VALUE || value.toDouble() > Int.MAX_VALUE) null
                else value.toInt()
            }
            is Double -> {
                if (!value.isFinite() || kotlin.math.floor(value) != value) null
                else if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) null
                else value.toInt()
            }
            else -> null
        }
    }

    private fun parseStrictFloat(value: Any?): Float? {
        val n = value as? Number ?: return null
        val d = n.toDouble()
        if (!d.isFinite()) return null
        val f = d.toFloat()
        return if (f.isFinite()) f else null
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        try {
            when (call.method) {
                "initialize", "setConfig" -> {
                    val map = call.arguments as? Map<*, *>
                        ?: return result.error("invalid_args", "Expected configuration map.", null)
                    val config = VideoEffectsConfig.parse(map)
                    ensureProcessor().updateConfig(config)
                    result.success(null)
                }
                "resetTracking" -> {
                    LiveBeautyEngineRegistry.sharedProcessor?.resetTracking()
                    result.success(null)
                }
                "setPipelineOptions" -> {
                    val map = call.arguments as? Map<*, *>
                        ?: return result.error("invalid_args", "Expected options map.", null)
                    val rawMaxFaces = map["maxFaces"]
                    val maxFaces = if (rawMaxFaces == null) 1 else (
                        parseStrictInt(rawMaxFaces)
                            ?: return result.error("invalid_args", "maxFaces must be an integer in 1..2.", null)
                        )
                    val rawDelay = map["frameDelayFrames"]
                    val frameDelayFrames = if (rawDelay == null) 0 else (
                        parseStrictInt(rawDelay)
                            ?: return result.error("invalid_args", "frameDelayFrames must be an integer in 0..4.", null)
                        )
                    if (maxFaces !in 1..2 || frameDelayFrames !in 0..4) {
                        return result.error("invalid_args", "maxFaces must be 1..2 and frameDelayFrames must be 0..4.", null)
                    }
                    ensureProcessor().setPipelineOptions(maxFaces, frameDelayFrames)
                    result.success(null)
                }
                "setVirtualBackgroundTexture" -> {
                    val map = call.arguments as? Map<*, *>
                        ?: return result.error("invalid_args", "Expected virtual background map.", null)
                    val rawGlTex = map["glTextureId"]
                    val glTex = if (rawGlTex == null) 0 else (
                        parseStrictInt(rawGlTex)?.takeIf { it >= 0 }
                            ?: return result.error("invalid_args", "glTextureId must be a non-negative integer.", null)
                        )
                    val rawAspect = map["aspect"]
                    val aspect = if (rawAspect == null) 0f else (
                        parseStrictFloat(rawAspect)?.takeIf { it >= 0f }
                            ?: return result.error("invalid_args", "aspect must be a finite non-negative number.", null)
                        )
                    val rawMode = map["mode"]
                    val modeStr = if (rawMode == null) "none" else (
                        rawMode as? String
                            ?: return result.error("invalid_args", "mode must be a string.", null)
                        )
                    val mode = VirtualBackgroundMode.entries.firstOrNull { it.wireName == modeStr }
                        ?: return result.error("invalid_args", "Unsupported virtual background mode.", null)
                    val rawStrength = map["strength"]
                    val strength = if (rawStrength == null) 1f else (
                        parseStrictFloat(rawStrength)?.takeIf { it in 0f..1f }
                            ?: return result.error("invalid_args", "strength must be a finite number in [0.0, 1.0].", null)
                        )
                    ensureProcessor().setVirtualBackgroundTexture(glTex, aspect, mode, strength)
                    result.success(null)
                }
                "setSticker" -> {
                    val map = call.arguments as? Map<*, *>
                        ?: return result.error("invalid_args", "Expected sticker payload.", null)
                    val slot = parseStrictInt(map["slot"])?.takeIf { it in 0..3 }
                        ?: return result.error("invalid_args", "slot must be an integer in [0, 3].", null)
                    val rawSticker = map["sticker"]
                    if (rawSticker != null && rawSticker !is Map<*, *>) {
                        return result.error("invalid_args", "sticker must be a map or null.", null)
                    }
                    val stickerMap = rawSticker as? Map<*, *>
                    val sticker = stickerMap?.let { sm ->
                        val rawEnabled = sm["enabled"]
                        val enabled = if (rawEnabled == null) true else (
                            rawEnabled as? Boolean
                                ?: return result.error("invalid_args", "sticker.enabled must be a boolean.", null)
                            )
                        val rawAnchor = sm["anchor"]
                        val anchorId = if (rawAnchor == null) 0 else (
                            parseStrictInt(rawAnchor)
                                ?: return result.error("invalid_args", "sticker.anchor must be an integer.", null)
                            )
                        val anchor = StickerAnchor.entries.firstOrNull { it.id == anchorId }
                            ?: return result.error("invalid_args", "Unsupported sticker anchor.", null)
                        val rawTex = sm["glTextureId"]
                        val glTexId = if (rawTex == null) 0 else (
                            parseStrictInt(rawTex)?.takeIf { it >= 0 }
                                ?: return result.error("invalid_args", "sticker.glTextureId must be a non-negative integer.", null)
                            )
                        val rawScale = sm["scale"]
                        val scale = if (rawScale == null) 1f else (
                            parseStrictFloat(rawScale)?.takeIf { it > 0f && it <= 10f }
                                ?: return result.error("invalid_args", "sticker.scale must be finite in (0, 10].", null)
                            )
                        val rawOffX = sm["offsetX"]
                        val offsetX = if (rawOffX == null) 0f else (
                            parseStrictFloat(rawOffX)
                                ?: return result.error("invalid_args", "sticker.offsetX must be finite.", null)
                            )
                        val rawOffY = sm["offsetY"]
                        val offsetY = if (rawOffY == null) 0f else (
                            parseStrictFloat(rawOffY)
                                ?: return result.error("invalid_args", "sticker.offsetY must be finite.", null)
                            )
                        val rawRot = sm["rotationRad"]
                        val rotationRad = if (rawRot == null) 0f else (
                            parseStrictFloat(rawRot)
                                ?: return result.error("invalid_args", "sticker.rotationRad must be finite.", null)
                            )
                        val rawOpacity = sm["opacity"]
                        val opacity = if (rawOpacity == null) 1f else (
                            parseStrictFloat(rawOpacity)?.takeIf { it in 0f..1f }
                                ?: return result.error("invalid_args", "sticker.opacity must be finite in [0.0, 1.0].", null)
                            )
                        val rawTexAspect = sm["textureAspect"]
                        val textureAspect = if (rawTexAspect == null) 1f else (
                            parseStrictFloat(rawTexAspect)?.takeIf { it > 0f }
                                ?: return result.error("invalid_args", "sticker.textureAspect must be finite and > 0.", null)
                            )
                        LiveBeautySticker(
                            enabled = enabled,
                            anchor = anchor,
                            glTextureId = glTexId,
                            scale = scale,
                            offsetX = offsetX,
                            offsetY = offsetY,
                            rotationRad = rotationRad,
                            opacity = opacity,
                            textureAspect = textureAspect,
                        )
                    }
                    ensureProcessor().setSticker(slot, sticker)
                    result.success(null)
                }
                "clearStickers" -> {
                    LiveBeautyEngineRegistry.sharedProcessor?.clearStickers()
                    result.success(null)
                }
                "getPerfStats" -> {
                    val st = LiveBeautyEngineRegistry.sharedProcessor?.perfStats()
                    result.success(
                        mapOf(
                            "lastFrameMs" to (st?.lastFrameMs ?: 0f),
                            "emaFrameMs" to (st?.emaFrameMs ?: 0f),
                            "fps" to (st?.fps ?: 0f),
                            "loadLevel" to (st?.loadLevel ?: 0),
                            "facePresence" to (st?.facePresence ?: 0f),
                            "hairShown" to (st?.hairShown ?: 0f),
                            "activePassesMask" to (st?.activePassesMask ?: 0),
                            "frameCount" to (st?.frameCount ?: 0L),
                            "activeFaces" to (st?.activeFaces ?: 0),
                            "resolvedTier" to (st?.resolvedTier ?: 2),
                        ),
                    )
                }
                "dispose" -> {
                    val prev = LiveBeautyEngineRegistry.sharedProcessor
                    LiveBeautyEngineRegistry.sharedProcessor = null
                    prev?.destroy(contextAlive = false)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (e: IllegalArgumentException) {
            result.error("invalid_effects", e.message, null)
        } catch (e: IllegalStateException) {
            result.error("invalid_effects", e.message, null)
        }
    }
}
