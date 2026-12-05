package io.bebebus.livebeauty

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.GLES20.GL_CLAMP_TO_EDGE
import android.opengl.GLES20.GL_LINEAR
import android.opengl.GLES20.GL_TEXTURE0
import android.opengl.GLES20.GL_TEXTURE_2D
import android.opengl.GLES20.GL_TEXTURE_MAG_FILTER
import android.opengl.GLES20.GL_TEXTURE_MIN_FILTER
import android.opengl.GLES20.GL_TEXTURE_WRAP_S
import android.opengl.GLES20.GL_TEXTURE_WRAP_T
import android.opengl.GLES20.glActiveTexture
import android.opengl.GLES20.glBindTexture
import android.opengl.GLES20.glDeleteTextures
import android.opengl.GLES20.glGenTextures
import android.opengl.GLES20.glTexParameteri
import android.opengl.GLUtils

/**
 * 3D AR 直播挂件纹理与参数管理器（对接 C++ `setAr3dAccessory`，支持头姿跟随、弹簧物理与头部遮挡）：
 * - 内置 4 款高清程序化 3D 挂件贴图（甜酷墨镜、毛绒兔耳、星光皇冠、天使光环），零 APK 包体增量；
 * - 实时融合 [FaceExpressionTrigger.Reaction]，随主播微笑/挑眉/张嘴产生弹跳与缩放互动。
 */
internal class ArAccessoryManager {

    private var activeId: String = ACCESSORY_NONE
    private var glTextureId: Int = 0
    private var textureAspect: Float = 1f

    /**
     * GL 线程调用：确保挂件纹理就绪并返回绑定到 C++ 引擎的 [LiveBeautyAr3dAccessory]（关闭时返回 `null`）。
     */
    fun resolve(
        accessoryId: String,
        reaction: FaceExpressionTrigger.Reaction,
    ): LiveBeautyAr3dAccessory? {
        val norm = if (accessoryId in VALID_ACCESSORIES) accessoryId else ACCESSORY_NONE
        if (norm == ACCESSORY_NONE) {
            if (glTextureId != 0) deleteTexture()
            activeId = ACCESSORY_NONE
            return null
        }

        if (norm != activeId || glTextureId == 0) {
            deleteTexture()
            val bmp = renderAccessoryBitmap(norm)
            try {
                glTextureId = uploadBitmap(bmp)
                textureAspect = bmp.width.toFloat() / bmp.height.toFloat()
                activeId = norm
            } finally {
                bmp.recycle()
            }
        }

        val base = specFor(norm) ?: return null
        return LiveBeautyAr3dAccessory(
            enabled = true,
            anchor = base.anchor,
            meshPreset = base.meshPreset,
            glTextureId = glTextureId,
            scale = base.scale * reaction.scaleMultiplier,
            offsetX = base.offsetX,
            offsetY = base.offsetY + reaction.offsetYBoost,
            offsetZ = base.offsetZ,
            opacity = (base.opacity * reaction.opacityBoost).coerceIn(0f, 1f),
            textureAspect = textureAspect,
            springStiffness = base.springStiffness,
            springDamping = base.springDamping,
            headOcclusion = base.headOcclusion,
        )
    }

    fun release(contextAlive: Boolean) {
        activeId = ACCESSORY_NONE
        if (contextAlive) {
            deleteTexture()
        } else {
            glTextureId = 0
        }
    }

    private fun deleteTexture() {
        if (glTextureId != 0) {
            glDeleteTextures(1, intArrayOf(glTextureId), 0)
            glTextureId = 0
        }
    }

