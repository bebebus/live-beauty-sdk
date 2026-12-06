#include "gles_device.h"

#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <cstdio>
#include <cstring>
#include <memory>

#include "gles_shaders.h"

namespace livebeauty::rhi::gles {

namespace {

bool hasGlExtension(const char* ext) {
    if (!ext || ext[0] == '\0') return false;
    const char* exts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    if (!exts) return false;
    const size_t len = std::strlen(ext);
    const char* p = exts;
    while ((p = std::strstr(p, ext)) != nullptr) {
        const bool startOk = (p == exts || p[-1] == ' ');
        const bool endOk = (p[len] == '\0' || p[len] == ' ');
        if (startOk && endOk) return true;
        p += len;
    }
    return false;
}

GLuint compileShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    if (!s) return 0;
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        glDeleteShader(s);
        return 0;
    }
    return s;
}

GLuint linkProgram(const char* vSrc, const char* fSrc) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, vSrc);
    if (!vs) return 0;
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fSrc);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

class ScopedDefaultVao {
public:
    explicit ScopedDefaultVao(void (*bindVao)(uint32_t)) : bindVao_(bindVao) {
        if (!bindVao_) return;
        constexpr GLenum kGlVertexArrayBinding = 0x85B5;
        GLint prev = 0;
        glGetIntegerv(kGlVertexArrayBinding, &prev);
        if (prev > 0) {
            prevVao_ = static_cast<uint32_t>(prev);
            bindVao_(0);
        }
    }
    ~ScopedDefaultVao() {
        if (bindVao_ && prevVao_ != 0) bindVao_(prevVao_);
    }
private:
    void (*bindVao_)(uint32_t) = nullptr;
    uint32_t prevVao_ = 0;
};

class ScopedGlesUnpackState {
public:
    ScopedGlesUnpackState(bool isEs3, int wantAlign) : isEs3_(isEs3), wantAlign_(wantAlign) {
        glGetIntegerv(GL_UNPACK_ALIGNMENT, &prevAlign_);
        if (prevAlign_ != wantAlign_) glPixelStorei(GL_UNPACK_ALIGNMENT, wantAlign_);
        if (isEs3_) {
            constexpr GLenum kGlUnpackRowLength = 0x0CF2;
            constexpr GLenum kGlUnpackSkipRows = 0x0CF3;
            constexpr GLenum kGlUnpackSkipPixels = 0x0CF4;
            constexpr GLenum kGlPixelUnpackBuffer = 0x88EC;
            constexpr GLenum kGlPixelUnpackBufferBinding = 0x88EF;
            glGetIntegerv(kGlUnpackRowLength, &prevRowLen_);
            glGetIntegerv(kGlUnpackSkipRows, &prevSkipRows_);
            glGetIntegerv(kGlUnpackSkipPixels, &prevSkipPixels_);
            glGetIntegerv(kGlPixelUnpackBufferBinding, &prevUnpackBuf_);
            if (prevRowLen_ != 0) glPixelStorei(kGlUnpackRowLength, 0);
            if (prevSkipRows_ != 0) glPixelStorei(kGlUnpackSkipRows, 0);
            if (prevSkipPixels_ != 0) glPixelStorei(kGlUnpackSkipPixels, 0);
            if (prevUnpackBuf_ != 0) glBindBuffer(kGlPixelUnpackBuffer, 0);
        }
    }
    ~ScopedGlesUnpackState() {
        if (isEs3_) {
            constexpr GLenum kGlUnpackRowLength = 0x0CF2;
            constexpr GLenum kGlUnpackSkipRows = 0x0CF3;
            constexpr GLenum kGlUnpackSkipPixels = 0x0CF4;
            constexpr GLenum kGlPixelUnpackBuffer = 0x88EC;
            if (prevUnpackBuf_ != 0) glBindBuffer(kGlPixelUnpackBuffer, static_cast<GLuint>(prevUnpackBuf_));
            if (prevSkipPixels_ != 0) glPixelStorei(kGlUnpackSkipPixels, prevSkipPixels_);
            if (prevSkipRows_ != 0) glPixelStorei(kGlUnpackSkipRows, prevSkipRows_);
            if (prevRowLen_ != 0) glPixelStorei(kGlUnpackRowLength, prevRowLen_);
        }
        if (prevAlign_ != wantAlign_) glPixelStorei(GL_UNPACK_ALIGNMENT, prevAlign_);
    }
private:
    bool isEs3_ = false;
    int wantAlign_ = 4;
    GLint prevAlign_ = 4;
    GLint prevRowLen_ = 0;
    GLint prevSkipRows_ = 0;
    GLint prevSkipPixels_ = 0;
    GLint prevUnpackBuf_ = 0;
};

}  // namespace

GlesDevice::GlesDevice() {
    for (auto& pc : programs_) pc.uniLoc.fill(-1);
}

GlesDevice::~GlesDevice() {
    releaseAll(false);
}

