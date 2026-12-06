#include "gles_shaders.h"

namespace livebeauty::rhi::gles {

namespace {

constexpr const char* kQuadVert = R"(
attribute vec2 aPosition;
attribute vec2 aTextureCoord;
varying vec2 vTextureCoord;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTextureCoord = aTextureCoord;
}
)";

constexpr const char* kDownVert = R"(
attribute vec2 aPosition;
attribute vec2 aTextureCoord;
uniform vec4 uU0;
varying vec2 vTap0;
varying vec2 vTap1;
varying vec2 vTap2;
varying vec2 vTap3;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTap0 = aTextureCoord + vec2(-uU0.x, -uU0.y);
    vTap1 = aTextureCoord + vec2(uU0.x, -uU0.y);
    vTap2 = aTextureCoord + vec2(-uU0.x, uU0.y);
    vTap3 = aTextureCoord + vec2(uU0.x, uU0.y);
}
)";

constexpr const char* kBlurVert = R"(
attribute vec2 aPosition;
attribute vec2 aTextureCoord;
uniform vec4 uU0;
varying vec2 vC;
varying vec2 vA1;
varying vec2 vB1;
varying vec2 vA2;
varying vec2 vB2;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vC = aTextureCoord;
    vA1 = aTextureCoord + uU0.xy * 1.4072;
    vB1 = aTextureCoord - uU0.xy * 1.4072;
    vA2 = aTextureCoord + uU0.xy * 3.2939;
    vB2 = aTextureCoord - uU0.xy * 3.2939;
}
)";

constexpr const char* kSkinMaskVert = R"(
attribute vec2 aPosition;
attribute vec3 aMaskWeights;
varying vec3 vMaskWeights;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vMaskWeights = aMaskWeights;
}
)";

constexpr const char* kRetouchVert = R"(
attribute vec2 aPosition;
attribute vec2 aSrcCoord;
attribute vec4 aRetouchAttr;
varying vec2 vSrcCoord;
varying vec4 vRetouchAttr;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vSrcCoord = aSrcCoord;
    vRetouchAttr = aRetouchAttr;
}
)";

constexpr const char* kMakeupVert = R"(
attribute vec2 aPosition;
attribute vec2 aScreenUv;
attribute vec2 aMakeupUv;
varying vec2 vScreenUv;
varying vec2 vMakeupUv;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vScreenUv = aScreenUv;
    vMakeupUv = aMakeupUv;
}
)";

constexpr const char* kSemanticVert = R"(
attribute vec2 aPosition;
attribute vec2 aTextureCoord;
varying vec2 vSrc;
varying vec2 vDst;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vSrc = aTextureCoord;
    vDst = aPosition * 0.5 + 0.5;
}
)";

constexpr const char* kAr3dVert = R"(
attribute vec2 aPosition;
attribute vec2 aTextureCoord;
attribute float aDepth;
varying vec2 vTextureCoord;
varying vec2 vScreenUv;
varying float vDepth;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTextureCoord = aTextureCoord;
    vScreenUv = aPosition * 0.5 + 0.5;
    vDepth = aDepth;
}
)";

#define LB_GLSL_PREC \
    "#ifdef GL_ES\n#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n#endif\n"

#define LB_GLSL_BLUR_COMMON \
    LB_GLSL_PREC \
    "uniform sampler2D uTex0;\n" \
    "varying vec2 vC; varying vec2 vA1; varying vec2 vB1; varying vec2 vA2; varying vec2 vB2;\n" \
    "vec4 blur5() {\n" \
    "  return texture2D(uTex0, vC) * 0.2042 + (texture2D(uTex0, vA1) + texture2D(uTex0, vB1)) * 0.3040 + (texture2D(uTex0, vA2) + texture2D(uTex0, vB2)) * 0.0939;\n" \
    "}\n"

constexpr const char* kPassThroughFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
varying vec2 vTextureCoord;
void main() { gl_FragColor = texture2D(uTex0, clamp(vTextureCoord, 0.0, 1.0)); }
)";

constexpr const char* kDownFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
varying vec2 vTap0; varying vec2 vTap1; varying vec2 vTap2; varying vec2 vTap3;
void main() {
    gl_FragColor = (texture2D(uTex0, vTap0) + texture2D(uTex0, vTap1) +
                    texture2D(uTex0, vTap2) + texture2D(uTex0, vTap3)) * 0.25;
}
)";

constexpr const char* kBlurRgbFrag = LB_GLSL_BLUR_COMMON R"(
void main() { gl_FragColor = blur5(); }
)";

constexpr const char* kBlurAlphaFrag = LB_GLSL_BLUR_COMMON R"(
void main() { gl_FragColor = vec4(texture2D(uTex0, vC).rgb, blur5().a); }
)";

constexpr const char* kSkinMaskBlurPersonFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
void main() {
    vec4 s = blur5();
    vec2 puv = vC;
    float pIn = 1.0;
    if (uU1.y > 0.5) {
        puv = vec2(uU2.x * vC.x + uU2.y * vC.y + uU2.z,
                   uU3.x * vC.x + uU3.y * vC.y + uU3.z);
        pIn = step(0.0, puv.x) * step(puv.x, 1.0) * step(0.0, puv.y) * step(puv.y, 1.0);
    }
    vec2 cPuv = clamp(puv, 0.0, 1.0);
    float person = mix(1.0, texture2D(uTex1, vec2(cPuv.x, 1.0 - cPuv.y)).r, pIn);
    float faceCore = max(smoothstep(0.55, 0.85, s.r), smoothstep(0.15, 0.45, s.g));
    float personKeep = max(faceCore, smoothstep(0.38, 0.68, person));
    gl_FragColor = vec4(s.rgb, s.a * mix(1.0, personKeep, clamp(uU1.x, 0.0, 1.0)));
}
)";

constexpr const char* kGuidedDiffFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
void main() {
    vec3 mean = blur5().rgb;
    vec3 diff = texture2D(uTex1, vC).rgb - mean;
    float dev = sqrt(0.24 * diff.r * diff.r + 0.58 * diff.g * diff.g + 0.18 * diff.b * diff.b) * 1.73205;
    gl_FragColor = vec4(mean, clamp(dev * 2.5, 0.0, 1.0));
}
)";

constexpr const char* kGuidedCoeffFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
uniform vec4 uU1;
float guidedCoeff(float s, float eps) {
    float e = max(eps, 0.005);
    float r = s * s / e;
    float rp = r * sqrt(r);
    float lo = clamp(sqrt(e) - 0.09, 0.12, 0.18);
    return max(rp / (1.0 + rp), smoothstep(lo, 0.30, s));
}
vec3 evenMean(vec3 fineMean, float s, float evenness) {
    if (evenness <= 0.0) return fineMean;
    vec3 macroMean = texture2D(uTex1, vC).rgb;
    vec3 d = macroMean - fineMean;
    float dY = dot(d, vec3(0.2126, 0.7152, 0.0722));
    float dy = abs(dY) / 0.068;
    float dy2 = dy * dy;
    float boneKeep = 1.0 / (1.0 + dy2 * dy2);
    float flatKeep = 1.0 - smoothstep(0.05, 0.14, s);
    // v3.9.4 (skin-4): Even chroma at 100% while keeping 65% of macro luminance shading to preserve bone structure & prevent halos.
    return fineMean + (evenness * boneKeep * flatKeep) * (d - 0.65 * vec3(dY));
}
void main() {
    float s = blur5().a;
    vec3 mean = evenMean(texture2D(uTex0, vC).rgb, s, uU1.y);
    float a = guidedCoeff(s, uU1.x);
    gl_FragColor = vec4((1.0 - a) * mean, a);
}
)";

constexpr const char* kGuidedWeightBlurFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
vec4 weightedSample(vec2 uv) {
    float w = clamp(texture2D(uTex1, uv).a * 1.04 - 0.02, 0.0, 1.0);
    return vec4(texture2D(uTex0, uv).rgb * w, w);
}
void main() {
    gl_FragColor = weightedSample(vC) * 0.2042 +
                   (weightedSample(vA1) + weightedSample(vB1)) * 0.3040 +
                   (weightedSample(vA2) + weightedSample(vB2)) * 0.0939;
}
)";

constexpr const char* kGuidedWeightDiffFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
void main() {
    vec4 sum = blur5();
    vec3 orig = texture2D(uTex1, vC).rgb;
    vec3 wMean = clamp(sum.rgb / max(sum.a, 0.001), 0.0, 1.0);
    vec3 mean = mix(orig, wMean, smoothstep(0.02, 0.12, sum.a));
    vec3 diff = orig - mean;
    float dev = sqrt(0.24 * diff.r * diff.r + 0.58 * diff.g * diff.g + 0.18 * diff.b * diff.b) * 1.73205;
    gl_FragColor = vec4(mean, clamp(dev * 2.5, 0.0, 1.0));
}
)";

constexpr const char* kGuidedWeightCoeffFrag = LB_GLSL_BLUR_COMMON R"(
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU1;
float guidedCoeff(float s, float eps) {
    float e = max(eps, 0.005);
    float r = s * s / e;
    float rp = r * sqrt(r);
    float lo = clamp(sqrt(e) - 0.09, 0.12, 0.18);
    return max(rp / (1.0 + rp), smoothstep(lo, 0.30, s));
}
vec3 evenMean(vec3 fineMean, float s, float evenness, float maskW) {
    if (evenness <= 0.0) return fineMean;
    vec3 macroMean = texture2D(uTex1, vC).rgb;
    vec3 d = macroMean - fineMean;
    float dY = dot(d, vec3(0.2126, 0.7152, 0.0722));
    float dy = abs(dY) / 0.068;
    float dy2 = dy * dy;
    float boneKeep = 1.0 / (1.0 + dy2 * dy2);
    float flatKeep = 1.0 - smoothstep(0.05, 0.14, s);
    return fineMean + (evenness * boneKeep * flatKeep * maskW) * (d - 0.65 * vec3(dY));
}
void main() {
    float s = blur5().a;
    float w = clamp(texture2D(uTex2, vC).a * 1.04 - 0.02, 0.0, 1.0);
    vec3 mean = evenMean(texture2D(uTex0, vC).rgb, s, uU1.y, w);
    float a = mix(1.0, guidedCoeff(s, uU1.x), w);
    gl_FragColor = vec4((1.0 - a) * mean, a);
}
)";

constexpr const char* kSkinMaskFrag = LB_GLSL_PREC R"(
varying vec3 vMaskWeights;
void main() { gl_FragColor = vec4(clamp(vMaskWeights, 0.0, 1.0), 1.0); }
)";

constexpr const char* kRetouchSkinFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform vec4 uU0;
varying vec2 vSrcCoord;
varying vec4 vRetouchAttr;
void main() {
    float wTear = clamp(vRetouchAttr.x * uU0.x * 0.85, 0.0, 1.0);
    float wFold = clamp(vRetouchAttr.y * uU0.y * 0.82, 0.0, 1.0);
    float alpha = clamp(wTear + wFold, 0.0, 1.0);
    if (alpha <= 0.002) { discard; }
    vec3 c = texture2D(uTex0, vSrcCoord).rgb;
    vec2 off = vRetouchAttr.zw;
    vec3 target = c;
    if (wTear > wFold) {
        vec3 cheekRef = texture2D(uTex0, clamp(vSrcCoord + off, 0.0, 1.0)).rgb;
        float yBase = dot(c, vec3(0.299, 0.587, 0.114));
        float yRef = dot(cheekRef, vec3(0.299, 0.587, 0.114));
        float deficit = clamp((yRef - yBase) * 2.4, 0.0, 0.22);
        // v3.9.4/v3.9.8 (makeup-10): YCbCr dark-circle correction neutralizes bluish/purple vascular cast
        // (expanding Cb/Cr clamp up to 0.065 when coolCast > 0) while keeping Y strictly non-darkening.
        float coolCast = clamp(((c.b - cheekRef.b) - (c.r - cheekRef.r)) * 1.8, 0.0, 0.16);
        float liftMask = clamp((deficit + coolCast * 0.55) * 3.8, 0.0, 0.78);
        float cbBase = (c.b - yBase) * 0.564;
        float crBase = (c.r - yBase) * 0.713;
        float cbRef = (cheekRef.b - yRef) * 0.564;
        float crRef = (cheekRef.r - yRef) * 0.713;
        float yT = max(yBase, mix(yBase, yRef, liftMask));
        float chromaLim = mix(0.04, 0.065, smoothstep(0.02, 0.10, coolCast));
        float chromaMix = clamp(0.80 * liftMask + coolCast * 2.2, 0.0, 0.92);
        float cbT = cbBase + clamp((cbRef - cbBase) * chromaMix, -chromaLim, chromaLim);
        float crT = crBase + clamp((crRef - crBase) * chromaMix, -chromaLim, chromaLim);
        vec3 yccRgb = vec3(yT + 1.402 * crT, yT - 0.344136 * cbT - 0.714136 * crT, yT + 1.772 * cbT);
        target = clamp(yccRgb, 0.0, 1.0);
    } else {
        vec3 sideA = texture2D(uTex0, clamp(vSrcCoord + off, 0.0, 1.0)).rgb;
        vec3 sideB = texture2D(uTex0, clamp(vSrcCoord - off, 0.0, 1.0)).rgb;
        vec3 sideAvg = 0.5 * (sideA + sideB);
        vec3 foldDef = max(sideAvg - c, vec3(0.0));
        float maxDef = max(foldDef.r, max(foldDef.g, foldDef.b));
        float creaseGate = smoothstep(0.010, 0.016, maxDef);
        // v3.9.5 (makeup-n3): Narrow noise gate (0.010..0.016) gives shallow/mid folds full 1.0x correction without overshoot.
        vec3 lift = clamp(foldDef * creaseGate, vec3(0.0), vec3(0.20));
        target = clamp(c + lift, 0.0, 1.0);
    }
    gl_FragColor = vec4(target, alpha);
}
)";

constexpr const char* kRetouchEyeTeethFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform vec4 uU0;
varying vec2 vSrcCoord;
varying vec4 vRetouchAttr;
void main() {
    float strength = clamp(uU0.x, 0.0, 1.0);
    if (strength <= 0.002) { discard; }
    vec3 c = texture2D(uTex0, vSrcCoord).rgb;
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    float chroma = max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b);
    if (uU0.y < 0.5) {
        // v3.7.0 Strictly brighten-only eye sparkle + clean sclera (never darkens pupils/eyeliner)
        vec3 eyeTarget = c;
        if (uU0.z > 0.0 && uU0.w > 0.0) {
            vec2 d = uU0.zw * 1.5;
            vec3 localBlur = 0.25 * (
                texture2D(uTex0, clamp(vSrcCoord + vec2(-d.x, -d.y), 0.0, 1.0)).rgb +
                texture2D(uTex0, clamp(vSrcCoord + vec2( d.x, -d.y), 0.0, 1.0)).rgb +
                texture2D(uTex0, clamp(vSrcCoord + vec2(-d.x,  d.y), 0.0, 1.0)).rgb +
                texture2D(uTex0, clamp(vSrcCoord + vec2( d.x,  d.y), 0.0, 1.0)).rgb
            );
            vec3 sparkle = clamp(localBlur + (c - localBlur) * 2.25, 0.0, 0.78);
            eyeTarget = max(eyeTarget, sparkle);
        }
        float sclera = smoothstep(0.38, 0.62, y) * (1.0 - smoothstep(0.12, 0.28, chroma));
        vec3 cleanSclera = vec3(min(y * 1.09 + 0.028, 0.98));
        eyeTarget = max(eyeTarget, mix(eyeTarget, cleanSclera, sclera * 0.58));
        gl_FragColor = vec4(clamp(eyeTarget, 0.0, 1.0), clamp(strength * 0.72, 0.0, 1.0));
    } else {
        float toothMask = smoothstep(0.28, 0.50, y) * (1.0 - smoothstep(0.20, 0.38, chroma));
        float alpha = clamp(strength * toothMask * 0.84, 0.0, 1.0);
        if (alpha <= 0.002) { discard; }
        float targetY = clamp(y * 1.12 + 0.035, 0.0, 0.96);
        vec3 neutralWhite = vec3(targetY, targetY, min(targetY * 1.015, 0.98));
        vec3 whitened = mix(c * (targetY / max(y, 0.001)), neutralWhite, 0.68);
        gl_FragColor = vec4(clamp(whitened, 0.0, 1.0), alpha);
    }
}
)";