    private fun uploadBitmap(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        val tex = ids[0]
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, tex)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        glBindTexture(GL_TEXTURE_2D, 0)
        return tex
    }

    internal data class BaseSpec(
        val anchor: Ar3dAnchor,
        val meshPreset: Ar3dMeshPreset = Ar3dMeshPreset.BILLBOARD_QUAD,
        val scale: Float,
        val offsetX: Float,
        val offsetY: Float,
        val offsetZ: Float,
        val opacity: Float,
        val springStiffness: Float,
        val springDamping: Float,
        val headOcclusion: Boolean,
    )

    companion object {
        const val ACCESSORY_NONE = "none"
        const val ACCESSORY_SUNGLASSES = "sunglasses"
        const val ACCESSORY_BUNNY_EARS = "bunny_ears"
        const val ACCESSORY_STAR_CROWN = "star_crown"
        const val ACCESSORY_ANGEL_HALO = "angel_halo"

        val VALID_ACCESSORIES = setOf(
            ACCESSORY_NONE,
            ACCESSORY_SUNGLASSES,
            ACCESSORY_BUNNY_EARS,
            ACCESSORY_STAR_CROWN,
            ACCESSORY_ANGEL_HALO,
        )

        internal fun specFor(id: String): BaseSpec? = when (id) {
            ACCESSORY_SUNGLASSES -> BaseSpec(
                anchor = Ar3dAnchor.GLASSES_BRIDGE,
                meshPreset = Ar3dMeshPreset.CURVED_GLASSES,
                scale = 1.08f,
                offsetX = 0f,
                offsetY = 0.02f,
                offsetZ = 0.14f,
                opacity = 0.96f,
                springStiffness = 0f,
                springDamping = 0f,
                headOcclusion = true,
            )
            ACCESSORY_BUNNY_EARS -> BaseSpec(
                anchor = Ar3dAnchor.HEAD_CROWN,
                scale = 1.28f,
                offsetX = 0f,
                offsetY = -0.34f,
                offsetZ = 0.02f,
                opacity = 0.98f,
                springStiffness = 22f,
                springDamping = 4.6f,
                headOcclusion = true,
            )
            ACCESSORY_STAR_CROWN -> BaseSpec(
                anchor = Ar3dAnchor.HEAD_CROWN,
                meshPreset = Ar3dMeshPreset.CURVED_TIARA,
                scale = 0.88f,
                offsetX = 0f,
                offsetY = -0.22f,
                offsetZ = 0.06f,
                opacity = 0.98f,
                springStiffness = 28f,
                springDamping = 6.2f,
                headOcclusion = true,
            )
            ACCESSORY_ANGEL_HALO -> BaseSpec(
                anchor = Ar3dAnchor.HEAD_CROWN,
                scale = 1.02f,
                offsetX = 0f,
                offsetY = -0.36f,
                offsetZ = 0.0f,
                opacity = 0.95f,
                springStiffness = 18f,
                springDamping = 3.8f,
                headOcclusion = true,
            )
            else -> null
        }

        private fun renderAccessoryBitmap(id: String): Bitmap = when (id) {
            ACCESSORY_SUNGLASSES -> drawSunglasses()
            ACCESSORY_BUNNY_EARS -> drawBunnyEars()
            ACCESSORY_STAR_CROWN -> drawStarCrown()
            else -> drawAngelHalo()
        }

        private fun drawSunglasses(): Bitmap {
            val w = 512; val h = 256
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 14f
                color = Color.rgb(34, 34, 42)
            }
            val lens = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 50f, 0f, 200f,
                    Color.argb(235, 36, 22, 64),
                    Color.argb(215, 224, 92, 162),
                    Shader.TileMode.CLAMP,
                )
            }
            val glare = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(120, 255, 255, 255)
            }
            val leftRect = RectF(32f, 54f, 228f, 198f)
            val rightRect = RectF(284f, 54f, 480f, 198f)
            c.drawRoundRect(leftRect, 48f, 48f, lens)
            c.drawRoundRect(rightRect, 48f, 48f, lens)
            // 镜面斜光反射条
            val glintL = Path().apply { moveTo(66f, 68f); lineTo(118f, 68f); lineTo(80f, 184f); lineTo(46f, 184f); close() }
            val glintR = Path().apply { moveTo(318f, 68f); lineTo(370f, 68f); lineTo(332f, 184f); lineTo(298f, 184f); close() }
            c.drawPath(glintL, glare)
            c.drawPath(glintR, glare)
            c.drawRoundRect(leftRect, 48f, 48f, frame)
            c.drawRoundRect(rightRect, 48f, 48f, frame)
            // 鼻梁与镜腿连桥
            c.drawArc(RectF(222f, 88f, 290f, 152f), 195f, 150f, false, frame)
            return bmp
        }

        private fun drawBunnyEars(): Bitmap {
            val w = 512; val h = 512
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(252, 248, 250) }
            val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 60f, 0f, 420f,
                    Color.rgb(255, 168, 198),
                    Color.rgb(255, 212, 224),
                    Shader.TileMode.CLAMP,
                )
            }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 8f
                color = Color.argb(180, 226, 200, 212)
            }
            // 左耳微倾
            c.save()
            c.rotate(-14f, 164f, 420f)
            c.drawOval(RectF(96f, 46f, 224f, 430f), outer)
            c.drawOval(RectF(96f, 46f, 224f, 430f), stroke)
            c.drawOval(RectF(126f, 96f, 194f, 396f), inner)
            c.restore()
            // 右耳微倾
            c.save()
            c.rotate(14f, 348f, 420f)
            c.drawOval(RectF(288f, 46f, 416f, 430f), outer)
            c.drawOval(RectF(288f, 46f, 416f, 430f), stroke)
            c.drawOval(RectF(318f, 96f, 386f, 396f), inner)
            c.restore()
            return bmp
        }

        private fun drawStarCrown(): Bitmap {
            val w = 512; val h = 320
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val gold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 40f, 0f, 280f,
                    Color.rgb(255, 232, 138),
                    Color.rgb(218, 152, 42),
                    Shader.TileMode.CLAMP,
                )
            }
            val path = Path().apply {
                moveTo(64f, 260f)
                lineTo(44f, 108f)
                lineTo(156f, 178f)
                lineTo(256f, 54f)
                lineTo(356f, 178f)
                lineTo(468f, 108f)
                lineTo(448f, 260f)
                close()
            }
            c.drawPath(path, gold)
            val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 8f
                color = Color.rgb(255, 248, 212)
            }
            c.drawPath(path, outline)
            val gem = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 102, 168) }
            c.drawCircle(256f, 186f, 20f, gem)
            c.drawCircle(152f, 216f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(120, 224, 255) })
            c.drawCircle(360f, 216f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(120, 224, 255) })
            return bmp
        }

        private fun drawAngelHalo(): Bitmap {
            val w = 512; val h = 220
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val rect = RectF(56f, 52f, 456f, 168f)
            val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 42f
                color = Color.argb(90, 255, 230, 130)
            }
            val mid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 22f
                color = Color.argb(190, 255, 240, 170)
            }
            val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 9f
                color = Color.argb(255, 255, 252, 236)
            }
            c.drawOval(rect, glow)
            c.drawOval(rect, mid)
            c.drawOval(rect, core)
            return bmp
        }
    }
}