void GlesDevice::releaseAll(bool contextAlive) {
    if (contextAlive) {
        for (auto& [id, rt] : rts_) {
            if (!rt.external && rt.fbo) glDeleteFramebuffers(1, &rt.fbo);
        }
        for (auto& [id, tex] : textures_) {
            if (!tex.external && tex.glTex) glDeleteTextures(1, &tex.glTex);
        }
        for (auto& [id, buf] : buffers_) {
            if (buf.glBuf) glDeleteBuffers(1, &buf.glBuf);
        }
        if (quadVbo_) glDeleteBuffers(1, &quadVbo_);
        if (oesProgram_) glDeleteProgram(oesProgram_);
        for (auto& pc : programs_) {
            if (pc.program) glDeleteProgram(pc.program);
        }
        if (timerQuerySupported_ && fnDeleteQueries_) {
            fnDeleteQueries_(kTimerRingSize, timerQueries_.data());
        }
    }
    rts_.clear();
    textures_.clear();
    buffers_.clear();
    quadVbo_ = 0;
    passValid_ = false;
    oesProgram_ = 0;
    oesAttrPos_ = oesAttrUv_ = oesUniTex_ = oesUniMat_ = -1;
    oesRt_ = kInvalidRenderTarget;
    oesW_ = oesH_ = 0;
    halfFloatMode_ = 0;
    extProbed_ = false;
    isEs3_ = false;
    fnInvalidateFramebuffer_ = nullptr;
    fnDiscardFramebuffer_ = nullptr;
    fnBindVertexArray_ = nullptr;
    fnGenQueries_ = nullptr;
    fnDeleteQueries_ = nullptr;
    fnBeginQuery_ = nullptr;
    fnEndQuery_ = nullptr;
    fnGetQueryObjectuiv_ = nullptr;
    fnGetQueryObjectui64v_ = nullptr;
    timerQuerySupported_ = false;
    timerQueries_.fill(0);
    timerPending_.fill(false);
    timerSlot_ = 0;
    timerActive_ = false;
    lastGpuFrameTimeNs_ = 0;
    for (auto& pc : programs_) {
        pc = ProgramCache{};
        pc.uniLoc.fill(-1);
    }
}

void GlesDevice::eraseStaleExternalTexture(uint32_t glTex) {
    if (glTex == 0) return;
    for (auto it = textures_.begin(); it != textures_.end(); ) {
        if (it->second.external && it->second.glTex == glTex) {
            it = textures_.erase(it);
        } else {
            ++it;
        }
    }
}

void GlesDevice::eraseStaleExternalFramebuffer(uint32_t fbo) {
    if (fbo == 0) return;
    for (auto it = rts_.begin(); it != rts_.end(); ) {
        if (it->second.external && it->second.fbo == fbo) {
            it = rts_.erase(it);
        } else {
            ++it;
        }
    }
}

TextureId GlesDevice::wrapExternalTexture(uint32_t glTexId, bool persistent) {
    if (glTexId == 0) return kInvalidTexture;
    // v3.9.13 (#13) + v3.9.16 (#19) + v3.10.2 (#1) + v3.10.3 (#1): Prefer active internal TextureId on GL name reuse;
    // reference-count persistent asset wrappers (pinCount) so shared slots never unpin prematurely, and LRU-evict transient ones.
    for (const auto& [id, rec] : textures_) {
        if (!rec.external && rec.glTex == glTexId) return id;
    }
    size_t transientCount = 0;
    TextureId lruVictim = kInvalidTexture;
    uint64_t lruMinTick = UINT64_MAX;
    for (auto& [id, rec] : textures_) {
        if (rec.external) {
            if (rec.glTex == glTexId) {
                if (persistent) ++rec.pinCount;
                rec.lastUseTick = ++lruTick_;
                return id;
            }
            if (rec.pinCount == 0u) {
                ++transientCount;
                if (lruVictim == kInvalidTexture || rec.lastUseTick < lruMinTick) {
                    lruVictim = id;
                    lruMinTick = rec.lastUseTick;
                }
            }
        }
    }
    if (!persistent && transientCount >= 128 && lruVictim != kInvalidTexture) {
        textures_.erase(lruVictim);
    }
    const TextureId id = nextId_++;
    textures_[id] = TexRecord{glTexId, true, persistent ? 1u : 0u, ++lruTick_};
    return id;
}

void GlesDevice::unpinExternalTexture(TextureId tex) {
    auto it = textures_.find(tex);
    if (it != textures_.end() && it->second.external && it->second.pinCount > 0u) {
        --it->second.pinCount;
    }
}

uint32_t GlesDevice::unwrapGlTexture(TextureId tex) const {
    auto it = textures_.find(tex);
    if (it == textures_.end()) return 0u;
    it->second.lastUseTick = ++lruTick_;
    return it->second.glTex;
}

RenderTargetId GlesDevice::wrapExternalFramebuffer(uint32_t glFboId, int width, int height) {
    size_t extCount = 0;
    RenderTargetId lruVictim = kInvalidRenderTarget;
    uint64_t lruMinTick = UINT64_MAX;
    for (auto& [id, rec] : rts_) {
        if (rec.external) {
            if (rec.fbo == glFboId) {
                rec.width = width;
                rec.height = height;
                rec.lastUseTick = ++lruTick_;
                return id;
            }
            ++extCount;
            if (lruVictim == kInvalidRenderTarget || rec.lastUseTick < lruMinTick) {
                lruVictim = id;
                lruMinTick = rec.lastUseTick;
            }
        }
    }
    if (extCount >= 32 && lruVictim != kInvalidRenderTarget) {
        rts_.erase(lruVictim);
    }
    const RenderTargetId id = nextId_++;
    rts_[id] = RtRecord{glFboId, kInvalidTexture, width, height, true, ++lruTick_};
    return id;
}