constexpr const char* kMakeupLayerFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
varying vec2 vScreenUv;
varying vec2 vMakeupUv;
vec3 softLightBlend(vec3 b, vec3 s) {
    vec3 lo = 2.0 * b * s + b * b * (1.0 - 2.0 * s);
    vec3 hi = sqrt(max(b, vec3(0.0))) * (2.0 * s - 1.0) + 2.0 * b * (1.0 - s);
    return mix(lo, hi, step(vec3(0.5), s));
}
void main() {
    vec2 atlasUv = vMakeupUv;
    if (uU2.y > 0.5) {
        float isLeft = step(0.5, vMakeupUv.x);
        float eu = isLeft < 0.5 ? (vMakeupUv.x - 0.18) / 0.30 : (vMakeupUv.x - 0.52) / 0.30;
        float ev = (vMakeupUv.y - 0.21) / 0.24;
        if (eu <= 0.002 || eu >= 0.998 || ev <= 0.002 || ev >= 0.998) { discard; }
        atlasUv = vec2(eu, isLeft * 0.5 + ev * 0.5);
    }
    float mask = dot(texture2D(uTex1, atlasUv), uU1);
    float alpha = clamp(mask * uU0.a, 0.0, 1.0);
    if (alpha <= 0.001) { discard; }
    vec2 suv = clamp(vScreenUv, 0.0, 1.0);
    float vis = clamp(texture2D(uTex2, suv).a * 1.04 - 0.02, 0.0, 1.0);
    alpha *= vis;
    if (alpha <= 0.001) { discard; }
    // v3.9.8 (makeup-7): Smoothly attenuate far-cheek blush/contour/highlight on steep head yaw
    float absYaw = abs(uU2.w);
    if (absYaw > 0.30) {
        float farU = (vMakeupUv.x - 0.5) * sign(uU2.w);
        float yawFade = 1.0 - smoothstep(0.32, 0.68, absYaw) * smoothstep(0.06, 0.28, farU) * 0.80;
        alpha *= yawFade;
        if (alpha <= 0.001) { discard; }
    }
    vec3 base = texture2D(uTex0, suv).rgb;
    float baseY = dot(base, vec3(0.299, 0.587, 0.114));
    if (uU2.z > 1.5) {
        float darkGate = smoothstep(0.14, 0.34, baseY);
        float relRB = (base.r - base.b) / max(baseY, 0.08);
        float relRG = (base.r - base.g) / max(baseY, 0.08);
        float skinGate = smoothstep(0.065, 0.165, relRB) * smoothstep(0.015, 0.075, relRG);
        alpha *= darkGate * skinGate;
        if (alpha <= 0.001) { discard; }
    } else if (uU2.z > 0.5) {
        float darkGate = smoothstep(0.08, 0.22, baseY);
        float relRB = (base.r - base.b) / max(baseY, 0.08);
        float relRG = (base.r - base.g) / max(baseY, 0.08);
        float skinGate = smoothstep(0.06, 0.18, relRB) * smoothstep(0.025, 0.095, relRG);
        alpha *= darkGate * skinGate;
        if (alpha <= 0.001) { discard; }
    }
    vec3 amb = mix(vec3(1.0), clamp(uU3.rgb, 0.65, 1.35), clamp(uU3.w, 0.0, 1.0));
    vec3 pigment = clamp(uU0.rgb * amb, 0.0, 1.0);
    vec3 result;
    if (uU2.x < 0.5) {
        result = mix(softLightBlend(base, pigment), base * mix(vec3(1.0), pigment, 0.68), 0.45);
    } else if (uU2.x < 1.5) {
        vec3 mult = base * mix(vec3(1.0), pigment, uU2.z > 0.5 ? 0.78 : 0.92);
        result = uU2.z > 0.5 ? mix(mult, softLightBlend(base, pigment), 0.45) : mult;
    } else {
        // v3.9.8 (makeup-4/v4): Guard brow-bone highlight over dark brow hairs & adapt highlight ceiling on deep skin
        if (uU2.y < 0.5) {
            alpha *= smoothstep(0.12, 0.28, baseY);
            if (alpha <= 0.001) { discard; }
        }
        float hiScale = mix(0.32, 0.58, smoothstep(0.18, 0.52, baseY));
        result = 1.0 - (1.0 - base) * (1.0 - pigment * hiScale);
    }
    if (uU4.x > 0.0 && uU4.y > 0.0 && (uU4.z > 0.0 || uU4.w > 0.0)) {
        vec2 st = uU4.xy * 1.5;
        vec3 avg = 0.25 * (
            texture2D(uTex0, clamp(suv + vec2(-st.x, -st.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(suv + vec2( st.x, -st.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(suv + vec2(-st.x,  st.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(suv + vec2( st.x,  st.y), 0.0, 1.0)).rgb
        );
        float poreHi = clamp(baseY - dot(avg, vec3(0.299, 0.587, 0.114)), -0.045, 0.045);
        result += vec3(poreHi * uU4.z * 0.55);
        if (uU2.z > 0.5 && uU4.w > 0.0) {
            result += vec3(min(poreHi, 0.0) * uU4.w * 1.35);
        }
    }
    gl_FragColor = vec4(clamp(result, 0.0, 1.0), alpha);
}
)";

constexpr const char* kMakeupLipFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
varying vec2 vScreenUv;
varying vec2 vMakeupUv;
vec3 fitLipGamut(vec3 c, float y) {
    float hi = max(max(c.r, c.g), c.b);
    float lo = min(min(c.r, c.g), c.b);
    float s = 1.0;
    if (hi > 1.0) s = min(s, (1.0 - y) / max(hi - y, 0.0001));
    if (lo < 0.0) s = min(s, y / max(y - lo, 0.0001));
    return clamp(vec3(y) + (c - vec3(y)) * s, 0.0, 1.0);
}
void main() {
    float feather = texture2D(uTex1, vMakeupUv).b;
    if (feather * uU0.a <= 0.001) { discard; }
    vec2 uv = clamp(vScreenUv, 0.0, 1.0);
    float vis = clamp(texture2D(uTex2, uv).a * 1.04 - 0.02, 0.0, 1.0);
    if (vis <= 0.002) { discard; }
    // v3.8.0 Open-mouth geometric inner-mouth cavity cutout (exact screen-space inner lip ellipse)
    float mouthOpen = clamp(uU4.x, 0.0, 1.0);
    float openCavityGate = 1.0;
    if (mouthOpen > 0.001 && uU3.z > 0.0005 && uU3.w > 0.0005) {
        float asp = max(uU4.y, 0.1);
        vec2 md = vec2(uv.x - uU3.x, (uv.y - uU3.y) / asp);
        vec2 ax = uU4.zw;
        float axLen = length(ax);
        vec2 uAxis = (axLen > 0.0001) ? (ax / axLen) : vec2(1.0, 0.0);
        vec2 vAxis = vec2(-uAxis.y, uAxis.x);
        float a = dot(md, uAxis) / max(uU3.z, 0.0005);
        float b = dot(md, vAxis) / max(uU3.w, 0.0005);
        float e2 = a * a + b * b;
        openCavityGate = 1.0 - mouthOpen * (1.0 - smoothstep(0.68, 1.18, e2));
        if (openCavityGate <= 0.002) { discard; }
    }
    vec3 base = texture2D(uTex0, uv).rgb;
    float baseY = dot(base, vec3(0.299, 0.587, 0.114));
    float darkGate = smoothstep(0.115, 0.19, baseY);
    float redExcess = base.r - max(base.g, base.b);
    float teethRedLo = mix(0.025, 0.055, mouthOpen);
    float teethRedHi = mix(0.095, 0.130, mouthOpen);
    float teethLike = smoothstep(0.42, 0.66, baseY) * (1.0 - smoothstep(teethRedLo, teethRedHi, redExcess));
    float teethGate = 1.0 - teethLike;
    float relLipHue = ((base.r - base.g) - 0.75 * max(base.g - base.b, 0.0)) / max(baseY, 0.20);
    float rimZone = 1.0 - smoothstep(0.35, 0.92, feather);
    float skinRimGate = mix(1.0, smoothstep(0.08, 0.26, relLipHue), rimZone * 0.92);
    float effFeather = feather * darkGate * teethGate * skinRimGate * vis * openCavityGate;
    float alpha = clamp(effFeather * uU0.a, 0.0, 0.90);
    if (alpha <= 0.001) { discard; }
    float smoothY = baseY;
    if (uU1.y > 0.0 && uU1.z > 0.0) {
        vec2 stepUv = uU1.yz * 2.0;
        vec3 avg = 0.25 * (
            texture2D(uTex0, clamp(uv + vec2(-stepUv.x, -stepUv.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(uv + vec2(stepUv.x, -stepUv.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(uv + vec2(-stepUv.x, stepUv.y), 0.0, 1.0)).rgb +
            texture2D(uTex0, clamp(uv + vec2(stepUv.x, stepUv.y), 0.0, 1.0)).rgb
        );
        smoothY = dot(avg, vec3(0.299, 0.587, 0.114));
    }
    vec3 amb = mix(vec3(1.0), clamp(uU2.rgb, 0.65, 1.35), clamp(uU2.w, 0.0, 1.0));
    vec3 lipPigment = clamp(uU0.rgb * amb, 0.0, 1.0);
    float lipDetail = clamp(baseY - smoothY, -0.09, 0.09);
    float isGlossy = step(0.5, uU1.x);
    float pigY = max(dot(lipPigment, vec3(0.299, 0.587, 0.114)), 0.14);
    // v3.6.14 TikTok-style lip concealer pre-lift + luma-preserving chroma transfer:
    // lifts shadowed upper/dim lips cleanly out of dark mud without quadratic G/B blackening,
    // while taming overexposed bright-camera washout and preserving 3D upper/lower shading.
    float preLiftA = 0.58 * (1.0 - smoothstep(0.18, 0.50, smoothY)) * clamp(uU0.a * 1.35, 0.25, 1.0);
    float liftedY = smoothY * (1.0 + preLiftA) / (1.0 + preLiftA * smoothY);
    float brightTame = smoothstep(0.46, 0.64, smoothY);
    float shadeY = mix(liftedY, min(liftedY, pigY * 0.92), brightTame * 0.90);
    float pigFloor = pigY * mix(0.72, 1.02, smoothstep(0.18, 0.52, liftedY));
    float targetY = mix(max(shadeY, mix(shadeY, pigFloor, 0.42)), shadeY, brightTame);
    vec3 tinted = fitLipGamut(lipPigment * (targetY / pigY), targetY);
    vec3 softBase = base * (liftedY / max(baseY, 0.0001));
    float pigMax = max(max(lipPigment.r, lipPigment.g), max(lipPigment.b, 0.45));
    vec3 rawStain = softBase * mix(vec3(1.0), clamp(lipPigment / pigMax, 0.48, 1.05), 0.45);
    float stainY = max(dot(rawStain, vec3(0.299, 0.587, 0.114)), 0.0001);
    float stainTargetY = mix(max(liftedY * 0.98, stainY), min(liftedY, pigY * 0.95), brightTame);
    vec3 sheerStain = fitLipGamut(rawStain * (stainTargetY / stainY), stainTargetY);
    float chromaMix = clamp(mix(0.45, 0.88, smoothstep(0.15, 0.80, uU0.a)), 0.42, 0.90);
    vec3 result = mix(sheerStain, tinted, chromaMix);
    result = clamp(result + vec3(lipDetail * mix(1.15, 0.85, isGlossy)), 0.0, 1.0);
    if (isGlossy > 0.5) {
        float lumaDrive = smoothstep(0.20, 0.54, baseY);
        float yawShift = clamp(uU1.w * 0.18, -0.14, 0.14);
        float pitchShift = clamp(uU5.x, -0.50, 0.50) * 0.022;
        float yawFront = 1.0 - 0.30 * clamp(abs(uU1.w), 0.0, 1.0);
        float centerBelly = (1.0 - smoothstep(0.015, 0.090, abs(vMakeupUv.x - (0.5 + yawShift)))) * yawFront;
        float fresnelRim = clamp(abs(uU1.w) * 0.22, 0.0, 0.14) * smoothstep(0.03, 0.14, abs(vMakeupUv.x - 0.5));
        float ridgeMask = clamp(0.88 + lipDetail * 5.2, 0.20, 1.45);
        float dyLo = (vMakeupUv.y - (0.714 + pitchShift)) * 145.0;
        float dyHi = (vMakeupUv.y - (0.673 + pitchShift * 0.70)) * 165.0;
        float lowerBand = exp(-(dyLo * dyLo));
        float upperBand = exp(-(dyHi * dyHi)) * 0.44;
        float microGlint = smoothstep(0.014, 0.048, lipDetail) * centerBelly * 0.26;
        float naturalHot = smoothstep(0.76, 0.94, baseY) * 0.26;
        float glossDrive = clamp(uU0.a * 1.15, 0.25, 1.0);
        float spec = clamp(((lowerBand + upperBand) * (centerBelly + fresnelRim) * lumaDrive * 0.76 + microGlint + naturalHot) * ridgeMask * effFeather * glossDrive, 0.0, 0.68);
        vec3 specCol = clamp(vec3(1.0, 0.99, 0.97) * mix(vec3(1.0), amb, 0.35), 0.0, 1.0);
        result = clamp(result + (specCol - result) * (spec * 0.48), 0.0, 1.0);
    } else {
        float velvetSoft = smoothstep(0.68, 0.92, baseY) * 0.06 * effFeather;
        result = clamp(mix(result, tinted, velvetSoft), 0.0, 1.0);
    }
    gl_FragColor = vec4(clamp(result, 0.0, 1.0), alpha);
}
)";

constexpr const char* kMakeupIrisFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
varying vec2 vScreenUv;
varying vec2 vMakeupUv;
void main() {
    // v3.9.4 (makeup-6): Tighter blink gate prevents smiling-eye dimming while eye polygon handles lid occlusion.
    float blink = smoothstep(0.06, 0.13, uU1.z);
    if (blink <= 0.001) { discard; }
    float aspect = max(uU0.w, 0.001);
    vec2 m = vec2(vScreenUv.x, vScreenUv.y / aspect);
    vec2 c = vec2(uU0.x, uU0.y / aspect);
    vec2 d = (m - c) / max(uU0.z, 0.0001);
    if (length(d) >= 1.0) { discard; }
    vec3 base = texture2D(uTex0, clamp(vScreenUv, 0.0, 1.0)).rgb;
    float baseY = dot(base, vec3(0.299, 0.587, 0.114));
    vec2 localUv = clamp(d * 0.5 + 0.5, 0.005, 0.995);
    vec2 atlasUv = vec2(uU1.x + localUv.x * 0.5, uU1.y + (1.0 - localUv.y) * 0.5);
    vec4 lens = texture2D(uTex1, atlasUv);
    // Protect real corneal specular catchlights from being painted over by contact lens pigment.
    float specGuard = 1.0 - smoothstep(0.70, 0.90, baseY);
    float lensA = clamp(lens.a * uU2.x * blink * specGuard, 0.0, 1.0);
    float lidShadow = mix(1.0, 0.65, smoothstep(0.25, 0.95, d.y));
    vec3 lensRgb = clamp(lens.rgb * mix(0.45, 1.15, clamp(baseY * 2.4, 0.0, 1.0)) * lidShadow, 0.0, 1.0);
    float clA = 0.0;
    if (uU2.y > 0.0) {
        vec2 parallax = vec2(clamp(uU1.w * 0.18, -0.12, 0.12), 0.0);
        vec2 p0 = d - (vec2(-0.26, 0.28) + parallax);
        vec2 p1 = d - (vec2(0.22, -0.18) + parallax * 0.65);
        float spot = exp(-dot(p0, p0) * 32.0) + 0.45 * exp(-dot(p1, p1) * 58.0);
        clA = clamp(spot * uU2.y * blink, 0.0, 0.92);
    }
    // v3.9.4 (C2/makeup-v1): Decoupled Porter-Duff over composite so SRC_ALPHA blending yields exact
    // linear opacity instead of squaring alpha (~lensA^2).
    float finalA = 1.0 - (1.0 - lensA) * (1.0 - clA);
    if (finalA <= 0.001) { discard; }
    vec3 premul = lensRgb * lensA * (1.0 - clA) + vec3(1.0, 0.99, 0.97) * clA;
    gl_FragColor = vec4(clamp(premul / finalA, 0.0, 1.0), finalA);
}
)";

constexpr const char* kBodyWarpFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
varying vec2 vTextureCoord;
void main() {
    float aspect = max(uU2.z, 0.001);
    float axisLen = length(uU0.zw);
    vec2 uv = vTextureCoord;
    if (axisLen >= 0.5) {
        vec2 axis = uU0.zw / axisLen;
        float legs = axisLen - 1.0;
        vec2 side = vec2(-axis.y, axis.x);
        vec2 hip = vec2(uU0.x, uU0.y / aspect);
        vec2 d = vec2(uv.x, uv.y / aspect) - hip;
        float t = dot(d, axis);
        float s = dot(d, side);
        float torso = uU1.x;
        float width = uU1.y;
        if (legs > 0.0 && t > 0.0) {
            // v3.9.4/v3.9.8 (shape-10): Integral C1 monotonic leg lengthening with wide lateral falloff (1.35w..3.80w).
            float legKeep = 1.0 - smoothstep(1.35 * width, 3.80 * width, abs(s));
            float effL = legs * legKeep;
            float k = effL / (1.0 + effL);
            float c = max(0.15 * torso, 0.001);
            t = (t < c) ? (t - k * t * t / (2.0 * c)) : (t - k * (t - 0.5 * c));
        }
        if (uU2.y > 0.0) {
            float u = -(t + torso);
            if (u > 0.0) {
                // v3.9.4/v3.9.8 (shape-10/shape-v1): Chin-aware C1 swan-neck band with widened lateral falloff (1.20w..2.80w).
                float band = (uU4.x > 0.001) ? uU4.x : (0.3 * torso);
                float span = max(band * (1.0 + uU2.y), 0.001);
                float rn = clamp(u / span, 0.0, 1.0);
                float lifted = u - uU2.y * band * (rn * rn * (3.0 - 2.0 * rn));
                float keep = 1.0 - smoothstep(1.20 * width, 2.80 * width, abs(s));
                t = -torso - mix(u, lifted, keep);
            }
        }
        if (uU1.z > 0.0) {
            float tw = (t + 0.3 * torso) / (0.22 * torso);
            float r = abs(s) / (1.65 * width);
            float f = r < 1.0 ? (1.0 - r * r) * (1.0 - r * r) : 0.0;
            float handKeep = 1.0;
            if (uU2.w > 0.5) {
                if (uU3.x >= 0.0) {
                    vec2 dh0 = vec2(uv.x - uU3.x, (uv.y - uU3.y) / aspect);
                    handKeep *= smoothstep(0.12 * max(torso, 0.15), 0.34 * max(torso, 0.15), length(dh0));
                }
                if (uU3.z >= 0.0) {
                    vec2 dh1 = vec2(uv.x - uU3.z, (uv.y - uU3.w) / aspect);
                    handKeep *= smoothstep(0.12 * max(torso, 0.15), 0.34 * max(torso, 0.15), length(dh1));
                }
            }
            s *= 1.0 + uU1.z * handKeep * exp(-0.5 * tw * tw) * f;
        }
        if (uU2.x > 0.0) {
            float ts = (t + 0.95 * torso) / (0.18 * torso);
            float r = abs(s) / (1.85 * width);
            float f = r < 1.0 ? (1.0 - r * r) * (1.0 - r * r) : 0.0;
            s *= 1.0 + uU2.x * exp(-0.5 * ts * ts) * f;
        }
        vec2 m = hip + axis * t + side * s;
        if (uU1.w > 0.0) {
            for (int i = 0; i < 2; i++) {
                vec2 c = hip - axis * (0.65 * torso) + side * ((float(i) * 2.0 - 1.0) * 0.45 * width);
                float ratio = length(m - c) / max(0.56 * width, 0.001);
                m = c + (m - c) * clamp(1.0 - (1.0 - ratio * ratio) * uU1.w, 0.0, 1.0);
            }
        }
        uv = vec2(m.x, m.y * aspect);
    }
    gl_FragColor = texture2D(uTex0, clamp(uv, 0.0, 1.0));
}
)";

constexpr const char* kCompositeProFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform sampler2D uTex3;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
uniform vec4 uU6;
uniform vec4 uU7;
uniform vec4 uU8;
uniform vec4 uU9;
uniform vec4 uU10;
uniform vec4 uU11;
uniform vec4 uU12;
varying vec2 vTextureCoord;
float luma(vec3 color) { return dot(color, vec3(0.2126, 0.7152, 0.0722)); }
float skinWeight(vec3 color) {
    float cb = 0.5 + dot(color, vec3(-0.168736, -0.331264, 0.5));
    float cr = 0.5 + dot(color, vec3(0.5, -0.418688, -0.081312));
    return smoothstep(0.26, 0.34, cb) * (1.0 - smoothstep(0.48, 0.56, cb)) *
           smoothstep(0.50, 0.55, cr) * (1.0 - smoothstep(0.72, 0.80, cr));
}
float ellipseE(vec2 uv, vec4 c, vec2 u, float aspect) {
    vec2 d = vec2(uv.x - c.x, (uv.y - c.y) / aspect);
    float a = clamp(dot(d, u) / max(c.z, 0.0001), -4.0, 4.0);
    float b = clamp(dot(d, vec2(-u.y, u.x)) / max(c.w, 0.0001), -4.0, 4.0);
    return a * a + b * b;
}
vec2 faceMasks(vec2 uv, float aspect, float presence, vec4 oval, vec2 axis, vec4 mouth, vec4 eye0, vec4 eye1) {
    if (presence <= 0.0) return vec2(0.0);
    float inside = 1.0 - smoothstep(0.50, 1.0, ellipseE(uv, oval, axis, aspect));
    float e0 = 1.0 - smoothstep(0.55, 1.0, ellipseE(uv, eye0, axis, aspect));
    float e1 = 1.0 - smoothstep(0.55, 1.0, ellipseE(uv, eye1, axis, aspect));
    float lips = 1.0 - smoothstep(0.65, 1.0, ellipseE(uv, mouth, axis, aspect));
    float keep = (1.0 - e0) * (1.0 - e1) * (1.0 - lips);
    return presence * inside * vec2(keep, 1.0 - keep);
}
vec3 gradePro(vec3 color, float style) {
    float y = luma(color);
    float bell = 4.0 * y * (1.0 - y);
    vec3 graded = color;
    if (style > 4.5) graded += vec3(0.045, -0.005, 0.025) * bell;
    else if (style > 3.5) graded = vec3(dot(color, vec3(0.393, 0.769, 0.189)), dot(color, vec3(0.349, 0.686, 0.168)), dot(color, vec3(0.272, 0.534, 0.131)));
    else if (style > 2.5) graded = vec3(dot(color, vec3(0.299, 0.587, 0.114)));
    else if (style > 1.5) graded += vec3(-0.025, 0.0, 0.045) * bell;
    else if (style > 0.5) graded += vec3(0.045, 0.008, -0.025) * bell;
    return graded;
}
vec3 fitGamut(vec3 c, float y) {
    // v3.9.16 (#13): Clamp target luminance and chroma scale to [0, 1] so rounding or sculpt peaks never invert chroma.
    y = clamp(y, 0.0, 1.0);
    float hi = max(max(c.r, c.g), c.b);
    float lo = min(min(c.r, c.g), c.b);
    float s = 1.0;
    if (hi > 1.0) s = min(s, (1.0 - y) / max(hi - y, 0.0001));
    if (lo < 0.0) s = min(s, y / max(y - lo, 0.0001));
    s = clamp(s, 0.0, 1.0);
    return vec3(y) + (c - vec3(y)) * s;
}
vec2 lutCell(float level, vec2 rg) {
    float row = floor(level / 8.0);
    float column = level - row * 8.0;
    return vec2(column, row) * 0.125 + 0.5 / 512.0 + (0.125 - 1.0 / 512.0) * rg;
}
vec3 diag4(vec2 uv, vec2 d) {
    return 0.25 * (texture2D(uTex0, uv + vec2(-d.x, -d.y)).rgb +
                   texture2D(uTex0, uv + vec2(d.x, -d.y)).rgb +
                   texture2D(uTex0, uv + vec2(-d.x, d.y)).rgb +
                   texture2D(uTex0, uv + vec2(d.x, d.y)).rgb);
}
float evalPortraitPrior(vec2 uv, float aspect, vec4 oval, vec2 axis, float presence) {
    if (oval.z <= 0.001 || oval.w <= 0.001 || presence <= 0.001) return 0.0;
    float fLen = length(axis);
    vec2 fu = fLen > 0.001 ? (axis / fLen) : vec2(1.0, 0.0);
    vec2 fuBody = normalize(mix(vec2(1.0, 0.0), fu, 0.30));
    vec2 dp = vec2(uv.x - oval.x, (uv.y - oval.y) / max(aspect, 0.0001));
    float pa = dot(dp, fu) / max(oval.z, 0.0001);
    float pb = dot(dp, vec2(-fu.y, fu.x)) / max(oval.w, 0.0001);
    float bodyRx = max(oval.z, oval.w * 0.77);
    float ba = dot(dp, fuBody) / max(bodyRx, 0.0001);
    float bb = dot(dp, vec2(-fuBody.y, fuBody.x)) / max(oval.w, 0.0001);
    float headHalo = (1.0 - smoothstep(0.88, 1.40, length(vec2(pa, pb)))) * (1.0 - smoothstep(0.70, 1.06, pb));
    float down = -bb;
    float sideReach = mix(1.05, 1.95, smoothstep(0.55, 1.35, down));
    float neckChest = smoothstep(0.28, 0.92, down) * (1.0 - smoothstep(3.60, 5.00, down)) *
                      (1.0 - smoothstep(sideReach - 0.40, sideReach + 0.45, abs(ba)));
    return clamp(max(headHalo, neckChest) * clamp(presence, 0.0, 1.0), 0.0, 1.0);
}
void main() {
    if (uU1.x < -0.5) { gl_FragColor = texture2D(uTex0, vTextureCoord); return; }
    vec2 uv = vTextureCoord;
    vec4 original = texture2D(uTex0, uv);
    vec3 guidedB = original.rgb;
    float guidedA = 0.0;
    if (uU1.y > 0.0) {
        vec4 coeff = texture2D(uTex1, uv);
        guidedB = coeff.rgb;
        guidedA = coeff.a;
    }
    vec3 fineLow = original.rgb;
    vec3 wideLow = original.rgb;
    if (uU1.y > 0.0 || uU2.y > 0.0) {
        fineLow = diag4(uv, uU0.xy * 0.5);
        wideLow = diag4(uv, uU0.xy * 1.5);
    }
    vec4 sem = texture2D(uTex2, uv);
    float nonHair = clamp(sem.a * 1.04 - 0.02, 0.0, 1.0);
    // v3.9.6/v3.9.7/v3.9.8 (skin-m3/skin-m5/tone-m3/tone-m5/tone-k2/Task 2.2): Evaluate portrait prior before polygon
    // decode so dual-face pre-weighted mode (uU0.w >= 7.5) can recover unscaled rawPoly per face with zero seam.
    float bodyPriorScale = clamp(1.0 - uU5.y, 0.0, 1.0);
    float portraitPrior = evalPortraitPrior(uv, uU0.z, uU6, vec2(uU4.w, uU5.w), bodyPriorScale);
    if (uU5.z > 0.5) {
        portraitPrior = max(portraitPrior, evalPortraitPrior(uv, uU0.z, uU8, uU9.xy, uU9.z));
    }
    float faceM = 0.0; float rawPoly = 0.0; float exclM = 0.0; float hiM = 0.0; float pres = 0.0;
    if (uU0.w >= 7.5) {
        float priPres = clamp(uU0.w - 8.0, 0.0, 1.0);
        float secPres = (uU5.z > 0.5) ? clamp(uU9.w, 0.0, 1.0) : 0.0;
        float dPri = (uU6.z > 0.001 && uU6.w > 0.001)
            ? ellipseE(uv, uU6, vec2(uU4.w, uU5.w), max(uU0.z, 0.0001)) : 100.0;
        float dSec = (uU5.z > 0.5 && uU8.z > 0.001 && uU8.w > 0.001)
            ? ellipseE(uv, uU8, uU9.xy, max(uU0.z, 0.0001)) : 100.0;
        float localPres = (dSec < dPri) ? secPres : priPres;
        pres = localPres;
        faceM = sem.r;
        rawPoly = (localPres > 0.01) ? clamp(sem.r / localPres, 0.0, 1.0) : 0.0;
        exclM = sem.g * smoothstep(0.0, 0.02, localPres);
        hiM = sem.b;
    } else if (uU0.w >= 3.5) {
        pres = clamp(uU0.w - 4.0, 0.0, 1.0);
        // v3.9.7 (skin-k1/tone-k1/tone-m1): Keep exclM & rawPoly unscaled by ramping pres so lips/eyes/brows
        // retain full exclusion during reacquire and face/neck share identical linear weight pres (no 2p-p^2 seam).
        float polyActive = smoothstep(0.0, 0.02, pres);
        faceM = sem.r * pres;
        rawPoly = sem.r * polyActive;
        exclM = sem.g * polyActive;
        hiM = sem.b * pres;
    } else if (uU0.w > 0.0) {
        pres = clamp(uU0.w, 0.0, 1.0);
        vec2 em = faceMasks(uv, uU0.z, pres, uU6, vec2(uU4.w, uU5.w), uU7, uU8, uU9);
        faceM = em.x; rawPoly = em.x; exclM = em.y; hiM = em.x * 0.3;
    }
    float skinOnly = step(15.5, uU1.x);
    float style = uU1.x - skinOnly * 16.0;
    float yFine = max(luma(fineLow), 0.0001);
    float gate = skinWeight(fineLow);
    float chromaGate = smoothstep(0.045, 0.10, fineLow.r - fineLow.b);
    float relRB = (fineLow.r - fineLow.b) / max(yFine, 0.08);
    float relRG = (fineLow.r - fineLow.g) / max(yFine, 0.08);
    float maxF = max(max(fineLow.r, fineLow.g), fineLow.b);
    float minF = min(min(fineLow.r, fineLow.g), fineLow.b);
    float satF = (maxF - minF) / max(maxF, 0.001);
    // v3.10.11: Reject bright low-saturation white/off-white clothing while preserving bright fair skin (sat >= 0.175).
    float whiteClothGuard = 1.0 - smoothstep(0.68, 0.82, yFine) * (1.0 - smoothstep(0.125, 0.175, satF));
    float warmPoly = smoothstep(0.065, 0.165, relRB) *
        smoothstep(0.010, 0.065, relRG + 0.015);
    float polyGate = smoothstep(0.05, 0.14, yFine) *
        mix(0.90 * smoothstep(0.04, 0.22, rawPoly) * warmPoly, 1.0, smoothstep(0.0, 0.25, gate)) *
        mix(whiteClothGuard, 1.0, smoothstep(0.45, 0.75, rawPoly));
    // v3.9.3/v3.10.7/v3.10.11: Luminance-normalized body/neck skin gate with hemoglobin redness guard
    // and white-clothing guard suppresses warm/beige walls & white shirts while preserving fair/shaded/cool-LED skin.
    float normScale = clamp(0.68 / max(yFine, 0.14), 1.0, 3.0);
    float gateNorm = skinWeight(clamp(fineLow * normScale, 0.0, 1.0));
    float pinkRatio = (fineLow.r - fineLow.g) / max(fineLow.r - fineLow.b, 0.001);
    float hemoGate = max(smoothstep(0.51, 0.60, pinkRatio), smoothstep(0.15, 0.23, relRG));
    float rgGate = smoothstep(0.052, 0.092, relRG);
    float bodyChroma = smoothstep(0.090, 0.150, relRB) * rgGate * hemoGate;
    float bodyGate = max(gate * chromaGate * rgGate * hemoGate,
                         gateNorm * bodyChroma * smoothstep(0.16, 0.25, yFine)) * whiteClothGuard;
    // Protect clearly lit warm skin inside the inner face polygon from coarse 128x128 hairMask edge bleed
    // only along transition edges (smoothstep(0.05, 0.35, nonHair)) so high-confidence light/blonde bangs
    // (nonHair ~ 0) are never re-whitened as skin (v3.9.5 skin-n3) and outer feather rings stay gated.
    float hairSkinGuard = faceM * smoothstep(0.55, 0.85, rawPoly) * smoothstep(0.22, 0.36, yFine) * warmPoly;
    float effNonHair = max(nonHair, hairSkinGuard * smoothstep(0.05, 0.35, nonHair));
    float skin = clamp(faceM * polyGate + (1.0 - rawPoly) * bodyGate * portraitPrior * (1.0 - 0.70 * exclM), 0.0, 1.0) * effNonHair;
    vec3 guided = clamp(original.rgb * guidedA + guidedB, 0.0, 1.0);
    float yOrig = luma(original.rgb);
    float core = max(uU10.y, 0.005);
    float featureKeep = clamp(1.0 - exclM, 0.0, 1.0);
    float toneKeep = 1.0 - smoothstep(0.58, 0.88, exclM);
    float band = luma(fineLow - wideLow);
    float micro = luma(original.rgb - fineLow);
    vec3 color = original.rgb;
    if (uU1.y > 0.0) {
        float lowLightT = clamp(uU12.w, 0.0, 1.0);
        float hairLo = mix(0.022, 0.015, lowLightT);
        float hairHi = mix(0.065, 0.046, lowLightT);
        float hairStrand = smoothstep(hairLo, hairHi, luma(wideLow) - yOrig) * (1.0 - smoothstep(0.18, 0.34, yOrig));
        float bleedGuard = (1.0 - (1.0 - smoothstep(0.10, 0.18, yFine)) *
            smoothstep(0.045, 0.105, luma(guided) - yFine)) * (1.0 - 0.82 * hairStrand);
        // v3.9.6 (skin-m1): Prototype B anisotropic 1D line detector (0 extra taps): combines mean-contrast
        // anisotropy with min/mean bilateral symmetry to reject step edges & circular spot rims cleanly.
        float loLine = 0.025 + 2.5 * (core - 0.005);
        float dk = yFine - yOrig;
        float lineScore = 0.0;
        if (abs(dk) > loLine && skin > 0.01) {
            vec2 tx = uU0.xy;
            float sgn = dk >= 0.0 ? 1.0 : -1.0;
            float d0a = sgn * (luma(texture2D(uTex0, uv + vec2(tx.x, 0.0)).rgb) - yOrig);
            float d0b = sgn * (luma(texture2D(uTex0, uv - vec2(tx.x, 0.0)).rgb) - yOrig);
            float d1a = sgn * (luma(texture2D(uTex0, uv + vec2(0.0, tx.y)).rgb) - yOrig);
            float d1b = sgn * (luma(texture2D(uTex0, uv - vec2(0.0, tx.y)).rgb) - yOrig);
            float d2a = sgn * (luma(texture2D(uTex0, uv + tx).rgb) - yOrig);
            float d2b = sgn * (luma(texture2D(uTex0, uv - tx).rgb) - yOrig);
            float d3a = sgn * (luma(texture2D(uTex0, uv + vec2(tx.x, -tx.y)).rgb) - yOrig);
            float d3b = sgn * (luma(texture2D(uTex0, uv + vec2(-tx.x, tx.y)).rgb) - yOrig);
            vec4 lm = 0.5 * vec4(d0a + d0b, d1a + d1b, d2a + d2b, d3a + d3b);
            float pmaxMean = max(max(lm.x, lm.y), max(lm.z, lm.w));
            float pminMean = min(min(lm.x, lm.y), min(lm.z, lm.w));
            vec4 ln = max(vec4(min(d0a, d0b), min(d1a, d1b), min(d2a, d2b), min(d3a, d3b)), vec4(0.0));
            float pmaxMin = max(max(ln.x, ln.y), max(ln.z, ln.w));
            lineScore = smoothstep(0.45, 0.75, (pmaxMean - pminMean) / max(pmaxMean, 0.004)) *
                        smoothstep(0.35, 0.65, pmaxMin / max(pmaxMean, 0.004));
        }
        float darkKeep = smoothstep(loLine, loLine + 0.045, dk) * max(smoothstep(0.28, 0.58, guidedA), lineScore);
        float brightKeep = smoothstep(loLine + 0.01, loLine + 0.055, -dk) * lineScore;
        float fineDark = (1.0 - max(darkKeep, brightKeep)) * bleedGuard;
        float skinGateSmooth = skinOnly > 0.5 ? skin : 1.0;
        // v3.7.0 Pre-smooth isolated mid-band dark pore/blemish pre-lift (skips dark hair/lash/beard & flat skin)
        vec3 darkDef = max(guided - original.rgb, vec3(0.0));
        float spotDelta = length(darkDef);
        float spotBand = smoothstep(0.018, 0.055, spotDelta) * (1.0 - smoothstep(0.145, 0.240, spotDelta));
        float notDarkHair = smoothstep(0.14, 0.28, yOrig);
        float smoothRamp = smoothstep(0.0, 0.55, uU1.y);
        float spotLift = spotBand * notDarkHair * skinGateSmooth * featureKeep * fineDark * smoothRamp * 0.42;
        vec3 preLifted = mix(original.rgb, guided, spotLift);
        // Green-dominant perceptual range kernel resists indoor R/B chroma noise while preserving crisp features
        vec3 dEdge = preLifted - guided;
        float rEdge = sqrt(0.24 * dEdge.r * dEdge.r + 0.58 * dEdge.g * dEdge.g + 0.18 * dEdge.b * dEdge.b) * 1.73205 / 0.36;
        float rEdge2 = rEdge * rEdge;
        // v3.9.6/v3.9.8 (skin-1/skin-2/skin-m4/m7): Softened lowLightT denominator (0.85..0.72) & higher mid-high
        // detail retention prevent dark-light waxiness while preserving fine hair strands and micro-pores.
        float stage1 = clamp(uU1.y / mix(0.85, 0.72, lowLightT), 0.0, 1.0);
        float smoothCover = stage1 * (0.80 + 0.20 * stage1);
        float detailKeep = 1.0 - 0.44 * smoothstep(0.60, 1.0, uU1.y);
        float invEdge = 1.0 / (1.0 + rEdge2 * rEdge2);
        // v3.10.10: Prevent motion-blurred / lagged hair in guided from dragging lit non-highlight forehead darker.
        float darkBleed = max(yOrig - luma(guided), 0.0);
        float darkBleedGuard = 1.0 - smoothstep(0.055, 0.145, darkBleed) * (1.0 - smoothstep(0.76, 0.90, yOrig));
        float kBase = smoothCover * 0.96 * skinGateSmooth * featureKeep * fineDark * invEdge * darkBleedGuard;
        float kSpot = smoothstep(0.050, 0.090, spotDelta) * (1.0 - smoothstep(0.145, 0.240, spotDelta)) *
                      (1.0 - lineScore) * notDarkHair * featureKeep * fineDark * skinGateSmooth * smoothRamp * 0.90 * invEdge;
        float k = max(kBase, kSpot);
        float preMicro = luma(preLifted - fineLow);
        // v3.9.4 (skin-3): Asymmetric band clamp (-0.018..+0.035) reduces dark spot re-injection without hurting pores.
        float tex = clamp(band, -0.018, 0.035) * smoothstep(core, 2.5 * core, abs(band));
        float microTex = clamp(preMicro, -0.022, 0.022) * smoothstep(core * 0.85, core * 2.2, abs(preMicro));
        color = mix(preLifted, guided, k) + vec3((tex * mix(0.35, 0.85, uU1.w) + microTex * uU10.z) * k * detailKeep);
    }
    float mouthZone = 0.0;
    if (uU7.z > 0.001 && exclM > 0.25) {
        mouthZone = (1.0 - smoothstep(0.85, 1.45, ellipseE(uv, uU7, vec2(uU4.w, uU5.w), max(uU0.z, 0.0001)))) *
                    smoothstep(0.55, 0.88, exclM) * nonHair * pres;
    }
    if (uU2.y > 0.0) {
        // v3.7.0/v3.10.11 Log-compressed halo-free clarity with highlight/white-fabric undershoot suppression
        float gBand = (fineLow.g - wideLow.g) * 0.72 + band * 0.28;
        float absBand = abs(gBand);
        float logGrad = sign(gBand) * log(1.0 + 42.0 * absBand) / 42.0;
        float noiseGate = smoothstep(0.35 * core, 0.90 * core, absBand);
        float activity = noiseGate * mix(0.28, 1.0, smoothstep(1.1 * core, 3.2 * core, absBand));
        float region = mix(0.65, 1.0, exclM * pres) * (1.0 - 0.62 * skin * featureKeep * faceM);
        float nonExcl = 1.0 - exclM * pres;
        float ySharpHi = max(yOrig, yFine);
        float whiteSharpKeep = mix(1.0, whiteClothGuard, nonExcl);
        float hiNegKeep = (1.0 - 0.90 * smoothstep(0.70, 0.88, ySharpHi) * nonExcl) * (0.12 + 0.88 * whiteSharpKeep);
        float negCap = mix(-0.045, -0.012, max(mouthZone, smoothstep(0.10, 0.45, faceM))) * hiNegKeep;
        float sharpDelta = clamp(logGrad * 2.15, negCap, 0.068 * (0.35 + 0.65 * whiteSharpKeep));
        color += vec3(sharpDelta * activity * uU2.y * region);
    }
    color = clamp(color, 0.0, 1.0);
    float w = skin * toneKeep;
    if (uU3.z > 0.0 && w > 0.0) {
        float yCur = luma(color);
        float chCur = max(max(color.r, color.g), color.b) - min(min(color.r, color.g), color.b);
        float hotY = smoothstep(0.62, 0.90, yCur);
        float lowSat = 1.0 - smoothstep(0.08, 0.30, chCur);
        float tZone = mix(0.45, 1.0, clamp(hiM, 0.0, 1.0));
        float oilFace = smoothstep(0.10, 0.45, faceM);
        float oilMask = clamp(hotY * lowSat * tZone * w * oilFace * uU3.z, 0.0, 0.65);
        if (oilMask > 0.001) {
            vec3 matteRef = mix(color * 0.86, max(color * 0.82, min(color, guided * 0.94 + vec3(0.03, 0.02, 0.01))), step(0.001, uU1.y));
            float yMat = luma(matteRef);
            vec3 warmSkin = clamp(mix(matteRef, vec3(yMat * 1.06, yMat * 0.97, yMat * 0.90), 0.28), 0.0, 1.0);
            color = mix(color, warmSkin, oilMask);
        }
    }
    float globalLift = clamp(uU10.w + 0.55 * max(uU1.z, 0.0), 0.0, 0.95);
    if (globalLift > 0.001) {
        float yAmb = luma(color);
        float blackKeep = smoothstep(0.015, 0.085, yAmb);
        float hiProtect = 1.0 - 0.65 * smoothstep(0.72, 0.96, yAmb);
        float g = globalLift * blackKeep * hiProtect;
        float yNewAmb = yAmb * (1.0 + g) / (1.0 + g * yAmb);
        color *= yNewAmb / max(yAmb, 0.0001);
        float satRestore = 1.0 + clamp((yNewAmb - yAmb) * 0.45, 0.0, 0.08);
        color = vec3(yNewAmb) + (color - vec3(yNewAmb)) * satRestore;
        color = fitGamut(color, yNewAmb);
    } else if (uU1.z < -0.001) {
        // v3.9.4 (tone-12): Bidirectional brightness supports dimming via inverse Reinhard.
        float yAmb = luma(color);
        float bDim = clamp(-uU1.z, 0.0, 1.0) * 0.55;
        float yNewAmb = yAmb / (1.0 + bDim * (1.0 - yAmb));
        color *= yNewAmb / max(yAmb, 0.0001);
        color = fitGamut(color, yNewAmb);
    }
    if (uU3.x > 0.001) {
        float ySc = luma(color);
        float blackKeep = smoothstep(0.06, 0.22, ySc);
        float hiProtect = 1.0 - 0.85 * smoothstep(0.68, 0.92, ySc);
        float gSc = 0.16 * uU3.x * blackKeep * hiProtect * toneKeep;
        if (gSc > 0.0001) {
            float yNewSc = ySc * (1.0 + gSc) / (1.0 + gSc * ySc);
            color *= yNewSc / max(ySc, 0.0001);
            color = fitGamut(color, yNewSc);
        }
    }
    float yPre = luma(color);
    float relightFill = 0.22 * uU3.w * w * faceM * (1.0 - smoothstep(0.20, 0.55, yPre));
    float liftA = 0.82 * uU3.x * w + relightFill;
    float rosyA = 0.25 * uU3.y * w;
    float sculptPlane = max(hiM - 0.18 * faceM, -0.05 * smoothstep(0.45, 0.70, yPre) * faceM);
    float sculpt = (0.30 * uU2.x + 0.42 * uU3.w) * sculptPlane * w * faceM;
    if (liftA > 0.0 || rosyA > 0.0 || sculpt != 0.0) {
        float y0 = luma(color);
        if (uU3.x > 0.0) {
            float chroma = max(color.r - color.b, 0.02);
            float excess = smoothstep(0.32, 0.56, (color.g - color.b) / chroma);
            float target = color.b + 0.34 * chroma;
            color.g -= min(max(color.g - target, 0.0) * excess * 0.75 * uU3.x, 0.035) * w;
        }
        float y1 = max(luma(color), 0.0001);
        float shadowGate = smoothstep(0.04, 0.13, y0) * mix(0.80, 1.0, smoothstep(0.10, 0.30, y0));
        float hiRoll = 1.0 - 0.55 * smoothstep(0.78, 0.96, y0);
        float a = liftA * shadowGate * hiRoll;
        float y2 = y0 * (1.0 + a) / (1.0 + a * y0);
        if (sculpt != 0.0) {
            // v3.9.16 (#13): Keep s in [0, 1] so quadratic tone curve stays monotone and y2 <= 1.0.
            float s = clamp(0.5 + sculpt, 0.0, 1.0);
            y2 = clamp((1.0 - 2.0 * s) * y2 * y2 + 2.0 * s * y2, 0.0, 1.0);
        }
        color *= y2 / y1;
        if (uU3.x > 0.0) {
            // v3.9.8 (tone-7): Deep-skin porcelain washout guard (0 floor below y2=0.24) lifts dark skin warmly without grey cast.
            float coolW = clamp(uU3.x * w, 0.0, 1.0) * smoothstep(0.24, 0.58, y2);
            vec3 kPorcelain = vec3(1.0, 0.94, 0.90) / luma(vec3(1.0, 0.94, 0.90));
            vec3 ivory = min(y2 * kPorcelain, vec3(1.0));
            color = mix(color, ivory, 0.32 * coolW);
            y2 = luma(color);
        }
        if (rosyA > 0.0) {
            // v3.9.4 (tone-8): Luminance-normalized rose tint adds healthy pink hue instead of amplifying yellow chroma.
            vec3 kRose = vec3(1.0, 0.90, 0.93) / luma(vec3(1.0, 0.90, 0.93));
            color = mix(color, color * kRose, clamp(rosyA * 4.0 * y2 * (1.0 - y2) * 1.6, 0.0, 0.65));
        }
        color = fitGamut(color, y2);
    }
    float faceExp = clamp(uU3.x + 0.35 * uU3.w, 0.0, 1.35);
    if (mouthZone > 0.001 && (faceExp > 0.001 || uU3.y > 0.001)) {
        float yLip = luma(color);
        float redEx = color.r - max(color.g, color.b);
        float notSeam = smoothstep(0.125, 0.205, yLip);
        float notTeeth = 1.0 - smoothstep(0.42, 0.64, yLip) * (1.0 - smoothstep(0.025, 0.095, redEx));
        float careGate = mouthZone * notSeam * notTeeth;
        // v3.9.4 (tone-9): Trigger purple neutralization only on genuinely cyan/purple lips (b > max(g, 0.80*r))
        // and scale smoothly with faceExp so natural pink lips aren't pushed toward orange/coral.
        float careW = clamp(careGate * smoothstep(0.15, 0.80, faceExp), 0.0, 1.0);
        float purpleCast = max(color.b - max(color.g, 0.80 * color.r), 0.0);
        color.b = clamp(color.b - purpleCast * 0.50 * careW, 0.0, 1.0);
        float yCur = max(luma(color), 0.0001);
        float hiRoll = 1.0 - 0.72 * smoothstep(0.46, 0.74, yCur);
        float shadowFill = 0.20 * (1.0 - smoothstep(0.22, 0.42, yCur)) * clamp(faceExp + 0.35 * uU3.y, 0.0, 1.0);
        float lipA = (0.48 * faceExp * hiRoll + shadowFill) * careGate;
        float yNew = yCur * (1.0 + lipA) / (1.0 + lipA * yCur);
        color *= yNew / yCur;
        float satKeep = 1.0 + clamp((yNew - yCur) * 0.95, 0.0, 0.14);
        color = vec3(yNew) + (color - vec3(yNew)) * satKeep;
        float muddyGate = (1.0 - smoothstep(0.05, 0.15, redEx)) * (1.0 - smoothstep(0.28, 0.46, yCur)) * careGate;
        float warmNudge = clamp(muddyGate * (faceExp * 0.35 + uU3.y * 0.45) * 0.038, 0.0, 0.032);
        color.r = clamp(color.r + warmNudge, 0.0, 1.0);
        color.g = clamp(color.g + warmNudge * 0.22, 0.0, 1.0);
        color = fitGamut(color, luma(color));
    }
    float ySat = luma(color);
    color = mix(vec3(ySat), color, uU2.z);
    if (uU2.z > 1.0) { color = fitGamut(color, ySat); }
    color = mix(color, clamp(gradePro(color, style), 0.0, 1.0), uU2.w);
    color = clamp(color, 0.0, 1.0);
    if (uU10.x > 0.0) {
        float level = color.b * 63.0;
        vec3 low = texture2D(uTex3, lutCell(floor(level), color.rg)).rgb;
        vec3 high = texture2D(uTex3, lutCell(ceil(level), color.rg)).rgb;
        color = mix(color, mix(low, high, level - floor(level)), uU10.x);
    }
    // v3.9.4 (D6/gpuperf-9): Full 3x3 CAT02 WB matrix via uU4.xyz / uU11.xyz / uU12.xyz (flag uU11.w > 0.5)
    // matches standalone kPostAtmosphere bit-for-bit (0 DeltaE jump on layer toggle); falls back to diagonal uU4.xyz.
    if (uU11.w > 0.5) {
        color = clamp(vec3(dot(color, uU4.xyz), dot(color, uU11.xyz), dot(color, uU12.xyz)), 0.0, 1.0);
    } else if (uU4.x > 0.0001) {
        color = clamp(color * uU4.xyz, 0.0, 1.0);
    }
    float fusedGrain = fract(uU5.x);
    if (fusedGrain > 0.0001) {
        float grainPhase = floor(uU5.x) / 63.0;
        vec2 grid = max(0.5 / max(uU0.xy, vec2(0.00001)), vec2(64.0));
        vec2 p = mod(floor(uv * grid) + vec2(grainPhase * 37.0, grainPhase * 73.0), 256.0);
        float h = fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
        float s = clamp(fusedGrain, 0.0, 0.50);
        float yg = dot(color, vec3(0.299, 0.587, 0.114));
        float midW = smoothstep(0.05, 0.22, yg) * (1.0 - smoothstep(0.78, 0.96, yg));
        // v3.9.8 (tone-6): Zero-mean organic film grain preserves midtone exposure without grey washout.
        color = clamp(color + vec3((h - 0.5) * s * 0.24 * midW), 0.0, 1.0);
    }
    gl_FragColor = vec4(color, original.a);
}
)";

constexpr const char* kTemporalDenoiseFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
varying vec2 vTextureCoord;
void main() {
    vec4 current = texture2D(uTex0, vTextureCoord);
    vec3 previous = texture2D(uTex1, vTextureCoord).rgb;
    vec3 delta = abs(current.rgb - previous);
    float diff = max(max(delta.r, delta.g), delta.b);
    if (uU0.w > 0.0) {
        vec2 stepUv = vec2(uU0.w * 2.5, uU0.w * 2.5);
        vec3 d0 = abs(texture2D(uTex0, clamp(vTextureCoord + stepUv, 0.0, 1.0)).rgb -
                      texture2D(uTex1, clamp(vTextureCoord + stepUv, 0.0, 1.0)).rgb);
        vec3 d1 = abs(texture2D(uTex0, clamp(vTextureCoord - stepUv, 0.0, 1.0)).rgb -
                      texture2D(uTex1, clamp(vTextureCoord - stepUv, 0.0, 1.0)).rgb);
        vec3 d2 = abs(texture2D(uTex0, clamp(vTextureCoord + vec2(stepUv.x, -stepUv.y), 0.0, 1.0)).rgb -
                      texture2D(uTex1, clamp(vTextureCoord + vec2(stepUv.x, -stepUv.y), 0.0, 1.0)).rgb);
        vec3 d3 = abs(texture2D(uTex0, clamp(vTextureCoord + vec2(-stepUv.x, stepUv.y), 0.0, 1.0)).rgb -
                      texture2D(uTex1, clamp(vTextureCoord + vec2(-stepUv.x, stepUv.y), 0.0, 1.0)).rgb);
        vec3 dMax = max(max(d0, d1), max(d2, d3));
        diff = max(diff, max(max(dMax.r, dMax.g), dMax.b));
    }
    float weight = uU0.x * (1.0 - smoothstep(uU0.y, uU0.z, diff));
    gl_FragColor = vec4(mix(current.rgb, previous, weight), current.a);
}
)";

constexpr const char* kBgPremaskFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
uniform vec4 uU1;
varying vec2 vTextureCoord;
void main() {
    if (uU1.x > 0.0 && uU1.y > 0.0) {
        // v3.9.4 (gpuperf-10/seg-4): Exact 4x4 box premask downsample prevents high-frequency aliasing.
        vec2 d = uU1.xy;
        vec4 acc = vec4(0.0);
        vec2 uv0 = clamp(vTextureCoord + vec2(-d.x, -d.y), 0.0, 1.0);
        float bg0 = 1.0 - smoothstep(uU0.y, uU0.z, texture2D(uTex1, vec2(uv0.x, 1.0 - uv0.y)).r);
        acc += vec4(texture2D(uTex0, uv0).rgb * bg0, bg0);
        vec2 uv1 = clamp(vTextureCoord + vec2( d.x, -d.y), 0.0, 1.0);
        float bg1 = 1.0 - smoothstep(uU0.y, uU0.z, texture2D(uTex1, vec2(uv1.x, 1.0 - uv1.y)).r);
        acc += vec4(texture2D(uTex0, uv1).rgb * bg1, bg1);
        vec2 uv2 = clamp(vTextureCoord + vec2(-d.x,  d.y), 0.0, 1.0);
        float bg2 = 1.0 - smoothstep(uU0.y, uU0.z, texture2D(uTex1, vec2(uv2.x, 1.0 - uv2.y)).r);
        acc += vec4(texture2D(uTex0, uv2).rgb * bg2, bg2);
        vec2 uv3 = clamp(vTextureCoord + vec2( d.x,  d.y), 0.0, 1.0);
        float bg3 = 1.0 - smoothstep(uU0.y, uU0.z, texture2D(uTex1, vec2(uv3.x, 1.0 - uv3.y)).r);
        acc += vec4(texture2D(uTex0, uv3).rgb * bg3, bg3);
        gl_FragColor = acc * 0.25;
        return;
    }
    vec3 color = texture2D(uTex0, vTextureCoord).rgb;
    float person = texture2D(uTex1, vec2(vTextureCoord.x, 1.0 - vTextureCoord.y)).r;
    float bg = 1.0 - smoothstep(uU0.y, uU0.z, person);
    gl_FragColor = vec4(color * bg, bg);
}
)";

constexpr const char* kBgBlurFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform vec4 uU0;
varying vec2 vTextureCoord;
void main() {
    vec4 sum = texture2D(uTex0, vTextureCoord) * 0.2270270;
    sum += (texture2D(uTex0, vTextureCoord + uU0.xy * 1.3846154) + texture2D(uTex0, vTextureCoord - uU0.xy * 1.3846154)) * 0.3162162;
    sum += (texture2D(uTex0, vTextureCoord + uU0.xy * 3.2307692) + texture2D(uTex0, vTextureCoord - uU0.xy * 3.2307692)) * 0.0702703;
    gl_FragColor = sum;
}
)";

constexpr const char* kBgMixFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
varying vec2 vTextureCoord;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float ellipseE(vec2 uv, vec4 c, vec2 u, float aspect) {
    vec2 d = vec2(uv.x - c.x, (uv.y - c.y) / aspect);
    float a = clamp(dot(d, u) / max(c.z, 0.0001), -4.0, 4.0);
    float b = clamp(dot(d, vec2(-u.y, u.x)) / max(c.w, 0.0001), -4.0, 4.0);
    return a * a + b * b;
}
void main() {
    vec4 color = texture2D(uTex0, vTextureCoord);
    float person = texture2D(uTex2, vec2(vTextureCoord.x, 1.0 - vTextureCoord.y)).r;
    vec4 blurSample = texture2D(uTex1, vTextureCoord);
    vec3 blurred = blurSample.a > 0.02 ? clamp(blurSample.rgb / blurSample.a, 0.0, 1.0) : color.rgb;
    float head = 0.0;
    float faceCore = 0.0;
    if (uU2.w > 0.001) {
        float rFace = sqrt(ellipseE(vTextureCoord, uU1, uU2.xy, max(uU2.z, 0.0001)));
        head = 1.0 - smoothstep(2.0, 2.8, rFace);
        faceCore = (1.0 - smoothstep(0.84, 1.08, rFace)) * clamp(uU2.w, 0.0, 1.0) * 0.98;
    }
    if (uU4.z > 0.001) {
        float rFace2 = sqrt(ellipseE(vTextureCoord, uU3, uU4.xy, max(uU2.z, 0.0001)));
        head = max(head, 1.0 - smoothstep(2.0, 2.8, rFace2));
        faceCore = max(faceCore, (1.0 - smoothstep(0.84, 1.08, rFace2)) * clamp(uU4.z, 0.0, 1.0) * 0.98);
    }
    float fg = smoothstep(0.15, 0.30, abs(luma(color.rgb - blurred))) * smoothstep(0.02, 0.10, person) * head;
    float keep = max(max(smoothstep(uU0.y, uU0.z, person), uU0.w * fg), faceCore);
    gl_FragColor = vec4(mix(color.rgb, mix(blurred, color.rgb, keep), uU0.x), color.a);
}
)";

// uU0=(h00, h01, h02, hairShown), uU1=(h10, h11, h12, occShown), uU2=oval, uU3=(ax,ay,aspect,hasFace),
// uU4=(o00, o01, o02, hasSepOccAffine), uU5=(o10, o11, o12, personWeight), uU6=secOval, uU7=(secAx,secAy,hasSec,0)
constexpr const char* kHairAlphaFrag = LB_GLSL_PREC R"(
varying vec2 vSrc;
varying vec2 vDst;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
uniform vec4 uU6;
uniform vec4 uU7;
float ellipseE(vec2 p, vec4 o, vec2 a, float aspect) {
    vec2 d = vec2(p.x - o.x, (p.y - o.y) / aspect);
    float u = clamp(dot(d, a) / max(o.z, 0.0001), -4.0, 4.0);
    float v = clamp(dot(d, vec2(-a.y, a.x)) / max(o.w, 0.0001), -4.0, 4.0);
    return u * u + v * v;
}
void main() {
    float nonHair = 1.0;
    float inFace = 0.0;
    float beardShield = 0.0;
    bool hasFace = (uU3.w > 0.5 && uU3.w < 2.5);
    bool blurOnlyGuard = (uU3.w > 1.5);
    if (hasFace) {
        float asp = max(uU3.z, 0.0001);
        vec2 df = vec2(vDst.x - uU2.x, (vDst.y - uU2.y) / asp);
        float fa = clamp(dot(df, uU3.xy) / max(uU2.z, 0.0001), -4.0, 4.0);
        float fb = clamp(dot(df, vec2(-uU3.y, uU3.x)) / max(uU2.w, 0.0001), -4.0, 4.0);
        inFace = 1.0 - smoothstep(0.50, 1.0, fa * fa + fb * fb);
        beardShield = (1.0 - smoothstep(0.62, 0.90, abs(fa))) *
                      (1.0 - smoothstep(0.05, 0.34, fb));
    }
    if (uU7.z > 0.5) {
        float asp = max(uU3.z, 0.0001);
        vec2 df2 = vec2(vDst.x - uU6.x, (vDst.y - uU6.y) / asp);
        float fa2 = clamp(dot(df2, uU7.xy) / max(uU6.z, 0.0001), -4.0, 4.0);
        float fb2 = clamp(dot(df2, vec2(-uU7.y, uU7.x)) / max(uU6.w, 0.0001), -4.0, 4.0);
        inFace = max(inFace, 1.0 - smoothstep(0.50, 1.0, fa2 * fa2 + fb2 * fb2));
        beardShield = max(beardShield, (1.0 - smoothstep(0.62, 0.90, abs(fa2))) *
                                       (1.0 - smoothstep(0.05, 0.34, fb2)));
    }
    if (uU0.w > 0.001) {
        vec2 muv = vec2(uU0.x * vSrc.x + uU0.y * vSrc.y + uU0.z,
                        uU1.x * vSrc.x + uU1.y * vSrc.y + uU1.z);
        float inBounds = step(0.0, muv.x) * step(muv.x, 1.0) * step(0.0, muv.y) * step(muv.y, 1.0);
        float hair = texture2D(uTex0, vec2(muv.x, 1.0 - muv.y)).r * inBounds;
        float h = 0.0;
        if (blurOnlyGuard) {
            // v3.9.8 (skin-d2): Protect high-confidence hair outside face while keeping forehead 100% hole-free.
            h = smoothstep(0.72, 0.90, hair) * (1.0 - inFace) * (1.0 - beardShield);
        } else {
            float bias = 0.15 * inFace;
            h = smoothstep(0.35 + bias, 0.65 + bias, hair) * (1.0 - beardShield);
        }
        nonHair = clamp(1.0 - uU0.w * h, 0.0, 1.0);
    }
    if (uU1.w > 0.001) {
        // v3.9.4 (C5/seg-2): Use independent occlusion timestamp affine (uU4/uU5) when provided.
        vec3 oa0 = (uU4.w > 0.5) ? uU4.xyz : uU0.xyz;
        vec3 oa1 = (uU4.w > 0.5) ? uU5.xyz : uU1.xyz;
        vec2 ouv = vec2(oa0.x * vSrc.x + oa0.y * vSrc.y + oa0.z,
                        oa1.x * vSrc.x + oa1.y * vSrc.y + oa1.z);
        float occIn = step(0.0, ouv.x) * step(ouv.x, 1.0) * step(0.0, ouv.y) * step(ouv.y, 1.0);
        float occ = mix(1.0, texture2D(uTex1, vec2(ouv.x, 1.0 - ouv.y)).r, occIn);
        nonHair *= mix(1.0, smoothstep(0.25, 0.70, occ), clamp(uU1.w, 0.0, 1.0));
    } else if (uU5.w > 0.001) {
        // v3.9.8/v3.10.10 (skin-5/tone-v1): Constrain outside-face alpha by affine-compensated 6-class/portrait person probability.
        vec2 puv = vDst;
        float pIn = 1.0;
        if (uU4.w > 0.5) {
            puv = vec2(uU4.x * vSrc.x + uU4.y * vSrc.y + uU4.z,
                       uU5.x * vSrc.x + uU5.y * vSrc.y + uU5.z);
            pIn = step(0.0, puv.x) * step(puv.x, 1.0) * step(0.0, puv.y) * step(puv.y, 1.0);
        }
        vec2 cPuv = clamp(puv, 0.0, 1.0);
        float personProb = mix(1.0, texture2D(uTex1, vec2(cPuv.x, 1.0 - cPuv.y)).r, pIn);
        float personKeep = max(inFace, smoothstep(0.38, 0.68, personProb));
        nonHair *= mix(1.0, personKeep, clamp(uU5.w, 0.0, 1.0));
    }
    gl_FragColor = vec4(0.0, 0.0, 0.0, nonHair);
}
)";

