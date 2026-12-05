package io.bebebus.livebeauty

/** 不依赖 Android，可在 JVM 验证渠道输入边界。 */
data class VideoEffectsConfig @JvmOverloads constructor(
    val enabled: Boolean = true,
    val smoothing: Float = 0f,
    val brightness: Float = 0f,
    val filter: String = "none",
    val skinOnly: Boolean = false,
    val sharpness: Float = 0f,
    val saturation: Float = 1f,
    val filterIntensity: Float = 1f,
    val compareOriginal: Boolean = false,
    val faceSlim: Float = 0f,
    val eyeEnlarge: Float = 0f,
    val whiten: Float = 0f,
    val rosy: Float = 0f,
    /** 美体（Android GLES + iOS Metal，需识别到身体）：细腰、丰胸、长腿，0–1。 */
    val waistSlim: Float = 0f,
    val bustEnhance: Float = 0f,
    val legLengthen: Float = 0f,
    /** 美体补充（Android GLES + iOS Metal）：瘦肩、天鹅颈，0–1。 */
    val shoulderSlim: Float = 0f,
    val neckLengthen: Float = 0f,
    /** 更多脸型与 478 点网格微整（Android GLES + iOS Metal，需人脸）：下巴/额头/眼距/眼角/长鼻/嘴型为双向 -1..1，其余 0..1。 */
    val chinShape: Float = 0f,
    val foreheadShape: Float = 0f,
    val noseSlim: Float = 0f,
    val vFace: Float = 0f,
    val faceNarrow: Float = 0f,
    val faceSmall: Float = 0f,
    val cheekboneSlim: Float = 0f,
    val eyeDistance: Float = 0f,
    val eyeCorner: Float = 0f,
    val noseLength: Float = 0f,
    val mouthSize: Float = 0f,
    val mouthSmile: Float = 0f,
    /** 局部修饰（Android GLES + iOS Metal，需人脸）：去黑眼圈、亮眼、白牙，0–1。 */
    val darkCircles: Float = 0f,
    val brightEyes: Float = 0f,
    val teethWhiten: Float = 0f,
    /** 淡化法令纹（Android GLES + iOS Metal，需人脸）：0–1。 */
    val nasolabial: Float = 0f,
    /** 背景虚化（Android GLES + iOS Metal，人像分割）：0–1。 */
    val backgroundBlur: Float = 0f,
    /** LUT 调色（Android GLES + iOS Metal）：512×512 PNG 的 https 地址或内置 asset://luts/<id>.png，空串表示不用；强度 0–1。 */
    val lutUrl: String = "",
    val lutIntensity: Float = 1f,
    /** 质感磨皮微纹理保留与柔光立体打光（Android GLES + iOS Metal，0–1），0 为中性。 */
    val skinTexture: Float = 0f,
    val radiance: Float = 0f,
    /** 实时美妆（Android GLES + iOS Metal，需 478 点人脸网格）：全部强度 0–1，0 为不绘制。 */
    val lipstick: Float = 0f,
    val lipstickColor: String = "rose_bean",
    val lipstickFinish: String = "velvet",
    val blush: Float = 0f,
    val blushStyle: String = "apple",
    val blushColor: String = "peach",
    val eyebrow: Float = 0f,
    val eyebrowStyle: String = "natural",
    val eyebrowColor: String = "dark_brown",
    val eyeshadow: Float = 0f,
    val eyeshadowColor: String = "earth",
    val eyeliner: Float = 0f,
    val aegyoSal: Float = 0f,
    val contour: Float = 0f,
    val highlight: Float = 0f,
    val contactLens: Float = 0f,
    val contactLensStyle: String = "hazel",
    val catchlight: Float = 0f,
    /** 高颅顶 / 蓬松头包脸（Android GLES + iOS Metal，0..1，置于末尾保持位置构造兼容）：外蓬颅顶与上颞发冠且不拉长裸额头。 */
    val cranialTop: Float = 0f,
    /** P1: 3D 真实法线演播室重打光强度（0..1）与风格（natural/studio_softbox/butterfly/rembrandt）。 */
    val relight: Float = 0f,
    val relightStyle: String = "natural",
    /** P1: T 区去油光/抑高光过曝（0..1）。 */
    val oilControl: Float = 0f,
    /** P1: 面颈一体化自然肤色衔接（0..1，严格肤色门控不染衣领）。 */
    val neckTone: Float = 0f,
    /** P1: 美妆环境色温白平衡自适应混合系数（0..1）。 */
    val ambientMakeupBlend: Float = 0.5f,
    /** P2: 实时人像抠像时域防闪烁与 RGB 引导边缘锐化（0..1）。 */
    val matteTemporal: Float = 0.6f,
    /** P3: 多尺度孤立痘印/红斑/色斑自动祛除（0..1，保留毛孔与五官）。 */
    val blemishRemove: Float = 0f,
    /** P4: 芯片分级调度档位（auto/lite/standard/ultra）。 */
    val performanceTier: String = "auto",
    /** 虚拟背景预设（none/studio_warm/cyber_neon/cream_room/minimal_slate/custom）、相册图片路径与融合强度（0..1）。 */
    val virtualBgPreset: String = "none",
    val virtualBgImagePath: String = "",
    val virtualBgStrength: Float = 1f,
    /** 3D AR 挂件（none/sunglasses/bunny_ears/star_crown/angel_halo）与表情联动开关。 */
    val arAccessory: String = "none",
    val arExpressionTrigger: Boolean = true,
    /** 多人同框美颜最大人脸数（1 单人高精度 / 2 双人同框）。 */
    val maxFaces: Int = 1,
    /** v3.4: 实时沙龙染发浓度（0..1）、色号（milk_tea_brown/haze_blue/ash_purple/rose_gold/cool_black/caramel_copper）与天使光圈亮泽（0..1）。 */
    val hairDye: Float = 0f,
    val hairDyeColor: String = "milk_tea_brown",
    val hairShine: Float = 0f,
    /** v3.6: 动态视频虚拟背景路径、演播室绿幕/蓝幕色度抠像与交互手势粒子特效开关。 */
    val virtualBgVideoPath: String = "",
    val chromaKeyEnabled: Boolean = false,
    val chromaKeyColor: String = "green",
    val chromaKeySimilarity: Float = 0.38f,
    val chromaKeySmoothness: Float = 0.12f,
    val chromaKeyDespill: Float = 0.75f,
    val gestureEffects: Boolean = false,
    /** v3.8/v3.9: 电影感氛围后处理（柔光泛光、非压暗胶片颗粒、CIE CAT02 色温/色调与环境光自动白平衡）。 */
    val bloom: Float = 0f,
    val filmGrain: Float = 0f,
    val colorTemp: Float = 0f,
    val colorTint: Float = 0f,
    val autoWhiteBalance: Float = 0f,
    /** v3.10.2 (#10): 优先使用半精度浮点中间缓冲（设为 false 可规避部分 Mali/Adreno FP16 驱动瑕疵）。 */
    val preferHalfFloat: Boolean = true,
) {
    /** 任意一项面部与颅顶网格微整处于非零状态。 */
    fun hasFaceReshape(): Boolean =
        faceSlim > 0f || eyeEnlarge > 0f || vFace > 0f || faceNarrow > 0f || faceSmall > 0f ||
            cheekboneSlim > 0f || chinShape != 0f || foreheadShape != 0f || cranialTop > 0f ||
            eyeDistance != 0f || eyeCorner != 0f || noseSlim > 0f ||
            noseLength != 0f || mouthSize != 0f || mouthSmile > 0f

    /** 任意一项实时美妆处于非零状态。 */
    fun hasMakeup(): Boolean =
        lipstick > 0f || blush > 0f || eyebrow > 0f || eyeshadow > 0f || eyeliner > 0f ||
            aegyoSal > 0f || contour > 0f || highlight > 0f || contactLens > 0f || catchlight > 0f

    companion object {
        val ASSET_LUT_PATTERN = Regex("^asset://luts/[a-z0-9_]{1,32}\\.png$")
        val LIPSTICK_COLORS = setOf("rose_bean", "coral_peach", "cherry_red", "milk_tea", "berry_plum", "orange_soda")
        val LIPSTICK_FINISHES = setOf("velvet", "glossy")
        val BLUSH_STYLES = setOf("apple", "drunk", "under_eye")
        val BLUSH_COLORS = setOf("peach", "rose", "apricot", "berry")
        val EYEBROW_STYLES = setOf("natural", "arched")
        val EYEBROW_COLORS = setOf("dark_brown", "soft_brown", "grey_black")
        val EYESHADOW_COLORS = setOf("earth", "peach_pink", "rose_wine", "champagne")
        val CONTACT_LENS_STYLES = setOf("hazel", "chocolate", "mist_grey", "sakura_pink")
        val RELIGHT_STYLES = setOf("natural", "studio_softbox", "butterfly", "rembrandt")
        val PERFORMANCE_TIERS = setOf("auto", "lite", "standard", "ultra")
        val HAIR_DYE_COLORS = setOf("milk_tea_brown", "haze_blue", "ash_purple", "rose_gold", "cool_black", "caramel_copper")
        val CHROMA_KEY_COLORS = setOf("green", "blue")
        val VIRTUAL_BG_PRESETS = VirtualBackgroundManager.VALID_PRESETS
        val AR_ACCESSORIES = ArAccessoryManager.VALID_ACCESSORIES
        val original = VideoEffectsConfig(false, 0f, 0f, "none")

        fun isValidLutUrl(url: String): Boolean {
            if (url.isEmpty()) return true
            if (url.startsWith("https://")) {
                return LutLoader.isSafeRemoteUrl(url)
            }
            return ASSET_LUT_PATTERN.matches(url)
        }

        /** 校验本地图片/视频虚拟背景路径（与 iOS validConfiguration 严格对齐 #29）。 */
        fun isValidLocalMediaPath(path: String): Boolean {
            if (path.isEmpty()) return true
            if (path.length > 1024) return false
            if (!path.startsWith("/") || path.indexOf('\u0000') >= 0) return false
            return path.split('/').none { it == ".." }
        }

        fun parse(values: Map<*, *>): VideoEffectsConfig {
            val enabled = values["enabled"] as? Boolean ?: error("invalid_effects")
            fun range(key: String, default: Float? = null, minimum: Double = 0.0, maximum: Double = 1.0): Float {
                if (!values.containsKey(key) && default != null) return default
                val value = (values[key] as? Number)?.toDouble() ?: error("invalid_effects")
                require(value.isFinite() && value in minimum..maximum)
                return value.toFloat()
            }
            fun unit(key: String, default: Float? = null, maximum: Double = 1.0): Float =
                range(key, default, 0.0, maximum)
            fun signed(key: String, default: Float = 0f): Float =
                range(key, default, -1.0, 1.0)
            fun flag(key: String): Boolean = if (values.containsKey(key))
                values[key] as? Boolean ?: error("invalid_effects") else false
            fun enumStr(key: String, default: String, allowed: Set<String>): String {
                if (!values.containsKey(key)) return default
                val value = values[key] as? String ?: error("invalid_effects")
                require(value in allowed)
                return value
            }
            val lutUrl = if (values.containsKey("lutUrl")) values["lutUrl"] as? String ?: error("invalid_effects") else ""
            require(isValidLutUrl(lutUrl))
            val filter = values["filter"] as? String ?: error("invalid_effects")
            require(filter in setOf("none", "warm", "cool", "monochrome", "sepia", "rose"))
            return VideoEffectsConfig(enabled, unit("smoothing"), unit("brightness"), filter,
                flag("skinOnly"), unit("sharpness", 0f), unit("saturation", 1f, 2.0),
                unit("filterIntensity", 1f), flag("compareOriginal"),
                unit("faceSlim", 0f), unit("eyeEnlarge", 0f),
                unit("whiten", 0f), unit("rosy", 0f),
                unit("waistSlim", 0f), unit("bustEnhance", 0f), unit("legLengthen", 0f),
                shoulderSlim = unit("shoulderSlim", 0f), neckLengthen = unit("neckLengthen", 0f),
                backgroundBlur = unit("backgroundBlur", 0f),
                chinShape = signed("chinShape"), foreheadShape = signed("foreheadShape"),
                cranialTop = unit("cranialTop", 0f), noseSlim = unit("noseSlim", 0f),
                vFace = unit("vFace", 0f), faceNarrow = unit("faceNarrow", 0f), faceSmall = unit("faceSmall", 0f),
                cheekboneSlim = unit("cheekboneSlim", 0f), eyeDistance = signed("eyeDistance"), eyeCorner = signed("eyeCorner"),
                noseLength = signed("noseLength"), mouthSize = signed("mouthSize"), mouthSmile = unit("mouthSmile", 0f),
                darkCircles = unit("darkCircles", 0f), brightEyes = unit("brightEyes", 0f), teethWhiten = unit("teethWhiten", 0f),
                nasolabial = unit("nasolabial", 0f),
                lutUrl = lutUrl, lutIntensity = unit("lutIntensity", 1f),
                skinTexture = unit("skinTexture", 0f), radiance = unit("radiance", 0f),
                lipstick = unit("lipstick", 0f),
                lipstickColor = enumStr("lipstickColor", "rose_bean", LIPSTICK_COLORS),
                lipstickFinish = enumStr("lipstickFinish", "velvet", LIPSTICK_FINISHES),
                blush = unit("blush", 0f),
                blushStyle = enumStr("blushStyle", "apple", BLUSH_STYLES),
                blushColor = enumStr("blushColor", "peach", BLUSH_COLORS),
                eyebrow = unit("eyebrow", 0f),
                eyebrowStyle = enumStr("eyebrowStyle", "natural", EYEBROW_STYLES),
                eyebrowColor = enumStr("eyebrowColor", "dark_brown", EYEBROW_COLORS),
                eyeshadow = unit("eyeshadow", 0f),
                eyeshadowColor = enumStr("eyeshadowColor", "earth", EYESHADOW_COLORS),
                eyeliner = unit("eyeliner", 0f),
                aegyoSal = unit("aegyoSal", 0f),
                contour = unit("contour", 0f),
                highlight = unit("highlight", 0f),
                contactLens = unit("contactLens", 0f),
                contactLensStyle = enumStr("contactLensStyle", "hazel", CONTACT_LENS_STYLES),
                catchlight = unit("catchlight", 0f),
                relight = unit("relight", 0f),
                relightStyle = enumStr("relightStyle", "natural", RELIGHT_STYLES),
                oilControl = unit("oilControl", 0f),
                neckTone = unit("neckTone", 0f),
                ambientMakeupBlend = unit("ambientMakeupBlend", 0.5f),
                matteTemporal = unit("matteTemporal", 0.6f),
                blemishRemove = unit("blemishRemove", 0f),
                performanceTier = enumStr("performanceTier", "auto", PERFORMANCE_TIERS),
                virtualBgPreset = enumStr("virtualBgPreset", "none", VIRTUAL_BG_PRESETS),
                virtualBgImagePath = if (values.containsKey("virtualBgImagePath")) {
                    val p = values["virtualBgImagePath"] as? String ?: error("invalid_effects")
                    require(isValidLocalMediaPath(p))
                    p
                } else "",
                virtualBgStrength = unit("virtualBgStrength", 1f),
                arAccessory = enumStr("arAccessory", "none", AR_ACCESSORIES),
                arExpressionTrigger = if (values.containsKey("arExpressionTrigger")) {
                    values["arExpressionTrigger"] as? Boolean ?: error("invalid_effects")
                } else true,
                maxFaces = if (values.containsKey("maxFaces")) {
                    val raw = values["maxFaces"] as? Number ?: error("invalid_effects")
                    val d = raw.toDouble()
                    require(d.isFinite() && kotlin.math.floor(d) == d && d >= 1.0 && d <= 2.0)
                    d.toInt()
                } else 1,
                hairDye = unit("hairDye", 0f),
                hairDyeColor = enumStr("hairDyeColor", "milk_tea_brown", HAIR_DYE_COLORS),
                hairShine = unit("hairShine", 0f),
                virtualBgVideoPath = if (values.containsKey("virtualBgVideoPath")) {
                    val p = values["virtualBgVideoPath"] as? String ?: error("invalid_effects")
                    require(isValidLocalMediaPath(p))
                    p
                } else "",
                chromaKeyEnabled = flag("chromaKeyEnabled"),
                chromaKeyColor = enumStr("chromaKeyColor", "green", CHROMA_KEY_COLORS),
                chromaKeySimilarity = range("chromaKeySimilarity", 0.38f, 0.05, 0.95),
                chromaKeySmoothness = range("chromaKeySmoothness", 0.12f, 0.01, 0.80),
                chromaKeyDespill = unit("chromaKeyDespill", 0.75f),
                gestureEffects = flag("gestureEffects"),
                bloom = unit("bloom", 0f),
                filmGrain = unit("filmGrain", 0f),
                colorTemp = signed("colorTemp"),
                colorTint = signed("colorTint"),
                autoWhiteBalance = unit("autoWhiteBalance", 0f),
                preferHalfFloat = if (values.containsKey("preferHalfFloat")) {
                    values["preferHalfFloat"] as? Boolean ?: error("invalid_effects")
                } else true,
            )
        }
    }
}