TextureId GlesDevice::convertOesTo2D(uint32_t oesTexId, int width, int height, const float* stMatrix16) {
    if (oesTexId == 0 || width <= 0 || height <= 0) return kInvalidTexture;
    if (oesProgram_ == 0) {
        static const char* kOesVert = R"(
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
uniform mat4 uTexMatrix;
varying vec2 vTextureCoord;
void main() {
    gl_Position = aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
)";
        static const char* kOesFrag = R"(
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vTextureCoord;
uniform samplerExternalOES uTex0;
void main() {
    gl_FragColor = texture2D(uTex0, vTextureCoord);
}
)";
        oesProgram_ = linkProgram(kOesVert, kOesFrag);
        if (oesProgram_ == 0) return kInvalidTexture;
        oesAttrPos_ = glGetAttribLocation(oesProgram_, "aPosition");
        oesAttrUv_ = glGetAttribLocation(oesProgram_, "aTextureCoord");
        oesUniTex_ = glGetUniformLocation(oesProgram_, "uTex0");
        oesUniMat_ = glGetUniformLocation(oesProgram_, "uTexMatrix");
    }
    if (oesRt_ == kInvalidRenderTarget || oesW_ != width || oesH_ != height) {
        if (oesRt_ != kInvalidRenderTarget) destroyRenderTarget(oesRt_);
        oesRt_ = createRenderTarget(width, height, TextureFormat::kRgba8);
        if (oesRt_ == kInvalidRenderTarget) {
            oesW_ = oesH_ = 0;
            return kInvalidTexture;
        }
        oesW_ = width;
        oesH_ = height;
    }
    static constexpr float kIdentity16[16] = {
        1, 0, 0, 0,
        0, 1, 0, 0,
        0, 0, 1, 0,
        0, 0, 0, 1,
    };
    const float* mat = stMatrix16 ? stMatrix16 : kIdentity16;
    ensureExtensionsProbed();

    // v3.9.13 (#13): Snapshot and restore host GL state around OES->2D conversion so shared EGL
    // hosts (CameraX / RTC / custom renderers) do not suffer state corruption.
    GLint prevFbo = 0;
    GLint prevViewport[4] = {0, 0, 0, 0};
    GLint prevProgram = 0;
    GLint prevActiveTex = GL_TEXTURE0;
    GLint prevTex2d0 = 0;
    GLint prevTexOes0 = 0;
    GLint prevArrayBuf = 0;
    GLint prevElemBuf = 0;
    GLint prevFrontFace = GL_CCW;
    GLboolean prevColorMask[4] = {GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE};
    constexpr GLenum kGlTextureBindingExternalOes = 0x8D67;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFbo);
    glGetIntegerv(GL_VIEWPORT, prevViewport);
    glGetIntegerv(GL_CURRENT_PROGRAM, &prevProgram);
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActiveTex);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &prevArrayBuf);
    glGetIntegerv(GL_ELEMENT_ARRAY_BUFFER_BINDING, &prevElemBuf);
    glGetIntegerv(GL_FRONT_FACE, &prevFrontFace);
    glGetBooleanv(GL_COLOR_WRITEMASK, prevColorMask);
    const GLboolean prevBlend = glIsEnabled(GL_BLEND);
    const GLboolean prevCull = glIsEnabled(GL_CULL_FACE);
    const GLboolean prevDepth = glIsEnabled(GL_DEPTH_TEST);
    const GLboolean prevScissor = glIsEnabled(GL_SCISSOR_TEST);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex2d0);
    glGetIntegerv(kGlTextureBindingExternalOes, &prevTexOes0);

    {
        ScopedDefaultVao vaoGuard(fnBindVertexArray_);
        if (ensureQuadVbo()) {
            beginPass(oesRt_, width, height, false, {});
            if (passValid_) {
                glDisable(GL_BLEND);
                glDisable(GL_CULL_FACE);
                glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                glUseProgram(oesProgram_);
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexId);
                if (oesUniTex_ >= 0) glUniform1i(oesUniTex_, 0);
                if (oesUniMat_ >= 0) glUniformMatrix4fv(oesUniMat_, 1, GL_FALSE, mat);
                glBindBuffer(GL_ARRAY_BUFFER, quadVbo_);
                if (oesAttrPos_ >= 0) {
                    glEnableVertexAttribArray(oesAttrPos_);
                    glVertexAttribPointer(oesAttrPos_, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(0));
                }
                if (oesAttrUv_ >= 0) {
                    glEnableVertexAttribArray(oesAttrUv_);
                    glVertexAttribPointer(oesAttrUv_, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float),
                                          reinterpret_cast<const void*>(2 * sizeof(float)));
                }
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                if (oesAttrPos_ >= 0) glDisableVertexAttribArray(oesAttrPos_);
                if (oesAttrUv_ >= 0) glDisableVertexAttribArray(oesAttrUv_);
                endPass();
            }
        }
    }

    glBindFramebuffer(GL_FRAMEBUFFER, static_cast<GLuint>(prevFbo));
    glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
    glUseProgram(static_cast<GLuint>(prevProgram));
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, static_cast<GLuint>(prevTexOes0));
    glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(prevTex2d0));
    glActiveTexture(static_cast<GLenum>(prevActiveTex));
    glBindBuffer(GL_ARRAY_BUFFER, static_cast<GLuint>(prevArrayBuf));
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, static_cast<GLuint>(prevElemBuf));
    glFrontFace(static_cast<GLenum>(prevFrontFace));
    glColorMask(prevColorMask[0], prevColorMask[1], prevColorMask[2], prevColorMask[3]);
    if (prevBlend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
    if (prevCull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
    if (prevDepth) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
    if (prevScissor) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
    return (quadVbo_ != 0) ? textureOf(oesRt_) : kInvalidTexture;
}

RenderTargetId GlesDevice::createRenderTarget(int width, int height, TextureFormat format) {
    if (width <= 0 || height <= 0) return kInvalidRenderTarget;
    GLint prevActiveTex = GL_TEXTURE0;
    GLint prevTex2d = 0;
    GLint prevFbo = 0;
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActiveTex);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex2d);
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFbo);
    auto restoreBindings = [&]() {
        glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(prevTex2d));
        glActiveTexture(static_cast<GLenum>(prevActiveTex));
        glBindFramebuffer(GL_FRAMEBUFFER, static_cast<GLuint>(prevFbo));
    };
    if (format == TextureFormat::kRgba16f) {
        while (glGetError() != GL_NO_ERROR) {}
        GLuint glTex = 0;
        glGenTextures(1, &glTex);
        if (glTex == 0) {
            restoreBindings();
            return kInvalidRenderTarget;
        }
        GLuint fbo = 0;
        glGenFramebuffers(1, &fbo);
        if (fbo == 0) {
            glDeleteTextures(1, &glTex);
            restoreBindings();
            return kInvalidRenderTarget;
        }
        glBindTexture(GL_TEXTURE_2D, glTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);

        constexpr GLint kGlRgba16f = 0x881A;
        constexpr GLenum kGlHalfFloat = 0x140B;
        constexpr GLenum kGlHalfFloatOes = 0x8D61;

        // v3.10.5 (#10): Unbind any host GL_PIXEL_UNPACK_BUFFER before nullptr glTexImage2D storage allocation.
        ensureExtensionsProbed();
        ScopedGlesUnpackState unpackGuard(isEs3_, 4);
        bool ok = false;
        if (halfFloatMode_ == 0 || halfFloatMode_ == 1) {
            // 1. Try GLES 3.0 sized GL_RGBA16F (0x881A) + GL_HALF_FLOAT (0x140B)
            glTexImage2D(GL_TEXTURE_2D, 0, kGlRgba16f, width, height, 0, GL_RGBA, kGlHalfFloat, nullptr);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glTex, 0);
            ok = (glGetError() == GL_NO_ERROR) &&
                 (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
            if (ok) halfFloatMode_ = 1;
        }

        if (!ok && (halfFloatMode_ == 0 || halfFloatMode_ == 2)) {
            // 2. Try GLES 2.0 OES_texture_half_float_linear + EXT_color_buffer_half_float (0x8D61).
            // Require GL_OES_texture_half_float_linear explicitly: without it, GL_LINEAR makes OES FP16
            // textures incomplete (black sampling) even when glCheckFramebufferStatus succeeds.
            if (halfFloatMode_ == 2 || hasGlExtension("GL_OES_texture_half_float_linear")) {
                while (glGetError() != GL_NO_ERROR) {}
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, kGlHalfFloatOes, nullptr);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glTex, 0);
                ok = (glGetError() == GL_NO_ERROR) &&
                     (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
                if (ok) halfFloatMode_ = 2;
            }
        }

        // 3. Graceful fallback to RGBA8 if driver lacks renderable + linearly filterable FP16 FBO support
        if (!ok) {
            while (glGetError() != GL_NO_ERROR) {}
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glTex, 0);
            ok = (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
            if (ok) halfFloatMode_ = 3;
        }

        restoreBindings();
        if (!ok || glTex == 0 || fbo == 0) {
            if (fbo) glDeleteFramebuffers(1, &fbo);
            if (glTex) glDeleteTextures(1, &glTex);
            return kInvalidRenderTarget;
        }
        eraseStaleExternalTexture(glTex);
        eraseStaleExternalFramebuffer(fbo);
        const TextureId texId = nextId_++;
        textures_[texId] = TexRecord{glTex, false};
        const RenderTargetId rtId = nextId_++;
        rts_[rtId] = RtRecord{fbo, texId, width, height, false};
        return rtId;
    }

    const TextureId texId = createTexture2D(width, height, format, nullptr);
    if (texId == kInvalidTexture) {
        restoreBindings();
        return kInvalidRenderTarget;
    }
    GLuint fbo = 0;
    glGenFramebuffers(1, &fbo);
    if (fbo == 0) {
        restoreBindings();
        destroyTexture(texId);
        return kInvalidRenderTarget;
    }
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, unwrapGlTexture(texId), 0);
    const bool complete = (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    restoreBindings();
    if (!complete) {
        if (fbo) glDeleteFramebuffers(1, &fbo);
        destroyTexture(texId);
        return kInvalidRenderTarget;
    }
    eraseStaleExternalFramebuffer(fbo);
    const RenderTargetId rtId = nextId_++;
    rts_[rtId] = RtRecord{fbo, texId, width, height, false};
    return rtId;
}