// Renders in top-down mask space matching personMaskTex so downstream BgPremask/BgMix/BgVirtualMix sample identically.
// uU0=(a00, a01, a02, shown), uU1=(a10, a11, a12, 0), uU2=oval, uU3=(ax,ay,aspect,hasFace),
// uU4=secOval, uU5=(secAx, secAy, hasSec, 0)
constexpr const char* kBgHairMergeFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
float ellipseE(vec2 p, vec4 o, vec2 a, float aspect) {
    vec2 d = vec2(p.x - o.x, (p.y - o.y) / aspect);
    float u = clamp(dot(d, a) / max(o.z, 0.0001), -4.0, 4.0);
    float v = clamp(dot(d, vec2(-a.y, a.x)) / max(o.w, 0.0001), -4.0, 4.0);
    return u * u + v * v;
}
void main() {
    float person = texture2D(uTex0, vTextureCoord).r;
    vec2 dispUv = vec2(vTextureCoord.x, 1.0 - vTextureCoord.y);
    vec2 muv = vec2(uU0.x * dispUv.x + uU0.y * dispUv.y + uU0.z,
                    uU1.x * dispUv.x + uU1.y * dispUv.y + uU1.z);
    float inBounds = step(0.0, muv.x) * step(muv.x, 1.0) * step(0.0, muv.y) * step(muv.y, 1.0);
    float hair = texture2D(uTex1, vec2(muv.x, 1.0 - muv.y)).r * inBounds;
    bool hasPri = (uU3.w > 0.5);
    bool hasSec = (uU5.z > 0.5);
    float head = 1.0;
    if (hasPri || hasSec) {
        float asp = max(uU3.z, 0.0001);
        head = 0.0;
        if (hasPri) head = max(head, 1.0 - smoothstep(2.0, 2.8, sqrt(ellipseE(dispUv, uU2, uU3.xy, asp))));
        if (hasSec) head = max(head, 1.0 - smoothstep(2.0, 2.8, sqrt(ellipseE(dispUv, uU4, uU5.xy, asp))));
    }
    float merged = max(person, head * uU0.w * smoothstep(0.30, 0.65, hair));
    gl_FragColor = vec4(merged, merged, merged, 1.0);
}
)";

// uU0=(strength, lo, hi, primaryFacePresence), uU1=(uvScaleX, uvScaleY, uvOffX, uvOffY),
// uU2=oval, uU3=(ax, ay, aspect, secFacePresence), uU4=secOval, uU5=(secAx, secAy, 0, 0)
constexpr const char* kBgVirtualMixFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
float personAnchorShield(vec2 uv, vec4 o, vec2 u, float aspect, float presence) {
    if (presence <= 0.001) return 0.0;
    vec2 d = vec2(uv.x - o.x, (uv.y - o.y) / aspect);
    float a = clamp(dot(d, u) / max(o.z, 0.0001), -6.0, 6.0);
    float b = clamp(dot(d, vec2(-u.y, u.x)) / max(o.w, 0.0001), -6.0, 6.0);
    float jawT = clamp((-b - 0.05) / 0.75, 0.0, 1.0);
    float browT = clamp((b - 0.25) / 0.55, 0.0, 1.0);
    float halfW = mix(0.66, 0.34, jawT) * (1.0 - 0.25 * browT);
    vec2 q = vec2(a / max(halfW, 0.15), (b + 0.04) / 0.68);
    float rShield = sqrt(dot(q, q));
    float faceCore = (1.0 - smoothstep(0.72, 0.92, rShield)) * 0.98;
    float down = -b;
    float neckBand = smoothstep(0.65, 0.88, down) * (1.0 - smoothstep(1.32, 1.54, down));
    float neckCore = neckBand * (1.0 - smoothstep(0.28, 0.42, abs(a))) * 0.97;
    return clamp(max(faceCore, neckCore) * presence, 0.0, 1.0);
}
void main() {
    vec4 color = texture2D(uTex0, vTextureCoord);
    vec2 bgUv = clamp(vec2(vTextureCoord.x * uU1.x + uU1.z, (1.0 - vTextureCoord.y) * uU1.y + uU1.w), 0.0, 1.0);
    vec3 vbg = texture2D(uTex1, bgUv).rgb;
    float person = texture2D(uTex2, vec2(vTextureCoord.x, 1.0 - vTextureCoord.y)).r;
    float asp = max(uU3.z, 0.0001);
    float shield0 = personAnchorShield(vTextureCoord, uU2, uU3.xy, asp, clamp(uU0.w, 0.0, 1.0));
    float shield1 = personAnchorShield(vTextureCoord, uU4, uU5.xy, asp, clamp(uU3.w, 0.0, 1.0));
    float keep = clamp(max(smoothstep(uU0.y, uU0.z, person), max(shield0, shield1)), 0.0, 1.0);
    // Dark-Halo Despill + Light Wrap strictly on translucent boundary (0% effect on pure bg or solid fg)
    vec2 wrapD = vec2(0.020, 0.020);
    vec3 vbgAmb = 0.20 * (
        vbg +
        texture2D(uTex1, clamp(bgUv + vec2( wrapD.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(-wrapD.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(0.0,  wrapD.y), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(0.0, -wrapD.y), 0.0, 1.0)).rgb
    );
    float edgeBand = smoothstep(0.05, 0.45, keep) * (1.0 - smoothstep(0.55, 0.92, keep));
    float darkBgSpill = clamp((dot(vbgAmb, vec3(0.299, 0.587, 0.114)) -
                               dot(color.rgb, vec3(0.299, 0.587, 0.114))) * 1.6, 0.0, 1.0);
    vec3 despilled = mix(color.rgb, max(color.rgb, mix(color.rgb, vbgAmb, 0.65)),
                         edgeBand * (1.0 - keep) * darkBgSpill * 0.85);
    vec3 rimGlow = max(despilled, vbgAmb * 0.90);
    vec3 fgWrapped = mix(despilled, mix(rimGlow, vbgAmb, 0.14), edgeBand * 0.14);
    gl_FragColor = vec4(mix(color.rgb, mix(vbg, fgWrapped, keep), uU0.x), color.a);
}
)";

// uU0=(opacity, 0, 0, 0)
constexpr const char* kStickerQuadFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform vec4 uU0;
void main() {
    vec4 s = texture2D(uTex0, vTextureCoord);
    gl_FragColor = vec4(s.rgb, s.a * uU0.x);
}
)";