void GlesDevice::destroyRenderTarget(RenderTargetId rt) {
    auto it = rts_.find(rt);
    if (it == rts_.end()) return;
    if (!it->second.external) {
        if (it->second.fbo) glDeleteFramebuffers(1, &it->second.fbo);
        destroyTexture(it->second.texId);
    }
    rts_.erase(it);
}

TextureId GlesDevice::textureOf(RenderTargetId rt) const {
    auto it = rts_.find(rt);
    return (it != rts_.end()) ? it->second.texId : kInvalidTexture;
}

TextureId GlesDevice::createTexture2D(int width, int height, TextureFormat format, const uint8_t* pixels) {
    if (width <= 0 || height <= 0) return kInvalidTexture;
    GLint prevActiveTex = GL_TEXTURE0;
    GLint prevTex2d = 0;
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActiveTex);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex2d);
    GLuint glTex = 0;
    glGenTextures(1, &glTex);
    if (glTex == 0) {
        glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(prevTex2d));
        glActiveTexture(static_cast<GLenum>(prevActiveTex));
        return kInvalidTexture;
    }
    glBindTexture(GL_TEXTURE_2D, glTex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    // v3.10.5 (#10): Unconditionally guard unpack state (including GL_PIXEL_UNPACK_BUFFER=0) even when pixels == nullptr.
    ensureExtensionsProbed();
    {
        ScopedGlesUnpackState unpackGuard(isEs3_, (format == TextureFormat::kR8) ? 1 : 4);
        if (format == TextureFormat::kRgba16f) {
            constexpr GLint kGlRgba16f = 0x881A;
            constexpr GLenum kGlHalfFloat = 0x140B;
            glTexImage2D(GL_TEXTURE_2D, 0, kGlRgba16f, width, height, 0, GL_RGBA, kGlHalfFloat, pixels);
        } else {
            const GLenum glFmt = (format == TextureFormat::kR8) ? GL_LUMINANCE : GL_RGBA;
            glTexImage2D(GL_TEXTURE_2D, 0, static_cast<GLint>(glFmt), width, height, 0, glFmt, GL_UNSIGNED_BYTE, pixels);
        }
    }
    glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(prevTex2d));
    glActiveTexture(static_cast<GLenum>(prevActiveTex));
    eraseStaleExternalTexture(glTex);
    const TextureId id = nextId_++;
    textures_[id] = TexRecord{glTex, false};
    return id;
}