// P2: Dual-scale RGB-guided joint bilateral + contrast-gated dark-halo snap + gradient-normalized temporal matte.
// Operates in top-down mask space matching personMaskTex / rtBgHair_.
// uTex0=curMask(top-down), uTex1=curRgb(bottom-up), uTex2=prevMask(top-down), uTex3=prevRgb(bottom-up)
// uU0=(texelX, texelY, temporalWeight, hasHistory), uU1=(sigmaColor, motionLo, motionHi, 0)
constexpr const char* kMatteRefineFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform sampler2D uTex3;
uniform vec4 uU0;
uniform vec4 uU1;
void main() {
    vec2 muv = vTextureCoord;
    vec2 ruv = vec2(vTextureCoord.x, 1.0 - vTextureCoord.y);
    float cMask = texture2D(uTex0, muv).r;
    vec3 cRgb = texture2D(uTex1, ruv).rgb;
    float inv2Sig2 = 0.5 / max(uU1.x * uU1.x, 0.0005);
    vec2 dIn = uU0.xy * 1.6;
    vec2 dOut = uU0.xy * 4.2;
    float sumW = 0.85;
    float sumM = cMask * 0.85;
    float minSameBg = 1.0;
    float contrastFg = 0.0;
    float spatialGrad = 0.0;

    vec2 o0 = vec2(-dIn.x, -dIn.y);
    vec3 dc0 = texture2D(uTex1, clamp(ruv + vec2(o0.x, -o0.y), 0.0, 1.0)).rgb - cRgb;
    float m0 = texture2D(uTex0, clamp(muv + o0, 0.0, 1.0)).r;
    float w0 = exp(-dot(dc0, dc0) * inv2Sig2);
    sumW += w0; sumM += w0 * m0;
    minSameBg = min(minSameBg, mix(1.0, m0, w0));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m0) * smoothstep(0.10, 0.22, length(dc0)));
    vec3 ad0 = abs(dc0);
    spatialGrad = max(spatialGrad, max(ad0.r, max(ad0.g, ad0.b)));

    vec2 o1 = vec2(dIn.x, -dIn.y);
    vec3 dc1 = texture2D(uTex1, clamp(ruv + vec2(o1.x, -o1.y), 0.0, 1.0)).rgb - cRgb;
    float m1 = texture2D(uTex0, clamp(muv + o1, 0.0, 1.0)).r;
    float w1 = exp(-dot(dc1, dc1) * inv2Sig2);
    sumW += w1; sumM += w1 * m1;
    minSameBg = min(minSameBg, mix(1.0, m1, w1));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m1) * smoothstep(0.10, 0.22, length(dc1)));
    vec3 ad1 = abs(dc1);
    spatialGrad = max(spatialGrad, max(ad1.r, max(ad1.g, ad1.b)));

    vec2 o2 = vec2(-dIn.x, dIn.y);
    vec3 dc2 = texture2D(uTex1, clamp(ruv + vec2(o2.x, -o2.y), 0.0, 1.0)).rgb - cRgb;
    float m2 = texture2D(uTex0, clamp(muv + o2, 0.0, 1.0)).r;
    float w2 = exp(-dot(dc2, dc2) * inv2Sig2);
    sumW += w2; sumM += w2 * m2;
    minSameBg = min(minSameBg, mix(1.0, m2, w2));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m2) * smoothstep(0.10, 0.22, length(dc2)));
    vec3 ad2 = abs(dc2);
    spatialGrad = max(spatialGrad, max(ad2.r, max(ad2.g, ad2.b)));

    vec2 o3 = vec2(dIn.x, dIn.y);
    vec3 dc3 = texture2D(uTex1, clamp(ruv + vec2(o3.x, -o3.y), 0.0, 1.0)).rgb - cRgb;
    float m3 = texture2D(uTex0, clamp(muv + o3, 0.0, 1.0)).r;
    float w3 = exp(-dot(dc3, dc3) * inv2Sig2);
    sumW += w3; sumM += w3 * m3;
    minSameBg = min(minSameBg, mix(1.0, m3, w3));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m3) * smoothstep(0.10, 0.22, length(dc3)));
    vec3 ad3 = abs(dc3);
    spatialGrad = max(spatialGrad, max(ad3.r, max(ad3.g, ad3.b)));

    vec2 o4 = vec2(-dOut.x, 0.0);
    vec3 dc4 = texture2D(uTex1, clamp(ruv + vec2(o4.x, 0.0), 0.0, 1.0)).rgb - cRgb;
    float m4 = texture2D(uTex0, clamp(muv + o4, 0.0, 1.0)).r;
    float w4 = exp(-dot(dc4, dc4) * inv2Sig2);
    sumW += w4; sumM += w4 * m4;
    minSameBg = min(minSameBg, mix(1.0, m4, w4));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m4) * smoothstep(0.10, 0.22, length(dc4)));

    vec2 o5 = vec2(dOut.x, 0.0);
    vec3 dc5 = texture2D(uTex1, clamp(ruv + vec2(o5.x, 0.0), 0.0, 1.0)).rgb - cRgb;
    float m5 = texture2D(uTex0, clamp(muv + o5, 0.0, 1.0)).r;
    float w5 = exp(-dot(dc5, dc5) * inv2Sig2);
    sumW += w5; sumM += w5 * m5;
    minSameBg = min(minSameBg, mix(1.0, m5, w5));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m5) * smoothstep(0.10, 0.22, length(dc5)));

    vec2 o6 = vec2(0.0, -dOut.y);
    vec3 dc6 = texture2D(uTex1, clamp(ruv + vec2(0.0, -o6.y), 0.0, 1.0)).rgb - cRgb;
    float m6 = texture2D(uTex0, clamp(muv + o6, 0.0, 1.0)).r;
    float w6 = exp(-dot(dc6, dc6) * inv2Sig2);
    sumW += w6; sumM += w6 * m6;
    minSameBg = min(minSameBg, mix(1.0, m6, w6));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m6) * smoothstep(0.10, 0.22, length(dc6)));

    vec2 o7 = vec2(0.0, dOut.y);
    vec3 dc7 = texture2D(uTex1, clamp(ruv + vec2(0.0, -o7.y), 0.0, 1.0)).rgb - cRgb;
    float m7 = texture2D(uTex0, clamp(muv + o7, 0.0, 1.0)).r;
    float w7 = exp(-dot(dc7, dc7) * inv2Sig2);
    sumW += w7; sumM += w7 * m7;
    minSameBg = min(minSameBg, mix(1.0, m7, w7));
    contrastFg = max(contrastFg, smoothstep(0.72, 0.92, m7) * smoothstep(0.10, 0.22, length(dc7)));

    float bilat = clamp(sumM / sumW, 0.0, 1.0);
    float haloZone = 1.0 - smoothstep(0.86, 0.96, bilat);
    float guidedMask = mix(bilat, min(bilat, minSameBg), contrastFg * haloZone);
    float outMask = guidedMask;
    if (uU0.w > 0.5 && uU0.z > 0.001) {
        float pMask = texture2D(uTex2, muv).r;
        vec3 pRgb = texture2D(uTex3, ruv).rgb;
        vec3 pRgb0 = texture2D(uTex3, clamp(ruv + vec2(o0.x, -o0.y), 0.0, 1.0)).rgb;
        vec3 pRgb3 = texture2D(uTex3, clamp(ruv + vec2(o3.x, -o3.y), 0.0, 1.0)).rgb;
        vec3 dC = abs(cRgb - pRgb);
        vec3 d0 = abs((dc0 + cRgb) - pRgb0);
        vec3 d3 = abs((dc3 + cRgb) - pRgb3);
        float rgbDiff = max(max(dC.r, max(dC.g, dC.b)),
                        0.75 * max(max(d0.r, max(d0.g, d0.b)), max(d3.r, max(d3.g, d3.b))));
        // v3.9.8 (seg-9): Symmetric edge motion release (both fast arm expansion and retreat) & lighter spatialGrad clamp.
        float effRgbDiff = max(rgbDiff - 0.26 * spatialGrad, 0.0);
        float shrinkClear = max(abs(pMask - guidedMask) - 0.42, 0.0) * 0.16;
        float motion = max(effRgbDiff, shrinkClear);
        // v3.9.4 (seg-7): Release temporal hold on large mask transitions accompanied by above-noise RGB change.
        float lowContrastRelease = smoothstep(0.35, 0.70, abs(guidedMask - pMask)) * smoothstep(0.008, 0.025, rgbDiff);
        float keep = uU0.z * (1.0 - smoothstep(uU1.y, uU1.z, motion)) * (1.0 - lowContrastRelease);
        outMask = mix(guidedMask, pMask, keep);
    }
    // v3.9.7 (segmentation-k1/gpuperf-k1): Smooth spatial blend to raw cMask via uU1.w before pass skip.
    outMask = mix(cMask, outMask, clamp(uU1.w, 0.0, 1.0));
    gl_FragColor = vec4(outMask, outMask, outMask, 1.0);
}
)";