void GlesDevice::updateTexture2D(TextureId tex, int width, int height, TextureFormat format, const uint8_t* pixels) {
    const uint32_t glTex = unwrapGlTexture(tex);
    if (!glTex || !pixels || width <= 0 || height <= 0) return;
    GLint prevActiveTex = GL_TEXTURE0;
    GLint prevTex2d = 0;
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActiveTex);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex2d);
    glBindTexture(GL_TEXTURE_2D, glTex);
    ensureExtensionsProbed();
    {
        ScopedGlesUnpackState unpackGuard(isEs3_, (format == TextureFormat::kR8) ? 1 : 4);
        if (format == TextureFormat::kRgba16f) {
            constexpr GLenum kGlHalfFloat = 0x140B;
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, kGlHalfFloat, pixels);
        } else {
            const GLenum glFmt = (format == TextureFormat::kR8) ? GL_LUMINANCE : GL_RGBA;
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, glFmt, GL_UNSIGNED_BYTE, pixels);
        }
    }
    glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(prevTex2d));
    glActiveTexture(static_cast<GLenum>(prevActiveTex));
}

void GlesDevice::destroyTexture(TextureId tex) {
    auto it = textures_.find(tex);
    if (it == textures_.end()) return;
    if (!it->second.external && it->second.glTex) glDeleteTextures(1, &it->second.glTex);
    textures_.erase(it);
}

BufferId GlesDevice::createDynamicVertexBuffer(size_t byteSize) {
    GLuint vbo = 0;
    glGenBuffers(1, &vbo);
    if (vbo == 0) return kInvalidBuffer;
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(byteSize), nullptr, GL_DYNAMIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    const BufferId id = nextId_++;
    buffers_[id] = BufRecord{vbo, false};
    return id;
}

void GlesDevice::updateVertexBuffer(BufferId buf, const void* data, size_t byteSize) {
    auto it = buffers_.find(buf);
    if (it == buffers_.end() || !data) return;
    glBindBuffer(GL_ARRAY_BUFFER, it->second.glBuf);
    glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(byteSize), data, GL_DYNAMIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
}

BufferId GlesDevice::createStaticIndexBuffer(const uint16_t* indices, size_t count) {
    ensureExtensionsProbed();
    ScopedDefaultVao vaoGuard(fnBindVertexArray_);
    GLuint ibo = 0;
    glGenBuffers(1, &ibo);
    if (ibo == 0) return kInvalidBuffer;
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, static_cast<GLsizeiptr>(count * sizeof(uint16_t)), indices, GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
    const BufferId id = nextId_++;
    buffers_[id] = BufRecord{ibo, true};
    return id;
}

void GlesDevice::destroyBuffer(BufferId buf) {
    auto it = buffers_.find(buf);
    if (it == buffers_.end()) return;
    if (it->second.glBuf) glDeleteBuffers(1, &it->second.glBuf);
    buffers_.erase(it);
}

bool GlesDevice::ensureQuadVbo() {
    if (quadVbo_ != 0) return true;
    static constexpr float kQuad[16] = {
        -1.0f, -1.0f, 0.0f, 0.0f,
         1.0f, -1.0f, 1.0f, 0.0f,
        -1.0f,  1.0f, 0.0f, 1.0f,
         1.0f,  1.0f, 1.0f, 1.0f,
    };
    glGenBuffers(1, &quadVbo_);
    if (quadVbo_ == 0) return false;
    glBindBuffer(GL_ARRAY_BUFFER, quadVbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuad), kQuad, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    return true;
}

const GlesDevice::ProgramCache& GlesDevice::ensureProgram(ShaderId id) {
    auto& pc = programs_[static_cast<size_t>(id)];
    if (pc.program != 0) return pc;
    const auto pair = getShaderSources(id);
    pc.program = linkProgram(pair.vertexSrc, pair.fragmentSrc);
    if (pc.program == 0) return pc;
    pc.attr0 = glGetAttribLocation(pc.program, "aPosition");
    if (id == ShaderId::kSkinMask) {
        pc.attr1 = glGetAttribLocation(pc.program, "aMaskWeights");
    } else if (id == ShaderId::kRetouchSkin || id == ShaderId::kRetouchEyeTeeth || id == ShaderId::kParticleBurst) {
        pc.attr1 = glGetAttribLocation(pc.program, "aSrcCoord");
        pc.attr2 = glGetAttribLocation(pc.program, "aRetouchAttr");
    } else if (id == ShaderId::kMakeupLayer || id == ShaderId::kMakeupLip || id == ShaderId::kMakeupIris) {
        pc.attr1 = glGetAttribLocation(pc.program, "aScreenUv");
        pc.attr2 = glGetAttribLocation(pc.program, "aMakeupUv");
    } else if (id == ShaderId::kHeadDepthShell || id == ShaderId::kAr3dMesh) {
        pc.attr1 = glGetAttribLocation(pc.program, "aTextureCoord");
        pc.attr2 = glGetAttribLocation(pc.program, "aDepth");
    } else {
        pc.attr1 = glGetAttribLocation(pc.program, "aTextureCoord");
    }
    char name[16];
    for (int i = 0; i < 4; ++i) {
        std::snprintf(name, sizeof(name), "uTex%d", i);
        pc.texLoc[i] = glGetUniformLocation(pc.program, name);
    }
    for (int i = 0; i < 16; ++i) {
        std::snprintf(name, sizeof(name), "uU%d", i);
        pc.uniLoc[i] = glGetUniformLocation(pc.program, name);
    }
    return pc;
}

void GlesDevice::ensureExtensionsProbed() {
    if (extProbed_) return;
    extProbed_ = true;
    const char* ver = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    isEs3_ = ver && (std::strstr(ver, "OpenGL ES 3.") != nullptr);
    if (isEs3_) {
        fnInvalidateFramebuffer_ = reinterpret_cast<FnInvalidateFramebuffer>(
            eglGetProcAddress("glInvalidateFramebuffer"));
        fnBindVertexArray_ = reinterpret_cast<FnBindVertexArray>(
            eglGetProcAddress("glBindVertexArray"));
    }
    if (!fnInvalidateFramebuffer_ && hasGlExtension("GL_EXT_discard_framebuffer")) {
        fnDiscardFramebuffer_ = reinterpret_cast<FnInvalidateFramebuffer>(
            eglGetProcAddress("glDiscardFramebufferEXT"));
    }
    if (hasGlExtension("GL_EXT_disjoint_timer_query")) {
        fnGenQueries_ = reinterpret_cast<FnGenQueries>(eglGetProcAddress("glGenQueriesEXT"));
        fnDeleteQueries_ = reinterpret_cast<FnDeleteQueries>(eglGetProcAddress("glDeleteQueriesEXT"));
        fnBeginQuery_ = reinterpret_cast<FnBeginQuery>(eglGetProcAddress("glBeginQueryEXT"));
        fnEndQuery_ = reinterpret_cast<FnEndQuery>(eglGetProcAddress("glEndQueryEXT"));
        fnGetQueryObjectuiv_ = reinterpret_cast<FnGetQueryObjectuiv>(eglGetProcAddress("glGetQueryObjectuivEXT"));
        fnGetQueryObjectui64v_ = reinterpret_cast<FnGetQueryObjectui64v>(eglGetProcAddress("glGetQueryObjectui64vEXT"));
        if (fnGenQueries_ && fnDeleteQueries_ && fnBeginQuery_ && fnEndQuery_ &&
            fnGetQueryObjectuiv_ && fnGetQueryObjectui64v_) {
            fnGenQueries_(kTimerRingSize, timerQueries_.data());
            timerQuerySupported_ = (timerQueries_[0] != 0);
        }
    }
}