// P3: Multi-scale isolated blemish / acne / redness healer strictly inside face skin mask.
// uTex0=currentRgb, uTex1=rtSkinMask_ (R=faceM, G=exclM, A=nonHair*occ)
// uU0=(texelX, texelY, strength, presence)
constexpr const char* kBlemishHealFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
float luma7(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    vec2 uv = vTextureCoord;
    vec4 orig = texture2D(uTex0, uv);
    vec4 sem = texture2D(uTex1, uv);
    float skinMask = sem.r * (1.0 - sem.g) * clamp(sem.a * 1.04 - 0.02, 0.0, 1.0) * uU0.w;
    if (skinMask <= 0.01 || uU0.z <= 0.001) {
        gl_FragColor = orig;
        return;
    }
    vec2 r = uU0.xy * 5.5;
    vec2 rd = r * 0.7071;
    vec3 s0 = texture2D(uTex0, clamp(uv + vec2( r.x, 0.0), 0.0, 1.0)).rgb;
    vec3 s1 = texture2D(uTex0, clamp(uv + vec2(-r.x, 0.0), 0.0, 1.0)).rgb;
    vec3 s2 = texture2D(uTex0, clamp(uv + vec2(0.0,  r.y), 0.0, 1.0)).rgb;
    vec3 s3 = texture2D(uTex0, clamp(uv + vec2(0.0, -r.y), 0.0, 1.0)).rgb;
    vec3 s4 = texture2D(uTex0, clamp(uv + vec2( rd.x,  rd.y), 0.0, 1.0)).rgb;
    vec3 s5 = texture2D(uTex0, clamp(uv + vec2(-rd.x,  rd.y), 0.0, 1.0)).rgb;
    vec3 s6 = texture2D(uTex0, clamp(uv + vec2( rd.x, -rd.y), 0.0, 1.0)).rgb;
    vec3 s7 = texture2D(uTex0, clamp(uv + vec2(-rd.x, -rd.y), 0.0, 1.0)).rgb;
    vec3 ringAvg = (s0 + s1 + s2 + s3 + s4 + s5 + s6 + s7) * 0.125;

    vec3 d0 = s0 - ringAvg; vec3 d1 = s1 - ringAvg;
    vec3 d2 = s2 - ringAvg; vec3 d3 = s3 - ringAvg;
    float spread = 0.25 * (
        sqrt(0.24 * d0.r * d0.r + 0.58 * d0.g * d0.g + 0.18 * d0.b * d0.b) +
        sqrt(0.24 * d1.r * d1.r + 0.58 * d1.g * d1.g + 0.18 * d1.b * d1.b) +
        sqrt(0.24 * d2.r * d2.r + 0.58 * d2.g * d2.g + 0.18 * d2.b * d2.b) +
        sqrt(0.24 * d3.r * d3.r + 0.58 * d3.g * d3.g + 0.18 * d3.b * d3.b)
    ) * 1.73205;
    float yC = luma7(orig.rgb);
    float yR = luma7(ringAvg);
    float darkDeficit = max(yR - yC, 0.0);
    float redC = orig.r - 0.5 * (orig.g + orig.b);
    float redR = ringAvg.r - 0.5 * (ringAvg.g + ringAvg.b);
    float redExcess = max(redC - redR, 0.0);

    // v3.9.8 (skin-6): Anisotropic line/stubble guard + dual-scale 10.5px outer ring for larger acne marks.
    float pH = max(0.5 * (luma7(s0) + luma7(s1)) - yC, 0.0);
    float pV = max(0.5 * (luma7(s2) + luma7(s3)) - yC, 0.0);
    float pD1 = max(0.5 * (luma7(s4) + luma7(s7)) - yC, 0.0);
    float pD2 = max(0.5 * (luma7(s5) + luma7(s6)) - yC, 0.0);
    float minAxis = min(min(pH, pV), min(pD1, pD2));
    float maxAxis = max(max(pH, pV), max(pD1, pD2));
    float anisoGuard = mix(1.0, smoothstep(0.05, 0.35, minAxis / max(maxAxis, 0.005)),
                           smoothstep(0.025, 0.070, darkDeficit));

    float uniformRing = 1.0 - smoothstep(0.055, 0.145, spread);
    float spot1 = max(smoothstep(0.032, 0.110, darkDeficit), smoothstep(0.028, 0.095, redExcess)) *
                  uniformRing * anisoGuard;

    vec2 r2 = uU0.xy * 10.5;
    vec2 rd2 = r2 * 0.7071;
    vec3 o0 = texture2D(uTex0, clamp(uv + vec2( r2.x, 0.0), 0.0, 1.0)).rgb;
    vec3 o1 = texture2D(uTex0, clamp(uv + vec2(-r2.x, 0.0), 0.0, 1.0)).rgb;
    vec3 o2 = texture2D(uTex0, clamp(uv + vec2(0.0,  r2.y), 0.0, 1.0)).rgb;
    vec3 o3 = texture2D(uTex0, clamp(uv + vec2(0.0, -r2.y), 0.0, 1.0)).rgb;
    vec3 o4 = texture2D(uTex0, clamp(uv + vec2( rd2.x,  rd2.y), 0.0, 1.0)).rgb;
    vec3 o5 = texture2D(uTex0, clamp(uv + vec2(-rd2.x,  rd2.y), 0.0, 1.0)).rgb;
    vec3 o6 = texture2D(uTex0, clamp(uv + vec2( rd2.x, -rd2.y), 0.0, 1.0)).rgb;
    vec3 o7 = texture2D(uTex0, clamp(uv + vec2(-rd2.x, -rd2.y), 0.0, 1.0)).rgb;
    vec3 ringAvg2 = (o0 + o1 + o2 + o3 + o4 + o5 + o6 + o7) * 0.125;
    vec3 od0 = o0 - ringAvg2; vec3 od1 = o1 - ringAvg2;
    vec3 od2 = o2 - ringAvg2; vec3 od3 = o3 - ringAvg2;
    float spread2 = 0.25 * (
        sqrt(0.24 * od0.r * od0.r + 0.58 * od0.g * od0.g + 0.18 * od0.b * od0.b) +
        sqrt(0.24 * od1.r * od1.r + 0.58 * od1.g * od1.g + 0.18 * od1.b * od1.b) +
        sqrt(0.24 * od2.r * od2.r + 0.58 * od2.g * od2.g + 0.18 * od2.b * od2.b) +
        sqrt(0.24 * od3.r * od3.r + 0.58 * od3.g * od3.g + 0.18 * od3.b * od3.b)
    ) * 1.73205;
    float yR2 = luma7(ringAvg2);
    float redR2 = ringAvg2.r - 0.5 * (ringAvg2.g + ringAvg2.b);
    float darkDef2 = max(yR2 - yC, 0.0);
    float redEx2 = max(redC - redR2, 0.0);
    float oH = max(0.5 * (luma7(o0) + luma7(o1)) - yC, 0.0);
    float oV = max(0.5 * (luma7(o2) + luma7(o3)) - yC, 0.0);
    float oD1 = max(0.5 * (luma7(o4) + luma7(o7)) - yC, 0.0);
    float oD2 = max(0.5 * (luma7(o5) + luma7(o6)) - yC, 0.0);
    float oMinAxis = min(min(oH, oV), min(oD1, oD2));
    float oMaxAxis = max(max(oH, oV), max(oD1, oD2));
    float aniso2 = mix(1.0, smoothstep(0.08, 0.40, oMinAxis / max(oMaxAxis, 0.005)),
                       smoothstep(0.025, 0.070, darkDef2));
    // v3.9.9: Reject diagonal stubble/hairs & small dots on the 10.5px ring via inner isotropy & body extent.
    float innerIsotropic = 1.0 - smoothstep(0.06, 0.16, maxAxis - minAxis);
    float largeBody = smoothstep(0.015, 0.055, max(yR2 - yR, redR - redR2));
    float spot2 = max(smoothstep(0.036, 0.120, darkDef2), smoothstep(0.032, 0.105, redEx2)) *
                  (1.0 - smoothstep(0.055, 0.140, spread2)) * aniso2 * innerIsotropic * largeBody;

    float spot = max(spot1, spot2);
    float outerW = smoothstep(0.05, 0.35, spot2 - spot1 * 0.65);
    vec3 healTarget = mix(ringAvg, ringAvg2, outerW);
    float notBlack = smoothstep(0.08, 0.18, yC);
    float healAlpha = clamp(spot * notBlack * skinMask * uU0.z * 0.92, 0.0, 0.90);
    gl_FragColor = vec4(mix(orig.rgb, healTarget, healAlpha), orig.a);
}
)";