void GlesDevice::prewarmShader(ShaderId shader) {
    if (static_cast<size_t>(shader) < static_cast<size_t>(ShaderId::kCount)) {
        (void)ensureProgram(shader);
    }
}

void GlesDevice::beginFrameGpuTimer() {
    ensureExtensionsProbed();
    frameGpuWorkEncoded_ = false;
    if (!timerQuerySupported_) return;
    constexpr uint32_t kGlTimeElapsedExt = 0x88BF;
    constexpr uint32_t kGlQueryResultAvailableExt = 0x8867;
    constexpr uint32_t kGlQueryResultExt = 0x8866;
    constexpr uint32_t kGlGpuDisjointExt = 0x8FBB;
    // Harvest oldest pending query (non-blocking)
    if (timerPending_[timerSlot_]) {
        uint32_t avail = 0;
        fnGetQueryObjectuiv_(timerQueries_[timerSlot_], kGlQueryResultAvailableExt, &avail);
        if (avail) {
            GLint disjoint = 0;
            glGetIntegerv(kGlGpuDisjointExt, &disjoint);
            uint64_t elapsedNs = 0;
            fnGetQueryObjectui64v_(timerQueries_[timerSlot_], kGlQueryResultExt, &elapsedNs);
            if (!disjoint && elapsedNs < 500000000ULL) {
                lastGpuFrameTimeNs_ = static_cast<int64_t>(elapsedNs);
            }
            timerPending_[timerSlot_] = false;
        }
    }
    if (!timerPending_[timerSlot_]) {
        fnBeginQuery_(kGlTimeElapsedExt, timerQueries_[timerSlot_]);
        timerActive_ = true;
    }
}

void GlesDevice::endFrameGpuTimer() {
    if (!frameGpuWorkEncoded_) {
        // v3.9.11 (#35): Zero-draw passthrough frames reset reported GPU frame time immediately
        // instead of holding stale telemetry from the last active beauty frame.
        lastGpuFrameTimeNs_ = 0;
    }
    if (!timerActive_ || !timerQuerySupported_) return;
    constexpr uint32_t kGlTimeElapsedExt = 0x88BF;
    fnEndQuery_(kGlTimeElapsedExt);
    timerActive_ = false;
    timerPending_[timerSlot_] = true;
    timerSlot_ = (timerSlot_ + 1) % kTimerRingSize;
}

void GlesDevice::beginPass(RenderTargetId rt, int viewportW, int viewportH, LoadOp loadOp, const Vec4& clearColor) {
    ensureExtensionsProbed();
    auto it = rts_.find(rt);
    if (it == rts_.end() || viewportW <= 0 || viewportH <= 0) {
        // v3.9.15 (#1): Never fall back to host default FBO 0 when a render target failed allocation.
        passValid_ = false;
        return;
    }
    passValid_ = true;
    frameGpuWorkEncoded_ = true;
    it->second.lastUseTick = ++lruTick_;
    const uint32_t fbo = it->second.fbo;
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glViewport(0, 0, viewportW, viewportH);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);
    if (loadOp == LoadOp::kClear) {
        glClearColor(clearColor.x, clearColor.y, clearColor.z, clearColor.w);
        glClear(GL_COLOR_BUFFER_BIT);
    } else if (loadOp == LoadOp::kDontCare) {
        // TBDR tile-load discard: use glInvalidateFramebuffer (ES3) or glDiscardFramebufferEXT (ES2).
        // Never fall back to glClear here (on IMR / older drivers glClear triggers a full-screen write).
        constexpr uint32_t kGlColorExt = 0x1800;
        const uint32_t att = (fbo != 0u) ? static_cast<uint32_t>(GL_COLOR_ATTACHMENT0) : kGlColorExt;
        if (fnInvalidateFramebuffer_) {
            fnInvalidateFramebuffer_(GL_FRAMEBUFFER, 1, &att);
        } else if (fnDiscardFramebuffer_) {
            fnDiscardFramebuffer_(GL_FRAMEBUFFER, 1, &att);
        }
    }
}

void GlesDevice::applyStateAndUniforms(
    const ProgramCache& pc, const RenderState& state,
    const TextureBindings& textures, const UniformBlock& uniforms) {
    if (state.blendEnable) {
        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
    } else {
        glDisable(GL_BLEND);
    }
    if (state.cullBack) {
        glEnable(GL_CULL_FACE);
        glFrontFace(state.frontFaceCw ? GL_CW : GL_CCW);
        glCullFace(GL_BACK);
    } else {
        glDisable(GL_CULL_FACE);
        glFrontFace(GL_CCW);
    }
    glColorMask(!state.colorMaskAlphaOnly, !state.colorMaskAlphaOnly, !state.colorMaskAlphaOnly, GL_TRUE);

    glUseProgram(pc.program);
    for (int i = 0; i < textures.count; ++i) {
        if (pc.texLoc[i] >= 0 && textures.slots[i] != kInvalidTexture) {
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, unwrapGlTexture(textures.slots[i]));
            glUniform1i(pc.texLoc[i], i);
        }
    }
    for (int i = 0; i < uniforms.count; ++i) {
        if (pc.uniLoc[i] >= 0) {
            const auto& v = uniforms.v[i];
            glUniform4f(pc.uniLoc[i], v.x, v.y, v.z, v.w);
        }
    }
}