// P3: Pluggable Face-ROI Neural Residual Delta Fusion (RGBA8, 0.5=zero delta, A=confidence mask)
// uTex0=currentRgb, uTex1=aiResidualTex(top-down ROI), uTex2=rtSkinMask_
// uU0=(roiLeft, roiTop, roiWidth, roiHeight), uU1=(strength, hasSkinMask, 0, 0)
constexpr const char* kAiResidualBlendFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
void main() {
    vec4 base = texture2D(uTex0, vTextureCoord);
    vec2 topUv = vec2(vTextureCoord.x, 1.0 - vTextureCoord.y);
    vec2 roiUv = (topUv - uU0.xy) / max(uU0.zw, vec2(0.001));
    if (roiUv.x <= 0.0 || roiUv.x >= 1.0 || roiUv.y <= 0.0 || roiUv.y >= 1.0 || uU1.x <= 0.001) {
        gl_FragColor = base;
        return;
    }
    float edge = smoothstep(0.0, 0.06, roiUv.x) * (1.0 - smoothstep(0.94, 1.0, roiUv.x)) *
                 smoothstep(0.0, 0.06, roiUv.y) * (1.0 - smoothstep(0.94, 1.0, roiUv.y));
    vec4 res = texture2D(uTex1, clamp(roiUv, 0.0, 1.0));
    vec4 sem = texture2D(uTex2, vTextureCoord);
    float semMask = mix(1.0, sem.r * (1.0 - sem.g) * clamp(sem.a * 1.04 - 0.02, 0.0, 1.0), uU1.y);
    vec3 delta = (res.rgb - vec3(0.5)) * 0.50;
    vec3 outRgb = clamp(base.rgb + delta * (res.a * edge * semMask * uU1.x), 0.0, 1.0);
    gl_FragColor = vec4(outRgb, base.a);
}
)";

// P4: 3D head-occluder depth shell (higher depth = closer to camera)
constexpr const char* kHeadDepthShellFrag = LB_GLSL_PREC R"(
varying float vDepth;
void main() {
    float d = clamp(vDepth, 0.0, 1.0);
    gl_FragColor = vec4(d, d, d, 1.0);
}
)";

// P4: 3D perspective AR accessory quad with head-depth soft occlusion
// uTex0=accessoryRgba, uTex1=rtHeadDepth_
// uU0=(opacity, headOcclusionEnable, 0, 0)
constexpr const char* kAr3dMeshFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
varying vec2 vScreenUv;
varying float vDepth;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
void main() {
    vec4 s = texture2D(uTex0, vTextureCoord);
    float a = s.a * uU0.x;
    if (a <= 0.002) { discard; }
    if (uU0.y > 0.5) {
        float headD = texture2D(uTex1, clamp(vScreenUv, 0.0, 1.0)).r;
        float vis = smoothstep(headD - 0.030, headD - 0.004, vDepth);
        a *= vis;
        if (a <= 0.002) { discard; }
    }
    gl_FragColor = vec4(s.rgb, clamp(a, 0.0, 1.0));
}
)";

// v3.4/v3.6.13: Real-time strand-preserving salon hair dyeing (RGB-guided boundary matting + uniform dark-hair bleach curve + micro-strand detail) & dual-lobe Angel-Ring sheen
// uTex0=currentRgb, uTex1=hairMaskTex(top-down), uTex2=rtSkinMask_
// uU0=(a00, a01, a02, hairDye), uU1=(a10, a11, a12, hairShine)
// uU2=(dyeR, dyeG, dyeB, hasFacePoly), uU3=(crownCx, crownCy, crownRx, crownRy), uU4=(axisUx, axisUy, aspect, signedYaw), uU5=(texelX, texelY, matteRadU, matteRadV)
constexpr const char* kHairDyeFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
float lumaHair(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 fitHairGamut(vec3 c, float y) {
    float hi = max(max(c.r, c.g), c.b);
    float lo = min(min(c.r, c.g), c.b);
    float s = 1.0;
    if (hi > 1.0) s = min(s, (1.0 - y) / max(hi - y, 0.0001));
    if (lo < 0.0) s = min(s, y / max(y - lo, 0.0001));
    return vec3(y) + (c - vec3(y)) * s;
}
void main() {
    vec2 uv = vTextureCoord;
    vec4 orig = texture2D(uTex0, uv);
    vec2 muv = vec2(uU0.x * uv.x + uU0.y * uv.y + uU0.z,
                    uU1.x * uv.x + uU1.y * uv.y + uU1.z);
    float inBounds = step(0.0, muv.x) * step(muv.x, 1.0) * step(0.0, muv.y) * step(muv.y, 1.0);
    float rawHair = texture2D(uTex1, vec2(clamp(muv.x, 0.0, 1.0), 1.0 - clamp(muv.y, 0.0, 1.0))).r * inBounds;
    float refinedHair = rawHair;
    if (uU5.z > 0.0001 && uU5.w > 0.0001) {
        vec2 duX = vec2(uU5.z, 0.0);
        vec2 duY = vec2(0.0, uU5.w);
        vec2 dmX = vec2(uU0.x, uU1.x) * uU5.z;
        vec2 dmY = vec2(uU0.y, uU1.y) * uU5.w;
        vec2 mLuv = muv - dmX;
        vec2 mRuv = muv + dmX;
        vec2 mUuv = muv + dmY;
        vec2 mDuv = muv - dmY;
        float mL = texture2D(uTex1, vec2(clamp(mLuv.x, 0.0, 1.0), 1.0 - clamp(mLuv.y, 0.0, 1.0))).r *
                   step(0.0, mLuv.x) * step(mLuv.x, 1.0) * step(0.0, mLuv.y) * step(mLuv.y, 1.0);
        float mR = texture2D(uTex1, vec2(clamp(mRuv.x, 0.0, 1.0), 1.0 - clamp(mRuv.y, 0.0, 1.0))).r *
                   step(0.0, mRuv.x) * step(mRuv.x, 1.0) * step(0.0, mRuv.y) * step(mRuv.y, 1.0);
        float mU = texture2D(uTex1, vec2(clamp(mUuv.x, 0.0, 1.0), 1.0 - clamp(mUuv.y, 0.0, 1.0))).r *
                   step(0.0, mUuv.x) * step(mUuv.x, 1.0) * step(0.0, mUuv.y) * step(mUuv.y, 1.0);
        float mD = texture2D(uTex1, vec2(clamp(mDuv.x, 0.0, 1.0), 1.0 - clamp(mDuv.y, 0.0, 1.0))).r *
                   step(0.0, mDuv.x) * step(mDuv.x, 1.0) * step(0.0, mDuv.y) * step(mDuv.y, 1.0);
        float maxN = max(rawHair, max(max(mL, mR), max(mU, mD)));
        if (maxN <= 0.04) {
            gl_FragColor = orig;
            return;
        }
        float minN = min(rawHair, min(min(mL, mR), min(mU, mD)));
        if (minN < 0.85) {
            vec3 cL = texture2D(uTex0, clamp(uv - duX, 0.0, 1.0)).rgb;
            vec3 cR = texture2D(uTex0, clamp(uv + duX, 0.0, 1.0)).rgb;
            vec3 cU = texture2D(uTex0, clamp(uv + duY, 0.0, 1.0)).rgb;
            vec3 cD = texture2D(uTex0, clamp(uv - duY, 0.0, 1.0)).rgb;
            vec2 mULuv = muv - dmX + dmY;
            vec2 mURuv = muv + dmX + dmY;
            vec2 mDLuv = muv - dmX - dmY;
            vec2 mDRuv = muv + dmX - dmY;
            float mUL = texture2D(uTex1, vec2(clamp(mULuv.x, 0.0, 1.0), 1.0 - clamp(mULuv.y, 0.0, 1.0))).r *
                        step(0.0, mULuv.x) * step(mULuv.x, 1.0) * step(0.0, mULuv.y) * step(mULuv.y, 1.0);
            float mUR = texture2D(uTex1, vec2(clamp(mURuv.x, 0.0, 1.0), 1.0 - clamp(mURuv.y, 0.0, 1.0))).r *
                        step(0.0, mURuv.x) * step(mURuv.x, 1.0) * step(0.0, mURuv.y) * step(mURuv.y, 1.0);
            float mDL = texture2D(uTex1, vec2(clamp(mDLuv.x, 0.0, 1.0), 1.0 - clamp(mDLuv.y, 0.0, 1.0))).r *
                        step(0.0, mDLuv.x) * step(mDLuv.x, 1.0) * step(0.0, mDLuv.y) * step(mDLuv.y, 1.0);
            float mDR = texture2D(uTex1, vec2(clamp(mDRuv.x, 0.0, 1.0), 1.0 - clamp(mDRuv.y, 0.0, 1.0))).r *
                        step(0.0, mDRuv.x) * step(mDRuv.x, 1.0) * step(0.0, mDRuv.y) * step(mDRuv.y, 1.0);
            vec3 cUL = texture2D(uTex0, clamp(uv - duX + duY, 0.0, 1.0)).rgb;
            vec3 cUR = texture2D(uTex0, clamp(uv + duX + duY, 0.0, 1.0)).rgb;
            vec3 cDL = texture2D(uTex0, clamp(uv - duX - duY, 0.0, 1.0)).rgb;
            vec3 cDR = texture2D(uTex0, clamp(uv + duX - duY, 0.0, 1.0)).rgb;
            vec3 fgSum = vec3(0.0); float fgW = 0.0;
            vec3 bgSum = vec3(0.0); float bgW = 0.0;
            float wF; float wB;
            wF = smoothstep(0.62, 0.90, mL); wB = smoothstep(0.62, 0.90, 1.0 - mL); fgSum += cL * wF; fgW += wF; bgSum += cL * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mR); wB = smoothstep(0.62, 0.90, 1.0 - mR); fgSum += cR * wF; fgW += wF; bgSum += cR * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mU); wB = smoothstep(0.62, 0.90, 1.0 - mU); fgSum += cU * wF; fgW += wF; bgSum += cU * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mD); wB = smoothstep(0.62, 0.90, 1.0 - mD); fgSum += cD * wF; fgW += wF; bgSum += cD * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mUL) * 0.75; wB = smoothstep(0.62, 0.90, 1.0 - mUL) * 0.75; fgSum += cUL * wF; fgW += wF; bgSum += cUL * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mUR) * 0.75; wB = smoothstep(0.62, 0.90, 1.0 - mUR) * 0.75; fgSum += cUR * wF; fgW += wF; bgSum += cUR * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mDL) * 0.75; wB = smoothstep(0.62, 0.90, 1.0 - mDL) * 0.75; fgSum += cDL * wF; fgW += wF; bgSum += cDL * wB; bgW += wB;
            wF = smoothstep(0.62, 0.90, mDR) * 0.75; wB = smoothstep(0.62, 0.90, 1.0 - mDR) * 0.75; fgSum += cDR * wF; fgW += wF; bgSum += cDR * wB; bgW += wB;
            if (fgW > 0.20 && bgW > 0.20) {
                vec3 F = fgSum / fgW;
                vec3 B = bgSum / bgW;
                vec3 D = F - B;
                float dLen2 = dot(D, D);
                float contrast = smoothstep(0.010, 0.060, dLen2);
                float proj = clamp(dot(orig.rgb - B, D) / max(dLen2, 0.0001), 0.0, 1.0);
                vec3 err = orig.rgb - (B + D * proj);
                float onLine = exp(-dot(err, err) * 18.0);
                float boundaryConf = smoothstep(0.20, 1.00, fgW) * smoothstep(0.20, 1.00, bgW) * contrast * onLine;
                refinedHair = mix(rawHair, proj, boundaryConf * 0.90);
            } else if (fgW > 1.50 && bgW < 0.08) {
                vec3 F = fgSum / fgW;
                vec3 df = orig.rgb - F;
                float holeFill = smoothstep(1.50, 3.00, fgW) * (1.0 - smoothstep(0.02, 0.08, bgW)) * exp(-dot(df, df) * 55.0);
                refinedHair = max(refinedHair, holeFill * 0.88);
            }
        }
    }
    float hairMask = smoothstep(0.16, 0.58, refinedHair);
    if (uU2.w > 0.5) {
        vec4 sem = texture2D(uTex2, uv);
        float eyeBrowLip = smoothstep(0.22, 0.62, sem.g);
        float weakHairFace = sem.r * (1.0 - smoothstep(0.45, 0.78, refinedHair));
        hairMask *= (1.0 - eyeBrowLip) * (1.0 - smoothstep(0.35, 0.78, weakHairFace));
    }
    if (hairMask <= 0.002) {
        gl_FragColor = orig;
        return;
    }
    vec3 color = orig.rgb;
    if (uU0.w > 0.001) {
        float y = lumaHair(color);
        float strandLift = smoothstep(0.008, 0.08, y);
        float dyeY = max(lumaHair(uU2.rgb), 0.08);
        float bleachNeed = smoothstep(0.22, 0.68, dyeY) * smoothstep(0.006, 0.06, y) * (1.0 - smoothstep(0.20, 0.52, y));
        float strandDetail = 0.0;
        if (uU5.x > 0.0001) {
            vec2 stepLat = uU4.xy * uU5.xy * 1.5;
            float avgLat = 0.5 * (
                lumaHair(texture2D(uTex0, clamp(uv + stepLat, 0.0, 1.0)).rgb) +
                lumaHair(texture2D(uTex0, clamp(uv - stepLat, 0.0, 1.0)).rgb)
            );
            strandDetail = clamp(y - avgLat, -0.06, 0.06);
        }
        float liftedY = clamp(
            mix(y, clamp(y * (0.65 + dyeY * 1.35) + dyeY * 0.36 * strandLift + bleachNeed * dyeY * 0.34, 0.0, 0.95), 0.82) +
            strandDetail * 1.20,
            0.0, 0.96);
        vec3 tinted = fitHairGamut(clamp(uU2.rgb * (liftedY / dyeY), 0.0, 1.28), liftedY);
        color = mix(color, clamp(tinted, 0.0, 1.0), clamp(hairMask * uU0.w * (0.62 + 0.38 * strandLift), 0.0, 0.94));
    }
    if (uU1.w > 0.001) {
        vec2 axisU = uU4.xy;
        vec2 axisV = vec2(-axisU.y, axisU.x);
        vec2 d = vec2(uv.x - uU3.x, (uv.y - uU3.y) / max(uU4.z, 0.001));
        float su = dot(d, axisU) / max(uU3.z, 0.04);
        float sv = dot(d, axisV) / max(uU3.w, 0.04);
        float latKeep = 1.0 - smoothstep(0.65, 1.35, abs(su));
        float arcR = (sv + 0.18 * su * su) * 4.2;
        float arcTrt = (sv + 0.18 * su * su - 0.12) * 6.5;
        float ringBand = (exp(-(arcR * arcR)) + 0.32 * exp(-(arcTrt * arcTrt))) * latKeep;
        float yawPeak = clamp(-uU4.w * 0.45, -0.35, 0.35);
        float du = su - yawPeak;
        float viewLobe = 0.65 + 0.35 * exp(-(du * du) * 2.5);
        float strandCatch = smoothstep(0.04, 0.32, lumaHair(color)) * (0.55 + 0.45 * smoothstep(0.10, 0.45, orig.r));
        float sheen = clamp(ringBand * viewLobe * strandCatch * hairMask * uU1.w * 0.50, 0.0, 0.46);
        vec3 sheenCol = mix(vec3(1.0, 0.99, 0.97), clamp(uU2.rgb * 1.35 + vec3(0.25), 0.0, 1.0), clamp(uU0.w * 0.45, 0.0, 0.45));
        color = clamp(color + (sheenCol - color) * sheen, 0.0, 1.0);
    }
    gl_FragColor = vec4(color, orig.a);
}
)";