void GlesDevice::restoreSharedState() {
    glDisable(GL_CULL_FACE);
    glFrontFace(GL_CCW);
    glDisable(GL_BLEND);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
    // Unbind all 4 sampler units so no FBO color attachment stays bound on another unit in subsequent passes.
    for (int i = 3; i >= 0; --i) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(GL_TEXTURE_2D, 0);
    }
}

void GlesDevice::drawFullScreenQuad(
    ShaderId shader, const RenderState& state,
    const TextureBindings& textures, const UniformBlock& uniforms) {
    if (!passValid_) return;
    ensureExtensionsProbed();
    ScopedDefaultVao vaoGuard(fnBindVertexArray_);
    const auto& pc = ensureProgram(shader);
    if (!pc.program || !ensureQuadVbo()) return;
    applyStateAndUniforms(pc, state, textures, uniforms);

    glBindBuffer(GL_ARRAY_BUFFER, quadVbo_);
    if (pc.attr0 >= 0) {
        glEnableVertexAttribArray(pc.attr0);
        glVertexAttribPointer(pc.attr0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(0));
    }
    if (pc.attr1 >= 0) {
        glEnableVertexAttribArray(pc.attr1);
        glVertexAttribPointer(pc.attr1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float),
                              reinterpret_cast<const void*>(2 * sizeof(float)));
    }
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (pc.attr0 >= 0) glDisableVertexAttribArray(pc.attr0);
    if (pc.attr1 >= 0) glDisableVertexAttribArray(pc.attr1);
    restoreSharedState();
}

void GlesDevice::drawIndexed(
    ShaderId shader, const RenderState& state,
    BufferId vertexBuffer, BufferId indexBuffer,
    int indexOffset, int indexCount, VertexLayout layout,
    const TextureBindings& textures, const UniformBlock& uniforms) {
    if (!passValid_ || indexCount <= 0 || indexOffset < 0) return;
    ensureExtensionsProbed();
    ScopedDefaultVao vaoGuard(fnBindVertexArray_);
    const auto& pc = ensureProgram(shader);
    auto vbIt = buffers_.find(vertexBuffer);
    auto ibIt = buffers_.find(indexBuffer);
    if (!pc.program || vbIt == buffers_.end() || ibIt == buffers_.end()) return;

    applyStateAndUniforms(pc, state, textures, uniforms);
    glBindBuffer(GL_ARRAY_BUFFER, vbIt->second.glBuf);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibIt->second.glBuf);

    auto bindAttr = [](int loc, int comps, int strideFloats, int offsetFloats) {
        if (loc >= 0) {
            glEnableVertexAttribArray(loc);
            glVertexAttribPointer(
                loc, comps, GL_FLOAT, GL_FALSE,
                strideFloats * static_cast<int>(sizeof(float)),
                reinterpret_cast<const void*>(static_cast<uintptr_t>(offsetFloats) * sizeof(float)));
        }
    };
    switch (layout) {
        case VertexLayout::kMeshPos2Uv2:
        case VertexLayout::kQuadPos2Uv2:
            bindAttr(pc.attr0, 2, 4, 0);
            bindAttr(pc.attr1, 2, 4, 2);
            break;
        case VertexLayout::kSkinMaskPos2W3:
            bindAttr(pc.attr0, 2, 5, 0);
            bindAttr(pc.attr1, 3, 5, 2);
            break;
        case VertexLayout::kRetouchPos2Uv2A4:
            bindAttr(pc.attr0, 2, 8, 0);
            bindAttr(pc.attr1, 2, 8, 2);
            bindAttr(pc.attr2, 4, 8, 4);
            break;
        case VertexLayout::kMakeupPos2Uv2Uv2:
            bindAttr(pc.attr0, 2, 6, 0);
            bindAttr(pc.attr1, 2, 6, 2);
            bindAttr(pc.attr2, 2, 6, 4);
            break;
        case VertexLayout::kAr3dPos2Uv2Z1:
            bindAttr(pc.attr0, 2, 5, 0);
            bindAttr(pc.attr1, 2, 5, 2);
            bindAttr(pc.attr2, 1, 5, 4);
            break;
    }

    glDrawElements(
        GL_TRIANGLES, indexCount, GL_UNSIGNED_SHORT,
        reinterpret_cast<const void*>(static_cast<uintptr_t>(indexOffset) * sizeof(uint16_t)));

    if (pc.attr0 >= 0) glDisableVertexAttribArray(pc.attr0);
    if (pc.attr1 >= 0) glDisableVertexAttribArray(pc.attr1);
    if (pc.attr2 >= 0) glDisableVertexAttribArray(pc.attr2);
    restoreSharedState();
}

void GlesDevice::endPass() {
    if (!passValid_) return;
    passValid_ = false;
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

}  // namespace livebeauty::rhi::gles