// v3.6: Studio YCbCr Chroma Key (green/blue screen) + edge despill + 5-tap virtual background Light Wrap
// uTex0=currentRgb, uTex1=virtualBgRgba(top-down)
// uU0=(strength, similarity, smoothness, despill), uU1=(uvScaleX, uvScaleY, uvOffX, uvOffY),
// uU2=(keyR, keyG, keyB, isBlueKey), uU3=oval, uU4=(ax, ay, aspect, facePresence)
constexpr const char* kChromaKeyFrag = LB_GLSL_PREC R"(
varying vec2 vTextureCoord;
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform vec4 uU0;
uniform vec4 uU1;
uniform vec4 uU2;
uniform vec4 uU3;
uniform vec4 uU4;
uniform vec4 uU5;
uniform vec4 uU6;
float lumaCk(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec2 toCbCr(vec3 c) {
    return vec2(0.5 + dot(c, vec3(-0.168736, -0.331264, 0.5)),
                0.5 + dot(c, vec3(0.5, -0.418688, -0.081312)));
}
void main() {
    vec4 color = texture2D(uTex0, vTextureCoord);
    vec2 bgUv = clamp(vec2(vTextureCoord.x * uU1.x + uU1.z, (1.0 - vTextureCoord.y) * uU1.y + uU1.w), 0.0, 1.0);
    vec3 vbg = texture2D(uTex1, bgUv).rgb;
    vec2 cc = toCbCr(color.rgb);
    vec2 kc = toCbCr(uU2.rgb);
    float dist = length(cc - kc);
    float sim = clamp(uU0.y, 0.05, 0.95) * 0.55;
    float sm = max(uU0.z * 0.45, 0.008);
    float rawKeyed = 1.0 - smoothstep(sim, sim + sm, dist);
    float dom = (uU2.w < 0.5)
        ? (color.g - max(color.r, color.b))
        : (color.b - max(color.r, color.g));
    float domGate = smoothstep(0.015, 0.075, dom);
    float faceShield = 0.0;
    if (uU4.w > 0.001) {
        vec2 df = vec2(vTextureCoord.x - uU3.x, (vTextureCoord.y - uU3.y) / max(uU4.z, 0.0001));
        float af = clamp(dot(df, uU4.xy) / max(uU3.z, 0.0001), -4.0, 4.0);
        float bf = clamp(dot(df, vec2(-uU4.y, uU4.x)) / max(uU3.w, 0.0001), -4.0, 4.0);
        faceShield = (1.0 - smoothstep(0.86, 1.12, sqrt(af * af + bf * bf))) * clamp(uU4.w, 0.0, 1.0);
    }
    if (uU6.z > 0.001) {
        vec2 df2 = vec2(vTextureCoord.x - uU5.x, (vTextureCoord.y - uU5.y) / max(uU4.z, 0.0001));
        float af2 = clamp(dot(df2, uU6.xy) / max(uU5.z, 0.0001), -4.0, 4.0);
        float bf2 = clamp(dot(df2, vec2(-uU6.y, uU6.x)) / max(uU5.w, 0.0001), -4.0, 4.0);
        float faceShield2 = (1.0 - smoothstep(0.86, 1.12, sqrt(af2 * af2 + bf2 * bf2))) * clamp(uU6.z, 0.0, 1.0);
        faceShield = max(faceShield, faceShield2);
    }
    float keep = clamp(max(1.0 - rawKeyed * domGate, faceShield), 0.0, 1.0);

    float baseY = lumaCk(color.rgb);
    vec3 fg = color.rgb;
    if (uU2.w < 0.5) {
        float refMax = mix(0.5 * (fg.r + fg.b), max(fg.r, fg.b), 0.35);
        float spill = max(fg.g - refMax, 0.0) * clamp(uU0.w, 0.0, 1.0);
        fg.g -= spill;
    } else {
        float refMax = mix(0.5 * (fg.r + fg.g), max(fg.r, fg.g), 0.35);
        float spill = max(fg.b - refMax, 0.0) * clamp(uU0.w, 0.0, 1.0);
        fg.b -= spill;
    }
    fg = clamp(fg + vec3((baseY - lumaCk(fg)) * 0.65), 0.0, 1.0);

    vec2 wrapD = vec2(0.022, 0.022);
    vec3 vbgAmb = 0.20 * (
        vbg +
        texture2D(uTex1, clamp(bgUv + vec2( wrapD.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(-wrapD.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(0.0,  wrapD.y), 0.0, 1.0)).rgb +
        texture2D(uTex1, clamp(bgUv + vec2(0.0, -wrapD.y), 0.0, 1.0)).rgb
    );
    float edgeBand = smoothstep(0.04, 0.45, keep) * (1.0 - smoothstep(0.55, 0.96, keep));
    vec3 fgWrapped = mix(fg, mix(max(fg, vbgAmb * 0.92), vbgAmb, 0.20), edgeBand * 0.24);
    gl_FragColor = vec4(mix(color.rgb, mix(vbg, fgWrapped, keep), clamp(uU0.x, 0.0, 1.0)), color.a);
}
)";

// v3.6: Batched 2D Analytical SDF Particle Burst (0=heart, 1=5pt star, 2=diamond, 3=4-ray sparkle)
// Uses kRetouchVert: vSrcCoord=localXY[-1..1], vRetouchAttr=(r, g, b, shapeId * 2.0 + alpha01)
constexpr const char* kParticleBurstFrag = LB_GLSL_PREC R"(
varying vec2 vSrcCoord;
varying vec4 vRetouchAttr;
float sdHeart(vec2 p) {
    vec2 q = vec2(abs(p.x) * 1.15, p.y * 1.15 + 0.55);
    if (q.y + q.x > 1.0) {
        return length(q - vec2(0.25, 0.75)) - 0.3536;
    }
    vec2 a = q - vec2(0.0, 1.0);
    float h = clamp(0.5 * (q.x + q.y), 0.0, 1.0);
    vec2 b = q - vec2(h, h);
    float d = sqrt(min(dot(a, a), dot(b, b)));
    float s = (q.x - q.y < 0.0) ? -1.0 : 1.0;
    return d * s;
}
float sdStar5(vec2 p) {
    vec2 k1 = vec2(0.809017, -0.587785);
    vec2 k2 = vec2(-0.809017, -0.587785);
    vec2 q = vec2(abs(p.x), p.y) * 1.28;
    q -= 2.0 * max(dot(k1, q), 0.0) * k1;
    q -= 2.0 * max(dot(k2, q), 0.0) * k2;
    q.x = abs(q.x);
    q.y -= 1.0;
    vec2 ba = vec2(0.270381, -0.627852);
    float h = clamp(dot(q, ba) / 0.467304, 0.0, 1.0);
    float s = (q.y * ba.x - q.x * ba.y < 0.0) ? -1.0 : 1.0;
    return length(q - ba * h) * s * 0.78;
}
void main() {
    float shape = floor(vRetouchAttr.w * 0.5 + 0.001);
    float alpha = clamp(vRetouchAttr.w - shape * 2.0, 0.0, 1.0);
    if (alpha <= 0.003) { discard; }
    vec2 p = vSrcCoord;
    float sd = 1.0;
    if (shape < 0.5) {
        sd = sdHeart(p);
    } else if (shape < 1.5) {
        sd = sdStar5(p);
    } else if (shape < 2.5) {
        vec2 a = abs(p);
        sd = (a.x * 1.25 + a.y * 0.95 - 0.72) * 0.64;
    } else {
        vec2 a = sqrt(abs(p) + vec2(0.004));
        sd = (a.x + a.y - 0.94) * 0.85;
    }
    float bodyMask = 1.0 - smoothstep(-0.06, 0.05, sd);
    float halo = exp(-max(sd, 0.0) * 6.5) * 0.36;
    float finalA = clamp((bodyMask + halo) * alpha, 0.0, 1.0);
    if (finalA <= 0.003) { discard; }
    // v3.10.5 (#9): Monotonic smoothstep edges (edge0 < edge1) so drivers never hit GLSL UB on inverse bounds.
    float core = (1.0 - smoothstep(-0.32, -0.02, sd)) * 0.55;
    vec3 outRgb = clamp(mix(vRetouchAttr.rgb, vec3(1.0, 0.99, 0.96), core), 0.0, 1.0);
    gl_FragColor = vec4(outRgb, finalA);
}
)";

// v3.8.0 Soft-knee bright-pass extractor (anti-flicker 5-tap cross filter)
constexpr const char* kPostBloomExtractFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform vec4 uU0;  // (threshold, knee, invW, invH)
varying vec2 vTextureCoord;
void main() {
    vec2 d = uU0.zw * 0.75;
    vec3 c0 = texture2D(uTex0, vTextureCoord).rgb;
    vec3 c1 = texture2D(uTex0, clamp(vTextureCoord + vec2(-d.x, -d.y), 0.0, 1.0)).rgb;
    vec3 c2 = texture2D(uTex0, clamp(vTextureCoord + vec2( d.x, -d.y), 0.0, 1.0)).rgb;
    vec3 c3 = texture2D(uTex0, clamp(vTextureCoord + vec2(-d.x,  d.y), 0.0, 1.0)).rgb;
    vec3 c4 = texture2D(uTex0, clamp(vTextureCoord + vec2( d.x,  d.y), 0.0, 1.0)).rgb;
    vec3 c = c0 * 0.36 + (c1 + c2 + c3 + c4) * 0.16;
    float br = max(max(c.r, c.g), c.b);
    float thresh = max(uU0.x, 0.05);
    float knee = max(uU0.y, 0.01);
    float rq = clamp(br - thresh + knee, 0.0, 2.0 * knee);
    rq = (rq * rq) / (4.0 * knee);
    float w = max(rq, br - thresh) / max(br, 0.0001);
    gl_FragColor = vec4(clamp(c * w, 0.0, 1.0), 1.0);
}
)";

// v3.8.0 Cinematic Atmosphere Composite: CIE D65 CAT02 WB + Multi-Scale Soft-Knee Bloom + Non-Darkening Filmic Grain
constexpr const char* kPostAtmosphereFrag = LB_GLSL_PREC R"(
uniform sampler2D uTex0;
uniform sampler2D uTex1;
uniform sampler2D uTex2;
uniform vec4 uU0;  // (bloomStrength, grainStrength, grainPhase01, hasCat02)
uniform vec4 uU1;  // (cat02Row0.xyz, gridW)
uniform vec4 uU2;  // (cat02Row1.xyz, gridH)
uniform vec4 uU3;  // (cat02Row2.xyz, 0)
varying vec2 vTextureCoord;
void main() {
    vec4 src = texture2D(uTex0, vTextureCoord);
    vec3 c = src.rgb;
    if (uU0.w > 0.5) {
        c = clamp(vec3(dot(c, uU1.xyz), dot(c, uU2.xyz), dot(c, uU3.xyz)), 0.0, 1.0);
    }
    if (uU0.x > 0.0001) {
        vec3 bTight = texture2D(uTex1, vTextureCoord).rgb;
        vec3 bWide  = texture2D(uTex2, vTextureCoord).rgb;
        vec3 glow   = (bTight * 0.62 + bWide * 0.38) * (uU0.x * 0.72);
        vec3 bloomed = clamp(c + glow * (1.0 - c * 0.42), 0.0, 1.0);
        c = max(c, bloomed);
    }
    if (uU0.y > 0.0001) {
        vec2 grid = max(vec2(uU1.w, uU2.w), vec2(64.0));
        vec2 p = mod(floor(vTextureCoord * grid) + vec2(uU0.z * 37.0, uU0.z * 73.0), 256.0);
        float h = fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
        float s = clamp(uU0.y, 0.0, 0.50);
        float y = dot(c, vec3(0.299, 0.587, 0.114));
        float midW = smoothstep(0.05, 0.22, y) * (1.0 - smoothstep(0.78, 0.96, y));
        // v3.9.8 (tone-6): Zero-mean organic film grain preserves midtone exposure without grey washout.
        c = clamp(c + vec3((h - 0.5) * s * 0.24 * midW), 0.0, 1.0);
    }
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
}
)";

}  // namespace

ShaderSourcePair getShaderSources(ShaderId id) {
    switch (id) {
        case ShaderId::kDownsample:      return {kDownVert, kDownFrag};
        case ShaderId::kBlurRgb:         return {kBlurVert, kBlurRgbFrag};
        case ShaderId::kBlurAlpha:       return {kBlurVert, kBlurAlphaFrag};
        case ShaderId::kSkinMaskBlurPerson: return {kBlurVert, kSkinMaskBlurPersonFrag};
        case ShaderId::kGuidedDiff:         return {kBlurVert, kGuidedDiffFrag};
        case ShaderId::kGuidedCoeff:        return {kBlurVert, kGuidedCoeffFrag};
        case ShaderId::kGuidedWeightBlur:   return {kBlurVert, kGuidedWeightBlurFrag};
        case ShaderId::kGuidedWeightDiff:   return {kBlurVert, kGuidedWeightDiffFrag};
        case ShaderId::kGuidedWeightCoeff:  return {kBlurVert, kGuidedWeightCoeffFrag};
        case ShaderId::kMeshWarp:        return {kQuadVert, kPassThroughFrag};
        case ShaderId::kSkinMask:        return {kSkinMaskVert, kSkinMaskFrag};
        case ShaderId::kRetouchSkin:     return {kRetouchVert, kRetouchSkinFrag};
        case ShaderId::kRetouchEyeTeeth: return {kRetouchVert, kRetouchEyeTeethFrag};
        case ShaderId::kMakeupLayer:     return {kMakeupVert, kMakeupLayerFrag};
        case ShaderId::kMakeupLip:       return {kMakeupVert, kMakeupLipFrag};
        case ShaderId::kMakeupIris:      return {kMakeupVert, kMakeupIrisFrag};
        case ShaderId::kBodyWarp:        return {kQuadVert, kBodyWarpFrag};
        case ShaderId::kCompositePro:    return {kQuadVert, kCompositeProFrag};
        case ShaderId::kTemporalDenoise: return {kQuadVert, kTemporalDenoiseFrag};
        case ShaderId::kBgPremask:       return {kQuadVert, kBgPremaskFrag};
        case ShaderId::kBgBlur:          return {kQuadVert, kBgBlurFrag};
        case ShaderId::kBgMix:           return {kQuadVert, kBgMixFrag};
        case ShaderId::kHairAlpha:       return {kSemanticVert, kHairAlphaFrag};
        case ShaderId::kBgHairMerge:     return {kQuadVert, kBgHairMergeFrag};
        case ShaderId::kBgVirtualMix:    return {kQuadVert, kBgVirtualMixFrag};
        case ShaderId::kStickerQuad:     return {kQuadVert, kStickerQuadFrag};
        case ShaderId::kMatteRefine:     return {kQuadVert, kMatteRefineFrag};
        case ShaderId::kBlemishHeal:     return {kQuadVert, kBlemishHealFrag};
        case ShaderId::kAiResidualBlend: return {kQuadVert, kAiResidualBlendFrag};
        case ShaderId::kHeadDepthShell:  return {kAr3dVert, kHeadDepthShellFrag};
        case ShaderId::kAr3dMesh:        return {kAr3dVert, kAr3dMeshFrag};
        case ShaderId::kHairDye:         return {kQuadVert, kHairDyeFrag};
        case ShaderId::kChromaKey:        return {kQuadVert, kChromaKeyFrag};
        case ShaderId::kParticleBurst:    return {kRetouchVert, kParticleBurstFrag};
        case ShaderId::kPostBloomExtract: return {kQuadVert, kPostBloomExtractFrag};
        case ShaderId::kPostAtmosphere:   return {kQuadVert, kPostAtmosphereFrag};
        case ShaderId::kPassThrough:
        default:                          return {kQuadVert, kPassThroughFrag};
    }
}

}  // namespace livebeauty::rhi::gles
