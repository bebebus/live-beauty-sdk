#pragma once

namespace livebeauty::rhi::metal {

/**
 * Hand-tuned Apple Metal Shading Language (MSL) equivalent of all GLSL beauty passes:
 * - PassThrough, Downsample (2/3 tap 3x3 box), Blur5 (RGB/Alpha), GuidedDiff, Dual-Band GuidedCoeff (1/3 + 1/9)
 * - 548-vertex Diffeomorphic MeshWarp & 504-vertex SkinMask
 * - 468-pt In-Place Anatomical Sub-Mesh Retouch (Aegyo-sal preserving dark circles, curved nasolabial, eye & teeth)
 * - 6-Layer UV Makeup (SoftLight/Multiply/ScreenLift + Eyelid Skin Gate + Beer-Lambert Lipstick + Contact Lens/Catchlight)
 * - 5-Axis BodyWarp, CompositePro + 64^3 3D LUT, TemporalDenoise, Background Bokeh (Premask/Blur/Mix)
 */
inline constexpr const char* kMetalBeautyShadersSource = R"MSL(
#include <metal_stdlib>
using namespace metal;

struct Uniforms {
    float4 u[16];
};

inline float2 toMtlUv(float2 glUv) {
    return float2(glUv.x, 1.0f - glUv.y);
}

inline float luma709(float3 c) {
    return dot(c, float3(0.2126f, 0.7152f, 0.0722f));
}

inline float luma601(float3 c) {
    return dot(c, float3(0.299f, 0.587f, 0.114f));
}

inline float skinWeight(float3 c) {
    float cb = 0.5f + dot(c, float3(-0.168736f, -0.331264f, 0.5f));
    float cr = 0.5f + dot(c, float3(0.5f, -0.418688f, -0.081312f));
    return smoothstep(0.26f, 0.34f, cb) * (1.0f - smoothstep(0.48f, 0.56f, cb)) *
           smoothstep(0.50f, 0.55f, cr) * (1.0f - smoothstep(0.72f, 0.80f, cr));
}

inline float ellipseE(float2 uv, float4 c, float2 u, float aspect) {
    float2 d = float2(uv.x - c.x, (uv.y - c.y) / aspect);
    float a = clamp(dot(d, u) / max(c.z, 0.0001f), -4.0f, 4.0f);
    float b = clamp(dot(d, float2(-u.y, u.x)) / max(c.w, 0.0001f), -4.0f, 4.0f);
    return a * a + b * b;
}

inline float2 faceMasks(float2 uv, float aspect, float presence, float4 oval, float2 axis,
                        float4 mouth, float4 eye0, float4 eye1) {
    if (presence <= 0.0f) return float2(0.0f);
    float inside = 1.0f - smoothstep(0.50f, 1.0f, ellipseE(uv, oval, axis, aspect));
    float e0 = 1.0f - smoothstep(0.55f, 1.0f, ellipseE(uv, eye0, axis, aspect));
    float e1 = 1.0f - smoothstep(0.55f, 1.0f, ellipseE(uv, eye1, axis, aspect));
    float lips = 1.0f - smoothstep(0.65f, 1.0f, ellipseE(uv, mouth, axis, aspect));
    float keep = (1.0f - e0) * (1.0f - e1) * (1.0f - lips);
    return presence * inside * float2(keep, 1.0f - keep);
}

inline float3 softLightBlend(float3 b, float3 s) {
    float3 lo = 2.0f * b * s + b * b * (1.0f - 2.0f * s);
    float3 hi = sqrt(max(b, float3(0.0f))) * (2.0f * s - 1.0f) + 2.0f * b * (1.0f - s);
    return mix(lo, hi, step(float3(0.5f), s));
}

inline float3 fitGamut(float3 c, float y) {
    // v3.9.16 (#13): Clamp target luminance and chroma scale to [0, 1] so rounding or sculpt peaks never invert chroma.
    y = clamp(y, 0.0f, 1.0f);
    float hi = max(max(c.r, c.g), c.b);
    float lo = min(min(c.r, c.g), c.b);
    float s = 1.0f;
    if (hi > 1.0f) s = min(s, (1.0f - y) / max(hi - y, 0.0001f));
    if (lo < 0.0f) s = min(s, y / max(y - lo, 0.0001f));
    s = clamp(s, 0.0f, 1.0f);
    return float3(y) + (c - float3(y)) * s;
}

inline float3 gradePro(float3 color, float style) {
    float y = luma709(color);
    float bell = 4.0f * y * (1.0f - y);
    float3 graded = color;
    if (style > 4.5f) graded += float3(0.045f, -0.005f, 0.025f) * bell;
    else if (style > 3.5f) graded = float3(
        dot(color, float3(0.393f, 0.769f, 0.189f)),
        dot(color, float3(0.349f, 0.686f, 0.168f)),
        dot(color, float3(0.272f, 0.534f, 0.131f)));
    else if (style > 2.5f) graded = float3(dot(color, float3(0.299f, 0.587f, 0.114f)));
    else if (style > 1.5f) graded += float3(-0.025f, 0.0f, 0.045f) * bell;
    else if (style > 0.5f) graded += float3(0.045f, 0.008f, -0.025f) * bell;
    return graded;
}

inline float2 lutCell(float level, float2 rg) {
    float row = floor(level / 8.0f);
    float col = level - row * 8.0f;
    return float2(col, row) * 0.125f + (0.5f / 512.0f) + (0.125f - 1.0f / 512.0f) * rg;
}

constexpr sampler kLinearClamp(mag_filter::linear, min_filter::linear, address::clamp_to_edge);

// ---------------- Vertex Types & Shaders ----------------

struct QuadIn {
    float2 pos [[attribute(0)]];
    float2 uv  [[attribute(1)]];
};

struct QuadOut {
    float4 pos [[position]];
    float2 uv;
};

vertex QuadOut vs_quad(QuadIn in [[stage_in]]) {
    QuadOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.uv = in.uv;
    return out;
}

struct SemanticOut {
    float4 pos [[position]];
    float2 src;
    float2 dst;
};

vertex SemanticOut vs_semantic(QuadIn in [[stage_in]]) {
    SemanticOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.src = in.uv;
    out.dst = in.pos * 0.5f + 0.5f;
    return out;
}

struct DownOut {
    float4 pos [[position]];
    float2 tap0;
    float2 tap1;
    float2 tap2;
    float2 tap3;
};

vertex DownOut vs_down(QuadIn in [[stage_in]], constant Uniforms& uni [[buffer(1)]]) {
    DownOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    float2 t = uni.u[0].xy;
    out.tap0 = in.uv + float2(-t.x, -t.y);
    out.tap1 = in.uv + float2( t.x, -t.y);
    out.tap2 = in.uv + float2(-t.x,  t.y);
    out.tap3 = in.uv + float2( t.x,  t.y);
    return out;
}

struct BlurOut {
    float4 pos [[position]];
    float2 c;
    float2 a1;
    float2 b1;
    float2 a2;
    float2 b2;
};

vertex BlurOut vs_blur(QuadIn in [[stage_in]], constant Uniforms& uni [[buffer(1)]]) {
    BlurOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    float2 d = uni.u[0].xy;
    out.c = in.uv;
    out.a1 = in.uv + d * 1.4072f;
    out.b1 = in.uv - d * 1.4072f;
    out.a2 = in.uv + d * 3.2939f;
    out.b2 = in.uv - d * 3.2939f;
    return out;
}

struct SkinMaskIn {
    float2 pos [[attribute(0)]];
    float3 w   [[attribute(1)]];
};

struct SkinMaskOut {
    float4 pos [[position]];
    float3 w;
};

vertex SkinMaskOut vs_skin_mask(SkinMaskIn in [[stage_in]]) {
    SkinMaskOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.w = in.w;
    return out;
}

struct RetouchIn {
    float2 pos  [[attribute(0)]];
    float2 src  [[attribute(1)]];
    float4 attr [[attribute(2)]];
};

struct RetouchOut {
    float4 pos  [[position]];
    float2 src;
    float4 attr;
};

vertex RetouchOut vs_retouch(RetouchIn in [[stage_in]]) {
    RetouchOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.src = in.src;
    out.attr = in.attr;
    return out;
}

struct MakeupIn {
    float2 pos      [[attribute(0)]];
    float2 screenUv [[attribute(1)]];
    float2 makeupUv [[attribute(2)]];
};

struct MakeupOut {
    float4 pos [[position]];
    float2 screenUv;
    float2 makeupUv;
};

vertex MakeupOut vs_makeup(MakeupIn in [[stage_in]]) {
    MakeupOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.screenUv = in.screenUv;
    out.makeupUv = in.makeupUv;
    return out;
}

struct Ar3dIn {
    float2 pos   [[attribute(0)]];
    float2 uv    [[attribute(1)]];
    float  depth [[attribute(2)]];
};

struct Ar3dOut {
    float4 pos [[position]];
    float2 uv;
    float2 screenUv;
    float  depth;
};

vertex Ar3dOut vs_ar3d(Ar3dIn in [[stage_in]]) {
    Ar3dOut out;
    out.pos = float4(in.pos, 0.0f, 1.0f);
    out.uv = in.uv;
    out.screenUv = in.pos * 0.5f + 0.5f;
    out.depth = in.depth;
    return out;
}

// ---------------- Fragment Shaders ----------------

fragment float4 fs_pass_through(QuadOut in [[stage_in]], texture2d<float> tex0 [[texture(0)]]) {
    return tex0.sample(kLinearClamp, toMtlUv(clamp(in.uv, 0.0f, 1.0f)));
}

fragment float4 fs_down(DownOut in [[stage_in]], texture2d<float> tex0 [[texture(0)]]) {
    return (tex0.sample(kLinearClamp, toMtlUv(in.tap0)) +
            tex0.sample(kLinearClamp, toMtlUv(in.tap1)) +
            tex0.sample(kLinearClamp, toMtlUv(in.tap2)) +
            tex0.sample(kLinearClamp, toMtlUv(in.tap3))) * 0.25f;
}

inline float4 blur5Sample(texture2d<float> tex0, BlurOut in) {
    return tex0.sample(kLinearClamp, toMtlUv(in.c)) * 0.2042f +
           (tex0.sample(kLinearClamp, toMtlUv(in.a1)) + tex0.sample(kLinearClamp, toMtlUv(in.b1))) * 0.3040f +
           (tex0.sample(kLinearClamp, toMtlUv(in.a2)) + tex0.sample(kLinearClamp, toMtlUv(in.b2))) * 0.0939f;
}

fragment float4 fs_blur_rgb(BlurOut in [[stage_in]], texture2d<float> tex0 [[texture(0)]]) {
    return blur5Sample(tex0, in);
}

fragment float4 fs_blur_alpha(BlurOut in [[stage_in]], texture2d<float> tex0 [[texture(0)]]) {
    float3 rgb = tex0.sample(kLinearClamp, toMtlUv(in.c)).rgb;
    return float4(rgb, blur5Sample(tex0, in).a);
}

fragment float4 fs_skin_mask_blur_person(BlurOut in [[stage_in]],
                                         texture2d<float> tex0 [[texture(0)]],
                                         texture2d<float> tex1 [[texture(1)]],
                                         constant Uniforms& uni [[buffer(1)]]) {
    float4 s = blur5Sample(tex0, in);
    float2 puv = in.c;
    float pIn = 1.0f;
    if (uni.u[1].y > 0.5f) {
        puv = float2(uni.u[2].x * in.c.x + uni.u[2].y * in.c.y + uni.u[2].z,
                     uni.u[3].x * in.c.x + uni.u[3].y * in.c.y + uni.u[3].z);
        pIn = step(0.0f, puv.x) * step(puv.x, 1.0f) * step(0.0f, puv.y) * step(puv.y, 1.0f);
    }
    float person = mix(1.0f, tex1.sample(kLinearClamp, toMtlUv(clamp(puv, 0.0f, 1.0f))).r, pIn);
    float faceCore = max(smoothstep(0.55f, 0.85f, s.r), smoothstep(0.15f, 0.45f, s.g));
    float personKeep = max(faceCore, smoothstep(0.38f, 0.68f, person));
    return float4(s.rgb, s.a * mix(1.0f, personKeep, clamp(uni.u[1].x, 0.0f, 1.0f)));
}

fragment float4 fs_guided_diff(BlurOut in [[stage_in]],
                               texture2d<float> tex0 [[texture(0)]],
                               texture2d<float> tex1 [[texture(1)]]) {
    float3 mean = blur5Sample(tex0, in).rgb;
    float3 diff = tex1.sample(kLinearClamp, toMtlUv(in.c)).rgb - mean;
    float dev = sqrt(0.24f * diff.r * diff.r + 0.58f * diff.g * diff.g + 0.18f * diff.b * diff.b) * 1.73205f;
    return float4(mean, clamp(dev * 2.5f, 0.0f, 1.0f));
}

fragment float4 fs_guided_coeff(BlurOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                texture2d<float> tex1 [[texture(1)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float s = blur5Sample(tex0, in).a;
    float eps = max(uni.u[1].x, 0.005f);
    float evenness = uni.u[1].y;
    float3 fineMean = tex0.sample(kLinearClamp, toMtlUv(in.c)).rgb;
    float3 mean = fineMean;
    if (evenness > 0.0f) {
        float3 macroMean = tex1.sample(kLinearClamp, toMtlUv(in.c)).rgb;
        float3 d = macroMean - fineMean;
        float dY = luma709(d);
        float dy = abs(dY) / 0.068f;
        float dy2 = dy * dy;
        float boneKeep = 1.0f / (1.0f + dy2 * dy2);
        float flatKeep = 1.0f - smoothstep(0.05f, 0.14f, s);
        mean = fineMean + (evenness * boneKeep * flatKeep) * (d - 0.65f * float3(dY));
    }
    float r = s * s / eps;
    float rp = r * sqrt(r);
    float lo = clamp(sqrt(eps) - 0.09f, 0.12f, 0.18f);
    float a = max(rp / (1.0f + rp), smoothstep(lo, 0.30f, s));
    return float4((1.0f - a) * mean, a);
}

inline float4 weightedSampleMtl(texture2d<float> tex0, texture2d<float> weightTex, float2 uv) {
    float2 muv = toMtlUv(uv);
    float w = clamp(weightTex.sample(kLinearClamp, muv).a * 1.04f - 0.02f, 0.0f, 1.0f);
    return float4(tex0.sample(kLinearClamp, muv).rgb * w, w);
}

fragment float4 fs_guided_weight_blur(BlurOut in [[stage_in]],
                                      texture2d<float> tex0 [[texture(0)]],
                                      texture2d<float> tex1 [[texture(1)]]) {
    return weightedSampleMtl(tex0, tex1, in.c) * 0.2042f +
           (weightedSampleMtl(tex0, tex1, in.a1) + weightedSampleMtl(tex0, tex1, in.b1)) * 0.3040f +
           (weightedSampleMtl(tex0, tex1, in.a2) + weightedSampleMtl(tex0, tex1, in.b2)) * 0.0939f;
}

fragment float4 fs_guided_weight_diff(BlurOut in [[stage_in]],
                                      texture2d<float> tex0 [[texture(0)]],
                                      texture2d<float> tex1 [[texture(1)]]) {
    float4 sum = blur5Sample(tex0, in);
    float3 orig = tex1.sample(kLinearClamp, toMtlUv(in.c)).rgb;
    float3 wMean = clamp(sum.rgb / max(sum.a, 0.001f), 0.0f, 1.0f);
    float3 mean = mix(orig, wMean, smoothstep(0.02f, 0.12f, sum.a));
    float3 diff = orig - mean;
    float dev = sqrt(0.24f * diff.r * diff.r + 0.58f * diff.g * diff.g + 0.18f * diff.b * diff.b) * 1.73205f;
    return float4(mean, clamp(dev * 2.5f, 0.0f, 1.0f));
}

fragment float4 fs_guided_weight_coeff(BlurOut in [[stage_in]],
                                       texture2d<float> tex0 [[texture(0)]],
                                       texture2d<float> tex1 [[texture(1)]],
                                       texture2d<float> tex2 [[texture(2)]],
                                       constant Uniforms& uni [[buffer(1)]]) {
    float s = blur5Sample(tex0, in).a;
    float w = clamp(tex2.sample(kLinearClamp, toMtlUv(in.c)).a * 1.04f - 0.02f, 0.0f, 1.0f);
    float eps = max(uni.u[1].x, 0.005f);
    float evenness = uni.u[1].y;
    float3 fineMean = tex0.sample(kLinearClamp, toMtlUv(in.c)).rgb;
    float3 mean = fineMean;
    if (evenness > 0.0f) {
        float3 macroMean = tex1.sample(kLinearClamp, toMtlUv(in.c)).rgb;
        float3 d = macroMean - fineMean;
        float dY = luma709(d);
        float dy = abs(dY) / 0.068f;
        float dy2 = dy * dy;
        float boneKeep = 1.0f / (1.0f + dy2 * dy2);
        float flatKeep = 1.0f - smoothstep(0.05f, 0.14f, s);
        mean = fineMean + (evenness * boneKeep * flatKeep * w) * (d - 0.65f * float3(dY));
    }
    float r = s * s / eps;
    float rp = r * sqrt(r);
    float lo = clamp(sqrt(eps) - 0.09f, 0.12f, 0.18f);
    float a = mix(1.0f, max(rp / (1.0f + rp), smoothstep(lo, 0.30f, s)), w);
    return float4((1.0f - a) * mean, a);
}

fragment float4 fs_skin_mask(SkinMaskOut in [[stage_in]]) {
    return float4(clamp(in.w, 0.0f, 1.0f), 1.0f);
}

fragment float4 fs_retouch_skin(RetouchOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float wTear = clamp(in.attr.x * uni.u[0].x * 0.85f, 0.0f, 1.0f);
    float wFold = clamp(in.attr.y * uni.u[0].y * 0.82f, 0.0f, 1.0f);
    float alpha = clamp(wTear + wFold, 0.0f, 1.0f);
    if (alpha <= 0.002f) discard_fragment();
    float3 c = tex0.sample(kLinearClamp, toMtlUv(in.src)).rgb;
    float2 off = in.attr.zw;
    float3 target = c;
    if (wTear > wFold) {
        float3 cheekRef = tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + off, 0.0f, 1.0f))).rgb;
        float yBase = luma601(c);
        float yRef = luma601(cheekRef);
        float deficit = clamp((yRef - yBase) * 2.4f, 0.0f, 0.22f);
        // v3.9.4/v3.9.8 (makeup-10): YCbCr dark-circle correction neutralizes bluish/purple vascular cast
        // (expanding Cb/Cr clamp up to 0.065 when coolCast > 0) while keeping Y strictly non-darkening.
        float coolCast = clamp(((c.b - cheekRef.b) - (c.r - cheekRef.r)) * 1.8f, 0.0f, 0.16f);
        float liftMask = clamp((deficit + coolCast * 0.55f) * 3.8f, 0.0f, 0.78f);
        float cbBase = (c.b - yBase) * 0.564f;
        float crBase = (c.r - yBase) * 0.713f;
        float cbRef = (cheekRef.b - yRef) * 0.564f;
        float crRef = (cheekRef.r - yRef) * 0.713f;
        float yT = max(yBase, mix(yBase, yRef, liftMask));
        float chromaLim = mix(0.04f, 0.065f, smoothstep(0.02f, 0.10f, coolCast));
        float chromaMix = clamp(0.80f * liftMask + coolCast * 2.2f, 0.0f, 0.92f);
        float cbT = cbBase + clamp((cbRef - cbBase) * chromaMix, -chromaLim, chromaLim);
        float crT = crBase + clamp((crRef - crBase) * chromaMix, -chromaLim, chromaLim);
        float3 yccRgb = float3(yT + 1.402f * crT, yT - 0.344136f * cbT - 0.714136f * crT, yT + 1.772f * cbT);
        target = clamp(yccRgb, 0.0f, 1.0f);
    } else {
        float3 sideA = tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + off, 0.0f, 1.0f))).rgb;
        float3 sideB = tex0.sample(kLinearClamp, toMtlUv(clamp(in.src - off, 0.0f, 1.0f))).rgb;
        float3 sideAvg = 0.5f * (sideA + sideB);
        float3 foldDef = max(sideAvg - c, float3(0.0f));
        float maxDef = max(foldDef.r, max(foldDef.g, foldDef.b));
        float creaseGate = smoothstep(0.010f, 0.016f, maxDef);
        float3 lift = clamp(foldDef * creaseGate, float3(0.0f), float3(0.20f));
        target = clamp(c + lift, 0.0f, 1.0f);
    }
    return float4(target, alpha);
}

fragment float4 fs_retouch_eye_teeth(RetouchOut in [[stage_in]],
                                     texture2d<float> tex0 [[texture(0)]],
                                     constant Uniforms& uni [[buffer(1)]]) {
    float strength = clamp(uni.u[0].x, 0.0f, 1.0f);
    if (strength <= 0.002f) discard_fragment();
    float3 c = tex0.sample(kLinearClamp, toMtlUv(in.src)).rgb;
    float y = luma601(c);
    float chroma = max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b);
    if (uni.u[0].y < 0.5f) {
        // v3.7.0 Strictly brighten-only eye sparkle + clean sclera (never darkens pupils/eyeliner)
        float3 eyeTarget = c;
        if (uni.u[0].z > 0.0f && uni.u[0].w > 0.0f) {
            float2 d = uni.u[0].zw * 1.5f;
            float3 localBlur = 0.25f * (
                tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + float2(-d.x, -d.y), 0.0f, 1.0f))).rgb +
                tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + float2( d.x, -d.y), 0.0f, 1.0f))).rgb +
                tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + float2(-d.x,  d.y), 0.0f, 1.0f))).rgb +
                tex0.sample(kLinearClamp, toMtlUv(clamp(in.src + float2( d.x,  d.y), 0.0f, 1.0f))).rgb
            );
            float3 sparkle = clamp(localBlur + (c - localBlur) * 2.25f, 0.0f, 0.78f);
            eyeTarget = max(eyeTarget, sparkle);
        }
        float sclera = smoothstep(0.38f, 0.62f, y) * (1.0f - smoothstep(0.12f, 0.28f, chroma));
        float3 cleanSclera = float3(min(y * 1.09f + 0.028f, 0.98f));
        eyeTarget = max(eyeTarget, mix(eyeTarget, cleanSclera, sclera * 0.58f));
        return float4(clamp(eyeTarget, 0.0f, 1.0f), clamp(strength * 0.72f, 0.0f, 1.0f));
    } else {
        float toothMask = smoothstep(0.28f, 0.50f, y) * (1.0f - smoothstep(0.20f, 0.38f, chroma));
        float alpha = clamp(strength * toothMask * 0.84f, 0.0f, 1.0f);
        if (alpha <= 0.002f) discard_fragment();
        float targetY = clamp(y * 1.12f + 0.035f, 0.0f, 0.96f);
        float3 neutralWhite = float3(targetY, targetY, min(targetY * 1.015f, 0.98f));
        float3 whitened = mix(c * (targetY / max(y, 0.001f)), neutralWhite, 0.68f);
        return float4(clamp(whitened, 0.0f, 1.0f), alpha);
    }
}

fragment float4 fs_makeup_layer(MakeupOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                texture2d<float> tex1 [[texture(1)]],
                                texture2d<float> tex2 [[texture(2)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float4 uColor = uni.u[0];
    float4 uChannel = uni.u[1];
    float4 uMode = uni.u[2];
    float4 uAmbient = uni.u[3];
    float4 uPore = uni.u[4];
    float2 atlasUv = in.makeupUv;
    if (uMode.y > 0.5f) {
        float isLeft = step(0.5f, in.makeupUv.x);
        float eu = isLeft < 0.5f ? (in.makeupUv.x - 0.18f) / 0.30f : (in.makeupUv.x - 0.52f) / 0.30f;
        float ev = (in.makeupUv.y - 0.21f) / 0.24f;
        if (eu <= 0.002f || eu >= 0.998f || ev <= 0.002f || ev >= 0.998f) discard_fragment();
        atlasUv = float2(eu, isLeft * 0.5f + ev * 0.5f);
    }
    float mask = dot(tex1.sample(kLinearClamp, atlasUv), uChannel);
    float alpha = clamp(mask * uColor.a, 0.0f, 1.0f);
    if (alpha <= 0.001f) discard_fragment();
    float2 suv = clamp(in.screenUv, 0.0f, 1.0f);
    float vis = clamp(tex2.sample(kLinearClamp, toMtlUv(suv)).a * 1.04f - 0.02f, 0.0f, 1.0f);
    alpha *= vis;
    if (alpha <= 0.001f) discard_fragment();
    // v3.9.8 (makeup-7): Smoothly attenuate far-cheek blush/contour/highlight on steep head yaw
    float absYaw = abs(uMode.w);
    if (absYaw > 0.30f) {
        float farU = (in.makeupUv.x - 0.5f) * sign(uMode.w);
        float yawFade = 1.0f - smoothstep(0.32f, 0.68f, absYaw) * smoothstep(0.06f, 0.28f, farU) * 0.80f;
        alpha *= yawFade;
        if (alpha <= 0.001f) discard_fragment();
    }
    float3 base = tex0.sample(kLinearClamp, toMtlUv(suv)).rgb;
    float baseY = luma601(base);
    if (uMode.z > 1.5f) {
        float darkGate = smoothstep(0.14f, 0.34f, baseY);
        float relRB = (base.r - base.b) / max(baseY, 0.08f);
        float relRG = (base.r - base.g) / max(baseY, 0.08f);
        float skinGate = smoothstep(0.065f, 0.165f, relRB) * smoothstep(0.015f, 0.075f, relRG);
        alpha *= darkGate * skinGate;
        if (alpha <= 0.001f) discard_fragment();
    } else if (uMode.z > 0.5f) {
        float darkGate = smoothstep(0.08f, 0.22f, baseY);
        float relRB = (base.r - base.b) / max(baseY, 0.08f);
        float relRG = (base.r - base.g) / max(baseY, 0.08f);
        float skinGate = smoothstep(0.06f, 0.18f, relRB) * smoothstep(0.025f, 0.095f, relRG);
        alpha *= darkGate * skinGate;
        if (alpha <= 0.001f) discard_fragment();
    }
    float3 amb = mix(float3(1.0f), clamp(uAmbient.rgb, 0.65f, 1.35f), clamp(uAmbient.w, 0.0f, 1.0f));
    float3 pigment = clamp(uColor.rgb * amb, 0.0f, 1.0f);
    float3 result;
    if (uMode.x < 0.5f) {
        result = mix(softLightBlend(base, pigment), base * mix(float3(1.0f), pigment, 0.68f), 0.45f);
    } else if (uMode.x < 1.5f) {
        float3 mult = base * mix(float3(1.0f), pigment, uMode.z > 0.5f ? 0.78f : 0.92f);
        result = uMode.z > 0.5f ? mix(mult, softLightBlend(base, pigment), 0.45f) : mult;
    } else {
        // v3.9.8 (makeup-4/v4): Guard brow-bone highlight over dark brow hairs & adapt highlight ceiling on deep skin
        if (uMode.y < 0.5f) {
            alpha *= smoothstep(0.12f, 0.28f, baseY);
            if (alpha <= 0.001f) discard_fragment();
        }
        float hiScale = mix(0.32f, 0.58f, smoothstep(0.18f, 0.52f, baseY));
        result = 1.0f - (1.0f - base) * (1.0f - pigment * hiScale);
    }
    if (uPore.x > 0.0f && uPore.y > 0.0f && (uPore.z > 0.0f || uPore.w > 0.0f)) {
        float2 st = uPore.xy * 1.5f;
        float3 avg = 0.25f * (
            tex0.sample(kLinearClamp, toMtlUv(clamp(suv + float2(-st.x, -st.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(suv + float2( st.x, -st.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(suv + float2(-st.x,  st.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(suv + float2( st.x,  st.y), 0.0f, 1.0f))).rgb);
        float poreHi = clamp(baseY - luma601(avg), -0.045f, 0.045f);
        result += float3(poreHi * uPore.z * 0.55f);
        if (uMode.z > 0.5f && uPore.w > 0.0f) {
            result += float3(min(poreHi, 0.0f) * uPore.w * 1.35f);
        }
    }
    return float4(clamp(result, 0.0f, 1.0f), alpha);
}

fragment float4 fs_makeup_lip(MakeupOut in [[stage_in]],
                              texture2d<float> tex0 [[texture(0)]],
                              texture2d<float> tex1 [[texture(1)]],
                              texture2d<float> tex2 [[texture(2)]],
                              constant Uniforms& uni [[buffer(1)]]) {
    float4 uLipColor = uni.u[0];
    float4 uLipStyle = uni.u[1];
    float4 uAmbient = uni.u[2];
    float4 uMouthEll = uni.u[3];
    float4 uMouthMeta = uni.u[4];
    float feather = tex1.sample(kLinearClamp, in.makeupUv).b;
    if (feather * uLipColor.a <= 0.001f) discard_fragment();
    float2 uv = clamp(in.screenUv, 0.0f, 1.0f);
    float vis = clamp(tex2.sample(kLinearClamp, toMtlUv(uv)).a * 1.04f - 0.02f, 0.0f, 1.0f);
    if (vis <= 0.002f) discard_fragment();
    // v3.8.0 Open-mouth geometric inner-mouth cavity cutout (exact screen-space inner lip ellipse)
    float mouthOpen = clamp(uMouthMeta.x, 0.0f, 1.0f);
    float openCavityGate = 1.0f;
    if (mouthOpen > 0.001f && uMouthEll.z > 0.0005f && uMouthEll.w > 0.0005f) {
        float asp = max(uMouthMeta.y, 0.1f);
        float2 md = float2(uv.x - uMouthEll.x, (uv.y - uMouthEll.y) / asp);
        float2 ax = uMouthMeta.zw;
        float axLen = length(ax);
        float2 uAxis = (axLen > 0.0001f) ? (ax / axLen) : float2(1.0f, 0.0f);
        float2 vAxis = float2(-uAxis.y, uAxis.x);
        float a = dot(md, uAxis) / max(uMouthEll.z, 0.0005f);
        float b = dot(md, vAxis) / max(uMouthEll.w, 0.0005f);
        float e2 = a * a + b * b;
        openCavityGate = 1.0f - mouthOpen * (1.0f - smoothstep(0.68f, 1.18f, e2));
        if (openCavityGate <= 0.002f) discard_fragment();
    }
    float3 base = tex0.sample(kLinearClamp, toMtlUv(uv)).rgb;
    float baseY = luma601(base);
    float darkGate = smoothstep(0.115f, 0.19f, baseY);
    float redExcess = base.r - max(base.g, base.b);
    float teethRedLo = mix(0.025f, 0.055f, mouthOpen);
    float teethRedHi = mix(0.095f, 0.130f, mouthOpen);
    float teethLike = smoothstep(0.42f, 0.66f, baseY) * (1.0f - smoothstep(teethRedLo, teethRedHi, redExcess));
    float teethGate = 1.0f - teethLike;
    float relLipHue = ((base.r - base.g) - 0.75f * max(base.g - base.b, 0.0f)) / max(baseY, 0.20f);
    float rimZone = 1.0f - smoothstep(0.35f, 0.92f, feather);
    float skinRimGate = mix(1.0f, smoothstep(0.08f, 0.26f, relLipHue), rimZone * 0.92f);
    float effFeather = feather * darkGate * teethGate * skinRimGate * vis * openCavityGate;
    float alpha = clamp(effFeather * uLipColor.a, 0.0f, 0.90f);
    if (alpha <= 0.001f) discard_fragment();
    float smoothY = baseY;
    if (uLipStyle.y > 0.0f && uLipStyle.z > 0.0f) {
        float2 stepUv = uLipStyle.yz * 2.0f;
        float3 avg = 0.25f * (
            tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-stepUv.x, -stepUv.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( stepUv.x, -stepUv.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-stepUv.x,  stepUv.y), 0.0f, 1.0f))).rgb +
            tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( stepUv.x,  stepUv.y), 0.0f, 1.0f))).rgb);
        smoothY = luma601(avg);
    }
    float3 amb = mix(float3(1.0f), clamp(uAmbient.rgb, 0.65f, 1.35f), clamp(uAmbient.w, 0.0f, 1.0f));
    float3 lipPigment = clamp(uLipColor.rgb * amb, 0.0f, 1.0f);
    float lipDetail = clamp(baseY - smoothY, -0.09f, 0.09f);
    float isGlossy = step(0.5f, uLipStyle.x);
    float pigY = max(luma601(lipPigment), 0.14f);
    float preLiftA = 0.58f * (1.0f - smoothstep(0.18f, 0.50f, smoothY)) * clamp(uLipColor.a * 1.35f, 0.25f, 1.0f);
    float liftedY = smoothY * (1.0f + preLiftA) / (1.0f + preLiftA * smoothY);
    float brightTame = smoothstep(0.46f, 0.64f, smoothY);
    float shadeY = mix(liftedY, min(liftedY, pigY * 0.92f), brightTame * 0.90f);
    float pigFloor = pigY * mix(0.72f, 1.02f, smoothstep(0.18f, 0.52f, liftedY));
    float targetY = mix(max(shadeY, mix(shadeY, pigFloor, 0.42f)), shadeY, brightTame);
    float3 tinted = clamp(fitGamut(lipPigment * (targetY / pigY), targetY), 0.0f, 1.0f);
    float3 softBase = base * (liftedY / max(baseY, 0.0001f));
    float pigMax = max(max(lipPigment.r, lipPigment.g), max(lipPigment.b, 0.45f));
    float3 rawStain = softBase * mix(float3(1.0f), clamp(lipPigment / pigMax, 0.48f, 1.05f), 0.45f);
    float stainY = max(luma601(rawStain), 0.0001f);
    float stainTargetY = mix(max(liftedY * 0.98f, stainY), min(liftedY, pigY * 0.95f), brightTame);
    float3 sheerStain = clamp(fitGamut(rawStain * (stainTargetY / stainY), stainTargetY), 0.0f, 1.0f);
    float chromaMix = clamp(mix(0.45f, 0.88f, smoothstep(0.15f, 0.80f, uLipColor.a)), 0.42f, 0.90f);
    float3 result = mix(sheerStain, tinted, chromaMix);
    result = clamp(result + float3(lipDetail * mix(1.15f, 0.85f, isGlossy)), 0.0f, 1.0f);
    if (isGlossy > 0.5f) {
        float lumaDrive = smoothstep(0.20f, 0.54f, baseY);
        float yawShift = clamp(uLipStyle.w * 0.18f, -0.14f, 0.14f);
        float pitchShift = clamp(uni.u[5].x, -0.50f, 0.50f) * 0.022f;
        float yawFront = 1.0f - 0.30f * clamp(abs(uLipStyle.w), 0.0f, 1.0f);
        float centerBelly = (1.0f - smoothstep(0.015f, 0.090f, abs(in.makeupUv.x - (0.5f + yawShift)))) * yawFront;
        float fresnelRim = clamp(abs(uLipStyle.w) * 0.22f, 0.0f, 0.14f) * smoothstep(0.03f, 0.14f, abs(in.makeupUv.x - 0.5f));
        float ridgeMask = clamp(0.88f + lipDetail * 5.2f, 0.20f, 1.45f);
        float dyLo = (in.makeupUv.y - (0.714f + pitchShift)) * 145.0f;
        float dyHi = (in.makeupUv.y - (0.673f + pitchShift * 0.70f)) * 165.0f;
        float lowerBand = exp(-(dyLo * dyLo));
        float upperBand = exp(-(dyHi * dyHi)) * 0.44f;
        float microGlint = smoothstep(0.014f, 0.048f, lipDetail) * centerBelly * 0.26f;
        float naturalHot = smoothstep(0.76f, 0.94f, baseY) * 0.26f;
        float glossDrive = clamp(uLipColor.a * 1.15f, 0.25f, 1.0f);
        float spec = clamp(((lowerBand + upperBand) * (centerBelly + fresnelRim) * lumaDrive * 0.76f + microGlint + naturalHot) * ridgeMask * effFeather * glossDrive, 0.0f, 0.68f);
        float3 specCol = clamp(float3(1.0f, 0.99f, 0.97f) * mix(float3(1.0f), amb, 0.35f), 0.0f, 1.0f);
        result = clamp(result + (specCol - result) * (spec * 0.48f), 0.0f, 1.0f);
    } else {
        float velvetSoft = smoothstep(0.68f, 0.92f, baseY) * 0.06f * effFeather;
        result = clamp(mix(result, tinted, velvetSoft), 0.0f, 1.0f);
    }
    return float4(clamp(result, 0.0f, 1.0f), alpha);
}

fragment float4 fs_makeup_iris(MakeupOut in [[stage_in]],
                               texture2d<float> tex0 [[texture(0)]],
                               texture2d<float> tex1 [[texture(1)]],
                               constant Uniforms& uni [[buffer(1)]]) {
    float4 uIris = uni.u[0];
    float4 uIrisTile = uni.u[1];
    float4 uIrisStrength = uni.u[2];
    float blink = smoothstep(0.06f, 0.13f, uIrisTile.z);
    if (blink <= 0.001f) discard_fragment();
    float aspect = max(uIris.w, 0.001f);
    float2 m = float2(in.screenUv.x, in.screenUv.y / aspect);
    float2 c = float2(uIris.x, uIris.y / aspect);
    float2 d = (m - c) / max(uIris.z, 0.0001f);
    if (length(d) >= 1.0f) discard_fragment();
    float3 base = tex0.sample(kLinearClamp, toMtlUv(clamp(in.screenUv, 0.0f, 1.0f))).rgb;
    float baseY = luma601(base);
    float2 localUv = clamp(d * 0.5f + 0.5f, 0.005f, 0.995f);
    float2 atlasUv = float2(uIrisTile.x + localUv.x * 0.5f, uIrisTile.y + (1.0f - localUv.y) * 0.5f);
    float4 lens = tex1.sample(kLinearClamp, atlasUv);
    float specGuard = 1.0f - smoothstep(0.70f, 0.90f, baseY);
    float lensA = clamp(lens.a * uIrisStrength.x * blink * specGuard, 0.0f, 1.0f);
    float lidShadow = mix(1.0f, 0.65f, smoothstep(0.25f, 0.95f, d.y));
    float3 lensRgb = clamp(lens.rgb * mix(0.45f, 1.15f, clamp(baseY * 2.4f, 0.0f, 1.0f)) * lidShadow, 0.0f, 1.0f);
    float clA = 0.0f;
    if (uIrisStrength.y > 0.0f) {
        float2 parallax = float2(clamp(uIrisTile.w * 0.18f, -0.12f, 0.12f), 0.0f);
        float2 p0 = d - (float2(-0.26f, 0.28f) + parallax);
        float2 p1 = d - (float2(0.22f, -0.18f) + parallax * 0.65f);
        float spot = exp(-dot(p0, p0) * 32.0f) + 0.45f * exp(-dot(p1, p1) * 58.0f);
        clA = clamp(spot * uIrisStrength.y * blink, 0.0f, 0.92f);
    }
    float finalA = 1.0f - (1.0f - lensA) * (1.0f - clA);
    if (finalA <= 0.001f) discard_fragment();
    float3 premul = lensRgb * lensA * (1.0f - clA) + float3(1.0f, 0.99f, 0.97f) * clA;
    return float4(clamp(premul / finalA, 0.0f, 1.0f), finalA);
}

fragment float4 fs_body_warp(QuadOut in [[stage_in]],
                             texture2d<float> tex0 [[texture(0)]],
                             constant Uniforms& uni [[buffer(1)]]) {
    float4 a = uni.u[0];
    float4 b = uni.u[1];
    float4 c = uni.u[2];
    float4 handShield = uni.u[3];
    float4 extra = uni.u[4];
    float aspect = max(c.z, 0.001f);
    float axisLen = length(a.zw);
    float2 uv = in.uv;
    if (axisLen >= 0.5f) {
        float2 axis = a.zw / axisLen;
        float legs = axisLen - 1.0f;
        float2 side = float2(-axis.y, axis.x);
        float2 hip = float2(a.x, a.y / aspect);
        float2 d = float2(uv.x, uv.y / aspect) - hip;
        float t = dot(d, axis);
        float s = dot(d, side);
        float torso = b.x;
        float width = b.y;
        if (legs > 0.0f && t > 0.0f) {
            float legKeep = 1.0f - smoothstep(1.35f * width, 3.80f * width, abs(s));
            float effL = legs * legKeep;
            float k = effL / (1.0f + effL);
            float cLeg = max(0.15f * torso, 0.001f);
            t = (t < cLeg) ? (t - k * t * t / (2.0f * cLeg)) : (t - k * (t - 0.5f * cLeg));
        }
        if (c.y > 0.0f) {
            float u = -(t + torso);
            if (u > 0.0f) {
                float band = (extra.x > 0.001f) ? extra.x : (0.3f * torso);
                float span = max(band * (1.0f + c.y), 0.001f);
                float rn = clamp(u / span, 0.0f, 1.0f);
                float lifted = u - c.y * band * (rn * rn * (3.0f - 2.0f * rn));
                float keep = 1.0f - smoothstep(1.20f * width, 2.80f * width, abs(s));
                t = -torso - mix(u, lifted, keep);
            }
        }
        if (b.z > 0.0f) {
            float tw = (t + 0.3f * torso) / (0.22f * torso);
            float r = abs(s) / (1.65f * width);
            float f = r < 1.0f ? (1.0f - r * r) * (1.0f - r * r) : 0.0f;
            float handKeep = 1.0f;
            if (c.w > 0.5f) {
                if (handShield.x >= 0.0f) {
                    float2 dh0 = float2(uv.x - handShield.x, (uv.y - handShield.y) / aspect);
                    handKeep *= smoothstep(0.12f * max(torso, 0.15f), 0.34f * max(torso, 0.15f), length(dh0));
                }
                if (handShield.z >= 0.0f) {
                    float2 dh1 = float2(uv.x - handShield.z, (uv.y - handShield.w) / aspect);
                    handKeep *= smoothstep(0.12f * max(torso, 0.15f), 0.34f * max(torso, 0.15f), length(dh1));
                }
            }
            s *= 1.0f + b.z * handKeep * exp(-0.5f * tw * tw) * f;
        }
        if (c.x > 0.0f) {
            float ts = (t + 0.95f * torso) / (0.18f * torso);
            float r = abs(s) / (1.85f * width);
            float f = r < 1.0f ? (1.0f - r * r) * (1.0f - r * r) : 0.0f;
            s *= 1.0f + c.x * exp(-0.5f * ts * ts) * f;
        }
        float2 m = hip + axis * t + side * s;
        if (b.w > 0.0f) {
            for (int i = 0; i < 2; ++i) {
                float2 center = hip - axis * (0.65f * torso) + side * ((float(i) * 2.0f - 1.0f) * 0.45f * width);
                float ratio = length(m - center) / max(0.56f * width, 0.001f);
                m = center + (m - center) * clamp(1.0f - (1.0f - ratio * ratio) * b.w, 0.0f, 1.0f);
            }
        }
        uv = float2(m.x, m.y * aspect);
    }
    return tex0.sample(kLinearClamp, toMtlUv(clamp(uv, 0.0f, 1.0f)));
}

inline float3 diag4Sample(texture2d<float> tex0, float2 uv, float2 d) {
    return 0.25f * (tex0.sample(kLinearClamp, toMtlUv(uv + float2(-d.x, -d.y))).rgb +
                    tex0.sample(kLinearClamp, toMtlUv(uv + float2( d.x, -d.y))).rgb +
                    tex0.sample(kLinearClamp, toMtlUv(uv + float2(-d.x,  d.y))).rgb +
                    tex0.sample(kLinearClamp, toMtlUv(uv + float2( d.x,  d.y))).rgb);
}

static inline float evalPortraitPrior(float2 uv, float aspect, float4 oval, float2 axis, float presence) {
    if (oval.z <= 0.001f || oval.w <= 0.001f || presence <= 0.001f) return 0.0f;
    float fLen = length(axis);
    float2 fu = fLen > 0.001f ? (axis / fLen) : float2(1.0f, 0.0f);
    float2 fuBody = normalize(mix(float2(1.0f, 0.0f), fu, 0.30f));
    float2 dp = float2(uv.x - oval.x, (uv.y - oval.y) / max(aspect, 0.0001f));
    float pa = dot(dp, fu) / max(oval.z, 0.0001f);
    float pb = dot(dp, float2(-fu.y, fu.x)) / max(oval.w, 0.0001f);
    float bodyRx = max(oval.z, oval.w * 0.77f);
    float ba = dot(dp, fuBody) / max(bodyRx, 0.0001f);
    float bb = dot(dp, float2(-fuBody.y, fuBody.x)) / max(oval.w, 0.0001f);
    float headHalo = (1.0f - smoothstep(0.88f, 1.40f, length(float2(pa, pb)))) * (1.0f - smoothstep(0.70f, 1.06f, pb));
    float down = -bb;
    float sideReach = mix(1.05f, 1.95f, smoothstep(0.55f, 1.35f, down));
    float neckChest = smoothstep(0.28f, 0.92f, down) * (1.0f - smoothstep(3.60f, 5.00f, down)) *
                      (1.0f - smoothstep(sideReach - 0.40f, sideReach + 0.45f, abs(ba)));
    return clamp(max(headHalo, neckChest) * clamp(presence, 0.0f, 1.0f), 0.0f, 1.0f);
}

fragment float4 fs_composite_pro(QuadOut in [[stage_in]],
                                 texture2d<float> tex0 [[texture(0)]],
                                 texture2d<float> tex1 [[texture(1)]],
                                 texture2d<float> tex2 [[texture(2)]],
                                 texture2d<float> tex3 [[texture(3)]],
                                 constant Uniforms& uni [[buffer(1)]]) {
    float4 uFrame = uni.u[0];
    float4 uParams = uni.u[1];
    float4 uDetails = uni.u[2];
    float4 uTone = uni.u[3];
    float4 uEye0 = uni.u[4];
    float4 uEye1 = uni.u[5];
    float4 uOval = uni.u[6];
    float4 uMouth = uni.u[7];
    float4 uEyeMask0 = uni.u[8];
    float4 uEyeMask1 = uni.u[9];
    float4 uGrade = uni.u[10];
    float4 uWbRow1 = uni.u[11];
    float4 uWbRow2 = uni.u[12];

    float2 uv = in.uv;
    if (uParams.x < -0.5f) return tex0.sample(kLinearClamp, toMtlUv(uv));
    float4 original = tex0.sample(kLinearClamp, toMtlUv(uv));
    float3 guidedB = original.rgb;
    float guidedA = 0.0f;
    if (uParams.y > 0.0f) {
        float4 coeff = tex1.sample(kLinearClamp, toMtlUv(uv));
        guidedB = coeff.rgb;
        guidedA = coeff.a;
    }
    float3 fineLow = original.rgb;
    float3 wideLow = original.rgb;
    if (uParams.y > 0.0f || uDetails.y > 0.0f) {
        fineLow = diag4Sample(tex0, uv, uFrame.xy * 0.5f);
        wideLow = diag4Sample(tex0, uv, uFrame.xy * 1.5f);
    }
    float4 sem = tex2.sample(kLinearClamp, toMtlUv(uv));
    float nonHair = clamp(sem.a * 1.04f - 0.02f, 0.0f, 1.0f);
    // v3.9.6/v3.9.7/v3.9.8 (skin-m3/skin-m5/tone-m3/tone-m5/tone-k2/Task 2.2): Evaluate portrait prior before polygon
    // decode so dual-face pre-weighted mode (uFrame.w >= 7.5f) can recover unscaled rawPoly per face with zero seam.
    float bodyPriorScale = clamp(1.0f - uEye1.y, 0.0f, 1.0f);
    float portraitPrior = evalPortraitPrior(uv, uFrame.z, uOval, float2(uEye0.w, uEye1.w), bodyPriorScale);
    if (uEye1.z > 0.5f) {
        portraitPrior = max(portraitPrior, evalPortraitPrior(uv, uFrame.z, uEyeMask0, uEyeMask1.xy, uEyeMask1.z));
    }
    float faceM = 0.0f, rawPoly = 0.0f, exclM = 0.0f, hiM = 0.0f, pres = 0.0f;
    if (uFrame.w >= 7.5f) {
        float priPres = clamp(uFrame.w - 8.0f, 0.0f, 1.0f);
        float secPres = (uEye1.z > 0.5f) ? clamp(uEyeMask1.w, 0.0f, 1.0f) : 0.0f;
        float dPri = (uOval.z > 0.001f && uOval.w > 0.001f)
            ? ellipseE(uv, uOval, float2(uEye0.w, uEye1.w), max(uFrame.z, 0.0001f)) : 100.0f;
        float dSec = (uEye1.z > 0.5f && uEyeMask0.z > 0.001f && uEyeMask0.w > 0.001f)
            ? ellipseE(uv, uEyeMask0, uEyeMask1.xy, max(uFrame.z, 0.0001f)) : 100.0f;
        float localPres = (dSec < dPri) ? secPres : priPres;
        pres = localPres;
        faceM = sem.r;
        rawPoly = (localPres > 0.01f) ? clamp(sem.r / localPres, 0.0f, 1.0f) : 0.0f;
        exclM = sem.g * smoothstep(0.0f, 0.02f, localPres);
        hiM = sem.b;
    } else if (uFrame.w >= 3.5f) {
        pres = clamp(uFrame.w - 4.0f, 0.0f, 1.0f);
        float polyActive = smoothstep(0.0f, 0.02f, pres);
        faceM = sem.r * pres;
        rawPoly = sem.r * polyActive;
        exclM = sem.g * polyActive;
        hiM = sem.b * pres;
    } else if (uFrame.w > 0.0f) {
        pres = clamp(uFrame.w, 0.0f, 1.0f);
        float2 em = faceMasks(uv, uFrame.z, pres, uOval, float2(uEye0.w, uEye1.w), uMouth, uEyeMask0, uEyeMask1);
        faceM = em.x; rawPoly = em.x; exclM = em.y; hiM = em.x * 0.3f;
    }
    float skinOnly = step(15.5f, uParams.x);
    float style = uParams.x - skinOnly * 16.0f;
    float yFine = max(luma709(fineLow), 0.0001f);
    float gate = skinWeight(fineLow);
    float chromaGate = smoothstep(0.045f, 0.10f, fineLow.r - fineLow.b);
    float relRB = (fineLow.r - fineLow.b) / max(yFine, 0.08f);
    float relRG = (fineLow.r - fineLow.g) / max(yFine, 0.08f);
    float maxF = max(max(fineLow.r, fineLow.g), fineLow.b);
    float minF = min(min(fineLow.r, fineLow.g), fineLow.b);
    float satF = (maxF - minF) / max(maxF, 0.001f);
    // v3.10.11: Reject bright low-saturation white/off-white clothing while preserving bright fair skin (sat >= 0.175).
    float whiteClothGuard = 1.0f - smoothstep(0.68f, 0.82f, yFine) * (1.0f - smoothstep(0.125f, 0.175f, satF));
    float warmPoly = smoothstep(0.065f, 0.165f, relRB) *
        smoothstep(0.010f, 0.065f, relRG + 0.015f);
    float polyGate = smoothstep(0.05f, 0.14f, yFine) *
        mix(0.90f * smoothstep(0.04f, 0.22f, rawPoly) * warmPoly, 1.0f, smoothstep(0.0f, 0.25f, gate)) *
        mix(whiteClothGuard, 1.0f, smoothstep(0.45f, 0.75f, rawPoly));
    // v3.9.3/v3.10.7/v3.10.11: Luminance-normalized body/neck skin gate with hemoglobin redness guard
    // and white-clothing guard suppresses warm/beige walls & white shirts while preserving fair/shaded/cool-LED skin.
    float normScale = clamp(0.68f / max(yFine, 0.14f), 1.0f, 3.0f);
    float gateNorm = skinWeight(clamp(fineLow * normScale, 0.0f, 1.0f));
    float pinkRatio = (fineLow.r - fineLow.g) / max(fineLow.r - fineLow.b, 0.001f);
    float hemoGate = max(smoothstep(0.51f, 0.60f, pinkRatio), smoothstep(0.15f, 0.23f, relRG));
    float rgGate = smoothstep(0.052f, 0.092f, relRG);
    float bodyChroma = smoothstep(0.090f, 0.150f, relRB) * rgGate * hemoGate;
    float bodyGate = max(gate * chromaGate * rgGate * hemoGate,
                         gateNorm * bodyChroma * smoothstep(0.16f, 0.25f, yFine)) * whiteClothGuard;
    // Protect clearly lit warm skin inside the inner face polygon from coarse 128x128 hairMask edge bleed
    // only along transition edges (smoothstep(0.05, 0.35, nonHair)) so high-confidence light/blonde bangs
    // (nonHair ~ 0) are never re-whitened as skin (v3.9.5 skin-n3) and outer feather rings stay gated.
    float hairSkinGuard = faceM * smoothstep(0.55f, 0.85f, rawPoly) * smoothstep(0.22f, 0.36f, yFine) * warmPoly;
    float effNonHair = max(nonHair, hairSkinGuard * smoothstep(0.05f, 0.35f, nonHair));
    float skin = clamp(faceM * polyGate + (1.0f - rawPoly) * bodyGate * portraitPrior * (1.0f - 0.70f * exclM), 0.0f, 1.0f) * effNonHair;
    float3 guided = clamp(original.rgb * guidedA + guidedB, 0.0f, 1.0f);
    float yOrig = luma709(original.rgb);
    float core = max(uGrade.y, 0.005f);
    float featureKeep = clamp(1.0f - exclM, 0.0f, 1.0f);
    float toneKeep = 1.0f - smoothstep(0.58f, 0.88f, exclM);
    float band = luma709(fineLow - wideLow);
    float micro = luma709(original.rgb - fineLow);
    float3 color = original.rgb;
    if (uParams.y > 0.0f) {
        float lowLightT = clamp(uWbRow2.w, 0.0f, 1.0f);
        float hairLo = mix(0.022f, 0.015f, lowLightT);
        float hairHi = mix(0.065f, 0.046f, lowLightT);
        float hairStrand = smoothstep(hairLo, hairHi, luma709(wideLow) - yOrig) * (1.0f - smoothstep(0.18f, 0.34f, yOrig));
        float bleedGuard = (1.0f - (1.0f - smoothstep(0.10f, 0.18f, yFine)) *
            smoothstep(0.045f, 0.105f, luma709(guided) - yFine)) * (1.0f - 0.82f * hairStrand);
        float loLine = 0.025f + 2.5f * (core - 0.005f);
        float dk = yFine - yOrig;
        float lineScore = 0.0f;
        if (abs(dk) > loLine && skin > 0.01f) {
            float2 tx = uFrame.xy;
            float sgn = dk >= 0.0f ? 1.0f : -1.0f;
            float d0a = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv + float2(tx.x, 0.0f))).rgb) - yOrig);
            float d0b = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv - float2(tx.x, 0.0f))).rgb) - yOrig);
            float d1a = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv + float2(0.0f, tx.y))).rgb) - yOrig);
            float d1b = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv - float2(0.0f, tx.y))).rgb) - yOrig);
            float d2a = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv + tx)).rgb) - yOrig);
            float d2b = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv - tx)).rgb) - yOrig);
            float d3a = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv + float2(tx.x, -tx.y))).rgb) - yOrig);
            float d3b = sgn * (luma709(tex0.sample(kLinearClamp, toMtlUv(uv + float2(-tx.x, tx.y))).rgb) - yOrig);
            float4 lm = 0.5f * float4(d0a + d0b, d1a + d1b, d2a + d2b, d3a + d3b);
            float pmaxMean = max(max(lm.x, lm.y), max(lm.z, lm.w));
            float pminMean = min(min(lm.x, lm.y), min(lm.z, lm.w));
            float4 ln = max(float4(min(d0a, d0b), min(d1a, d1b), min(d2a, d2b), min(d3a, d3b)), float4(0.0f));
            float pmaxMin = max(max(ln.x, ln.y), max(ln.z, ln.w));
            lineScore = smoothstep(0.45f, 0.75f, (pmaxMean - pminMean) / max(pmaxMean, 0.004f)) *
                        smoothstep(0.35f, 0.65f, pmaxMin / max(pmaxMean, 0.004f));
        }
        float darkKeep = smoothstep(loLine, loLine + 0.045f, dk) * max(smoothstep(0.28f, 0.58f, guidedA), lineScore);
        float brightKeep = smoothstep(loLine + 0.01f, loLine + 0.055f, -dk) * lineScore;
        float fineDark = (1.0f - max(darkKeep, brightKeep)) * bleedGuard;
        float skinGateSmooth = skinOnly > 0.5f ? skin : 1.0f;
        // v3.7.0 Pre-smooth isolated mid-band dark pore/blemish pre-lift (skips dark hair/lash/beard & flat skin)
        float3 darkDef = max(guided - original.rgb, float3(0.0f));
        float spotDelta = length(darkDef);
        float spotBand = smoothstep(0.018f, 0.055f, spotDelta) * (1.0f - smoothstep(0.145f, 0.240f, spotDelta));
        float notDarkHair = smoothstep(0.14f, 0.28f, yOrig);
        float smoothRamp = smoothstep(0.0f, 0.55f, uParams.y);
        float spotLift = spotBand * notDarkHair * skinGateSmooth * featureKeep * fineDark * smoothRamp * 0.42f;
        float3 preLifted = mix(original.rgb, guided, spotLift);
        // Green-dominant perceptual range kernel resists indoor R/B chroma noise while preserving crisp features
        float3 dEdge = preLifted - guided;
        float rEdge = sqrt(0.24f * dEdge.r * dEdge.r + 0.58f * dEdge.g * dEdge.g + 0.18f * dEdge.b * dEdge.b) * 1.73205f / 0.36f;
        float rEdge2 = rEdge * rEdge;
        // v3.9.6/v3.9.8 (skin-1/skin-2/skin-m4/m7): Softened lowLightT denominator (0.85..0.72) & higher mid-high
        // detail retention prevent dark-light waxiness while preserving fine hair strands and micro-pores.
        float stage1 = clamp(uParams.y / mix(0.85f, 0.72f, lowLightT), 0.0f, 1.0f);
        float smoothCover = stage1 * (0.80f + 0.20f * stage1);
        float detailKeep = 1.0f - 0.44f * smoothstep(0.60f, 1.0f, uParams.y);
        float invEdge = 1.0f / (1.0f + rEdge2 * rEdge2);
        // v3.10.10: Prevent motion-blurred / lagged hair in guided from dragging lit non-highlight forehead darker.
        float darkBleed = max(yOrig - luma709(guided), 0.0f);
        float darkBleedGuard = 1.0f - smoothstep(0.055f, 0.145f, darkBleed) * (1.0f - smoothstep(0.76f, 0.90f, yOrig));
        float kBase = smoothCover * 0.96f * skinGateSmooth * featureKeep * fineDark * invEdge * darkBleedGuard;
        float kSpot = smoothstep(0.050f, 0.090f, spotDelta) * (1.0f - smoothstep(0.145f, 0.240f, spotDelta)) *
                      (1.0f - lineScore) * notDarkHair * featureKeep * fineDark * skinGateSmooth * smoothRamp * 0.90f * invEdge;
        float k = max(kBase, kSpot);
        float preMicro = luma709(preLifted - fineLow);
        float tex = clamp(band, -0.018f, 0.035f) * smoothstep(core, 2.5f * core, abs(band));
        float microTex = clamp(preMicro, -0.022f, 0.022f) * smoothstep(core * 0.85f, core * 2.2f, abs(preMicro));
        color = mix(preLifted, guided, k) + float3((tex * mix(0.35f, 0.85f, uParams.w) + microTex * uGrade.z) * k * detailKeep);
    }
    float mouthZone = 0.0f;
    if (uMouth.z > 0.001f && exclM > 0.25f) {
        mouthZone = (1.0f - smoothstep(0.85f, 1.45f, ellipseE(uv, uMouth, float2(uEye0.w, uEye1.w), max(uFrame.z, 0.0001f)))) *
                    smoothstep(0.55f, 0.88f, exclM) * nonHair * pres;
    }
    if (uDetails.y > 0.0f) {
        // v3.7.0/v3.10.11 Log-compressed halo-free clarity with highlight/white-fabric undershoot suppression
        float gBand = (fineLow.g - wideLow.g) * 0.72f + band * 0.28f;
        float absBand = abs(gBand);
        float logGrad = sign(gBand) * log(1.0f + 42.0f * absBand) / 42.0f;
        float noiseGate = smoothstep(0.35f * core, 0.90f * core, absBand);
        float activity = noiseGate * mix(0.28f, 1.0f, smoothstep(1.1f * core, 3.2f * core, absBand));
        float region = mix(0.65f, 1.0f, exclM * pres) * (1.0f - 0.62f * skin * featureKeep * faceM);
        float nonExcl = 1.0f - exclM * pres;
        float ySharpHi = max(yOrig, yFine);
        float whiteSharpKeep = mix(1.0f, whiteClothGuard, nonExcl);
        float hiNegKeep = (1.0f - 0.90f * smoothstep(0.70f, 0.88f, ySharpHi) * nonExcl) * (0.12f + 0.88f * whiteSharpKeep);
        float negCap = mix(-0.045f, -0.012f, max(mouthZone, smoothstep(0.10f, 0.45f, faceM))) * hiNegKeep;
        float sharpDelta = clamp(logGrad * 2.15f, negCap, 0.068f * (0.35f + 0.65f * whiteSharpKeep));
        color += float3(sharpDelta * activity * uDetails.y * region);
    }
    color = clamp(color, 0.0f, 1.0f);
    float w = skin * toneKeep;
    if (uTone.z > 0.0f && w > 0.0f) {
        float yCur = luma709(color);
        float chCur = max(max(color.r, color.g), color.b) - min(min(color.r, color.g), color.b);
        float hotY = smoothstep(0.62f, 0.90f, yCur);
        float lowSat = 1.0f - smoothstep(0.08f, 0.30f, chCur);
        float tZone = mix(0.45f, 1.0f, clamp(hiM, 0.0f, 1.0f));
        float oilFace = smoothstep(0.10f, 0.45f, faceM);
        float oilMask = clamp(hotY * lowSat * tZone * w * oilFace * uTone.z, 0.0f, 0.65f);
        if (oilMask > 0.001f) {
            float3 matteRef = mix(color * 0.86f, max(color * 0.82f, min(color, guided * 0.94f + float3(0.03f, 0.02f, 0.01f))), step(0.001f, uParams.y));
            float yMat = luma709(matteRef);
            float3 warmSkin = clamp(mix(matteRef, float3(yMat * 1.06f, yMat * 0.97f, yMat * 0.90f), 0.28f), 0.0f, 1.0f);
            color = mix(color, warmSkin, oilMask);
        }
    }
    float globalLift = clamp(uGrade.w + 0.55f * max(uParams.z, 0.0f), 0.0f, 0.95f);
    if (globalLift > 0.001f) {
        float yAmb = luma709(color);
        float blackKeep = smoothstep(0.015f, 0.085f, yAmb);
        float hiProtect = 1.0f - 0.65f * smoothstep(0.72f, 0.96f, yAmb);
        float g = globalLift * blackKeep * hiProtect;
        float yNewAmb = yAmb * (1.0f + g) / (1.0f + g * yAmb);
        color *= yNewAmb / max(yAmb, 0.0001f);
        float satRestore = 1.0f + clamp((yNewAmb - yAmb) * 0.45f, 0.0f, 0.08f);
        color = float3(yNewAmb) + (color - float3(yNewAmb)) * satRestore;
        color = fitGamut(color, yNewAmb);
    } else if (uParams.z < -0.001f) {
        float yAmb = luma709(color);
        float bDim = clamp(-uParams.z, 0.0f, 1.0f) * 0.55f;
        float yNewAmb = yAmb / (1.0f + bDim * (1.0f - yAmb));
        color *= yNewAmb / max(yAmb, 0.0001f);
        color = fitGamut(color, yNewAmb);
    }
    if (uTone.x > 0.001f) {
        float ySc = luma709(color);
        float blackKeep = smoothstep(0.06f, 0.22f, ySc);
        float hiProtect = 1.0f - 0.85f * smoothstep(0.68f, 0.92f, ySc);
        float gSc = 0.16f * uTone.x * blackKeep * hiProtect * toneKeep;
        if (gSc > 0.0001f) {
            float yNewSc = ySc * (1.0f + gSc) / (1.0f + gSc * ySc);
            color *= yNewSc / max(ySc, 0.0001f);
            color = fitGamut(color, yNewSc);
        }
    }
    float yPre = luma709(color);
    float relightFill = 0.22f * uTone.w * w * faceM * (1.0f - smoothstep(0.20f, 0.55f, yPre));
    float liftA = 0.82f * uTone.x * w + relightFill;
    float rosyA = 0.25f * uTone.y * w;
    float sculptPlane = max(hiM - 0.18f * faceM, -0.05f * smoothstep(0.45f, 0.70f, yPre) * faceM);
    float sculpt = (0.30f * uDetails.x + 0.42f * uTone.w) * sculptPlane * w * faceM;
    if (liftA > 0.0f || rosyA > 0.0f || sculpt != 0.0f) {
        float y0 = luma709(color);
        if (uTone.x > 0.0f) {
            float chroma = max(color.r - color.b, 0.02f);
            float excess = smoothstep(0.32f, 0.56f, (color.g - color.b) / chroma);
            float target = color.b + 0.34f * chroma;
            color.g -= min(max(color.g - target, 0.0f) * excess * 0.75f * uTone.x, 0.035f) * w;
        }
        float y1 = max(luma709(color), 0.0001f);
        float shadowGate = smoothstep(0.04f, 0.13f, y0) * mix(0.80f, 1.0f, smoothstep(0.10f, 0.30f, y0));
        float hiRoll = 1.0f - 0.55f * smoothstep(0.78f, 0.96f, y0);
        float a = liftA * shadowGate * hiRoll;
        float y2 = y0 * (1.0f + a) / (1.0f + a * y0);
        if (sculpt != 0.0f) {
            // v3.9.16 (#13): Keep s in [0, 1] so quadratic tone curve stays monotone and y2 <= 1.0.
            float s = clamp(0.5f + sculpt, 0.0f, 1.0f);
            y2 = clamp((1.0f - 2.0f * s) * y2 * y2 + 2.0f * s * y2, 0.0f, 1.0f);
        }
        color *= y2 / y1;
        if (uTone.x > 0.0f) {
            // v3.9.8 (tone-7): Deep-skin porcelain washout guard (0 floor below y2=0.24) lifts dark skin warmly without grey cast.
            float coolW = clamp(uTone.x * w, 0.0f, 1.0f) * smoothstep(0.24f, 0.58f, y2);
            float3 kPorcelain = float3(1.0f, 0.94f, 0.90f) / luma709(float3(1.0f, 0.94f, 0.90f));
            float3 ivory = min(y2 * kPorcelain, float3(1.0f));
            color = mix(color, ivory, 0.32f * coolW);
            y2 = luma709(color);
        }
        if (rosyA > 0.0f) {
            float3 kRose = float3(1.0f, 0.90f, 0.93f) / luma709(float3(1.0f, 0.90f, 0.93f));
            color = mix(color, color * kRose, clamp(rosyA * 4.0f * y2 * (1.0f - y2) * 1.6f, 0.0f, 0.65f));
        }
        color = fitGamut(color, y2);
    }
    float faceExp = clamp(uTone.x + 0.35f * uTone.w, 0.0f, 1.35f);
    if (mouthZone > 0.001f && (faceExp > 0.001f || uTone.y > 0.001f)) {
        float yLip = luma709(color);
        float redEx = color.r - max(color.g, color.b);
        float notSeam = smoothstep(0.125f, 0.205f, yLip);
        float notTeeth = 1.0f - smoothstep(0.42f, 0.64f, yLip) * (1.0f - smoothstep(0.025f, 0.095f, redEx));
        float careGate = mouthZone * notSeam * notTeeth;
        float careW = clamp(careGate * smoothstep(0.15f, 0.80f, faceExp), 0.0f, 1.0f);
        float purpleCast = max(color.b - max(color.g, 0.80f * color.r), 0.0f);
        color.b = clamp(color.b - purpleCast * 0.50f * careW, 0.0f, 1.0f);
        float yCur = max(luma709(color), 0.0001f);
        float hiRoll = 1.0f - 0.72f * smoothstep(0.46f, 0.74f, yCur);
        float shadowFill = 0.20f * (1.0f - smoothstep(0.22f, 0.42f, yCur)) * clamp(faceExp + 0.35f * uTone.y, 0.0f, 1.0f);
        float lipA = (0.48f * faceExp * hiRoll + shadowFill) * careGate;
        float yNew = yCur * (1.0f + lipA) / (1.0f + lipA * yCur);
        color *= yNew / yCur;
        float satKeep = 1.0f + clamp((yNew - yCur) * 0.95f, 0.0f, 0.14f);
        color = float3(yNew) + (color - float3(yNew)) * satKeep;
        float muddyGate = (1.0f - smoothstep(0.05f, 0.15f, redEx)) * (1.0f - smoothstep(0.28f, 0.46f, yCur)) * careGate;
        float warmNudge = clamp(muddyGate * (faceExp * 0.35f + uTone.y * 0.45f) * 0.038f, 0.0f, 0.032f);
        color.r = clamp(color.r + warmNudge, 0.0f, 1.0f);
        color.g = clamp(color.g + warmNudge * 0.22f, 0.0f, 1.0f);
        color = fitGamut(color, luma709(color));
    }
    float ySat = luma709(color);
    color = mix(float3(ySat), color, uDetails.z);
    if (uDetails.z > 1.0f) { color = fitGamut(color, ySat); }
    color = mix(color, clamp(gradePro(color, style), 0.0f, 1.0f), uDetails.w);
    color = clamp(color, 0.0f, 1.0f);
    if (uGrade.x > 0.0f) {
        float level = color.b * 63.0f;
        float3 low = tex3.sample(kLinearClamp, lutCell(floor(level), color.rg)).rgb;
        float3 high = tex3.sample(kLinearClamp, lutCell(ceil(level), color.rg)).rgb;
        color = mix(color, mix(low, high, level - floor(level)), uGrade.x);
    }
    if (uWbRow1.w > 0.5f) {
        color = clamp(float3(dot(color, uEye0.xyz), dot(color, uWbRow1.xyz), dot(color, uWbRow2.xyz)), 0.0f, 1.0f);
    } else if (uEye0.x > 0.0001f) {
        color = clamp(color * uEye0.xyz, 0.0f, 1.0f);
    }
    float fusedGrain = fract(uEye1.x);
    if (fusedGrain > 0.0001f) {
        float grainPhase = floor(uEye1.x) / 63.0f;
        float2 grid = max(0.5f / max(uFrame.xy, float2(0.00001f)), float2(64.0f));
        float2 p = fmod(floor(uv * grid) + float2(grainPhase * 37.0f, grainPhase * 73.0f), 256.0f);
        float h = fract(sin(dot(p, float2(12.9898f, 78.233f))) * 43758.5453f);
        float s = clamp(fusedGrain, 0.0f, 0.50f);
        float yg = luma601(color);
        float midW = smoothstep(0.05f, 0.22f, yg) * (1.0f - smoothstep(0.78f, 0.96f, yg));
        // v3.9.8 (tone-6): Zero-mean organic film grain preserves midtone exposure without grey washout.
        color = clamp(color + float3((h - 0.5f) * s * 0.24f * midW), 0.0f, 1.0f);
    }
    return float4(color, original.a);
}

fragment float4 fs_temporal_denoise(QuadOut in [[stage_in]],
                                    texture2d<float> tex0 [[texture(0)]],
                                    texture2d<float> tex1 [[texture(1)]],
                                    constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float4 current = tex0.sample(kLinearClamp, muv);
    float3 previous = tex1.sample(kLinearClamp, muv).rgb;
    float3 delta = abs(current.rgb - previous);
    float diff = max(max(delta.r, delta.g), delta.b);
    if (uni.u[0].w > 0.0f) {
        float2 stepUv = float2(uni.u[0].w * 2.5f, uni.u[0].w * 2.5f);
        float2 offs[4] = {
            float2( stepUv.x,  stepUv.y), float2(-stepUv.x, -stepUv.y),
            float2( stepUv.x, -stepUv.y), float2(-stepUv.x,  stepUv.y)
        };
        for (int i = 0; i < 4; ++i) {
            float2 tuv = clamp(muv + offs[i], 0.0f, 1.0f);
            float3 dt = abs(tex0.sample(kLinearClamp, tuv).rgb - tex1.sample(kLinearClamp, tuv).rgb);
            diff = max(diff, max(max(dt.r, dt.g), dt.b));
        }
    }
    float weight = uni.u[0].x * (1.0f - smoothstep(uni.u[0].y, uni.u[0].z, diff));
    return float4(mix(current.rgb, previous, weight), current.a);
}

fragment float4 fs_bg_premask(QuadOut in [[stage_in]],
                              texture2d<float> tex0 [[texture(0)]],
                              texture2d<float> tex1 [[texture(1)]],
                              constant Uniforms& uni [[buffer(1)]]) {
    if (uni.u[1].x > 0.0f && uni.u[1].y > 0.0f) {
        float2 d = uni.u[1].xy;
        float4 acc = float4(0.0f);
        float2 offs[4] = { float2(-d.x, -d.y), float2(d.x, -d.y), float2(-d.x, d.y), float2(d.x, d.y) };
        for (int i = 0; i < 4; ++i) {
            float2 tuv = toMtlUv(clamp(in.uv + offs[i], 0.0f, 1.0f));
            float bg = 1.0f - smoothstep(uni.u[0].y, uni.u[0].z, tex1.sample(kLinearClamp, tuv).r);
            acc += float4(tex0.sample(kLinearClamp, tuv).rgb * bg, bg);
        }
        return acc * 0.25f;
    }
    float2 muv = toMtlUv(in.uv);
    float3 color = tex0.sample(kLinearClamp, muv).rgb;
    float person = tex1.sample(kLinearClamp, muv).r;
    float bg = 1.0f - smoothstep(uni.u[0].y, uni.u[0].z, person);
    return float4(color * bg, bg);
}

fragment float4 fs_bg_blur(QuadOut in [[stage_in]],
                           texture2d<float> tex0 [[texture(0)]],
                           constant Uniforms& uni [[buffer(1)]]) {
    float2 step = uni.u[0].xy;
    float4 sum = tex0.sample(kLinearClamp, toMtlUv(in.uv)) * 0.2270270f;
    sum += (tex0.sample(kLinearClamp, toMtlUv(in.uv + step * 1.3846154f)) +
            tex0.sample(kLinearClamp, toMtlUv(in.uv - step * 1.3846154f))) * 0.3162162f;
    sum += (tex0.sample(kLinearClamp, toMtlUv(in.uv + step * 3.2307692f)) +
            tex0.sample(kLinearClamp, toMtlUv(in.uv - step * 3.2307692f))) * 0.0702703f;
    return sum;
}

fragment float4 fs_bg_mix(QuadOut in [[stage_in]],
                          texture2d<float> tex0 [[texture(0)]],
                          texture2d<float> tex1 [[texture(1)]],
                          texture2d<float> tex2 [[texture(2)]],
                          constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float4 color = tex0.sample(kLinearClamp, muv);
    float person = tex2.sample(kLinearClamp, muv).r;
    float4 blurSample = tex1.sample(kLinearClamp, muv);
    float3 blurred = blurSample.a > 0.02f ? clamp(blurSample.rgb / blurSample.a, 0.0f, 1.0f) : color.rgb;
    float head = 0.0f;
    float faceCore = 0.0f;
    if (uni.u[2].w > 0.001f) {
        float rFace = sqrt(ellipseE(in.uv, uni.u[1], uni.u[2].xy, max(uni.u[2].z, 0.0001f)));
        head = 1.0f - smoothstep(2.0f, 2.8f, rFace);
        faceCore = (1.0f - smoothstep(0.84f, 1.08f, rFace)) * clamp(uni.u[2].w, 0.0f, 1.0f) * 0.98f;
    }
    if (uni.u[4].z > 0.001f) {
        float rFace2 = sqrt(ellipseE(in.uv, uni.u[3], uni.u[4].xy, max(uni.u[2].z, 0.0001f)));
        head = max(head, 1.0f - smoothstep(2.0f, 2.8f, rFace2));
        faceCore = max(faceCore, (1.0f - smoothstep(0.84f, 1.08f, rFace2)) * clamp(uni.u[4].z, 0.0f, 1.0f) * 0.98f);
    }
    float fg = smoothstep(0.15f, 0.30f, abs(luma709(color.rgb - blurred))) * smoothstep(0.02f, 0.10f, person) * head;
    float keep = max(max(smoothstep(uni.u[0].y, uni.u[0].z, person), uni.u[0].w * fg), faceCore);
    return float4(mix(color.rgb, mix(blurred, color.rgb, keep), uni.u[0].x), color.a);
}

fragment float4 fs_hair_alpha(SemanticOut in [[stage_in]],
                              texture2d<float> tex0 [[texture(0)]],
                              texture2d<float> tex1 [[texture(1)]],
                              constant Uniforms& uni [[buffer(1)]]) {
    float nonHair = 1.0f;
    float inFace = 0.0f;
    float beardShield = 0.0f;
    bool hasFace = (uni.u[3].w > 0.5f && uni.u[3].w < 2.5f);
    bool blurOnlyGuard = (uni.u[3].w > 1.5f);
    if (hasFace) {
        float asp = max(uni.u[3].z, 0.0001f);
        float2 df = float2(in.dst.x - uni.u[2].x, (in.dst.y - uni.u[2].y) / asp);
        float fa = clamp(dot(df, uni.u[3].xy) / max(uni.u[2].z, 0.0001f), -4.0f, 4.0f);
        float fb = clamp(dot(df, float2(-uni.u[3].y, uni.u[3].x)) / max(uni.u[2].w, 0.0001f), -4.0f, 4.0f);
        inFace = 1.0f - smoothstep(0.50f, 1.0f, fa * fa + fb * fb);
        beardShield = (1.0f - smoothstep(0.62f, 0.90f, abs(fa))) *
                      (1.0f - smoothstep(0.05f, 0.34f, fb));
    }
    if (uni.u[7].z > 0.5f) {
        float asp = max(uni.u[3].z, 0.0001f);
        float2 df2 = float2(in.dst.x - uni.u[6].x, (in.dst.y - uni.u[6].y) / asp);
        float fa2 = clamp(dot(df2, uni.u[7].xy) / max(uni.u[6].z, 0.0001f), -4.0f, 4.0f);
        float fb2 = clamp(dot(df2, float2(-uni.u[7].y, uni.u[7].x)) / max(uni.u[6].w, 0.0001f), -4.0f, 4.0f);
        inFace = max(inFace, 1.0f - smoothstep(0.50f, 1.0f, fa2 * fa2 + fb2 * fb2));
        beardShield = max(beardShield, (1.0f - smoothstep(0.62f, 0.90f, abs(fa2))) *
                                       (1.0f - smoothstep(0.05f, 0.34f, fb2)));
    }
    if (uni.u[0].w > 0.001f) {
        float2 muv = float2(uni.u[0].x * in.src.x + uni.u[0].y * in.src.y + uni.u[0].z,
                            uni.u[1].x * in.src.x + uni.u[1].y * in.src.y + uni.u[1].z);
        float inBounds = step(0.0f, muv.x) * step(muv.x, 1.0f) * step(0.0f, muv.y) * step(muv.y, 1.0f);
        float hair = tex0.sample(kLinearClamp, toMtlUv(muv)).r * inBounds;
        float h = 0.0f;
        if (blurOnlyGuard) {
            // v3.9.8 (skin-d2): Protect high-confidence hair outside face while keeping forehead 100% hole-free.
            h = smoothstep(0.72f, 0.90f, hair) * (1.0f - inFace) * (1.0f - beardShield);
        } else {
            float bias = 0.15f * inFace;
            h = smoothstep(0.35f + bias, 0.65f + bias, hair) * (1.0f - beardShield);
        }
        nonHair = clamp(1.0f - uni.u[0].w * h, 0.0f, 1.0f);
    }
    if (uni.u[1].w > 0.001f) {
        float3 oa0 = (uni.u[4].w > 0.5f) ? uni.u[4].xyz : uni.u[0].xyz;
        float3 oa1 = (uni.u[4].w > 0.5f) ? uni.u[5].xyz : uni.u[1].xyz;
        float2 ouv = float2(oa0.x * in.src.x + oa0.y * in.src.y + oa0.z,
                            oa1.x * in.src.x + oa1.y * in.src.y + oa1.z);
        float occIn = step(0.0f, ouv.x) * step(ouv.x, 1.0f) * step(0.0f, ouv.y) * step(ouv.y, 1.0f);
        float occ = mix(1.0f, tex1.sample(kLinearClamp, toMtlUv(ouv)).r, occIn);
        nonHair *= mix(1.0f, smoothstep(0.25f, 0.70f, occ), clamp(uni.u[1].w, 0.0f, 1.0f));
    } else if (uni.u[5].w > 0.001f) {
        // v3.9.8/v3.10.10 (skin-5/tone-v1): Constrain outside-face alpha by affine-compensated 6-class/portrait person probability.
        float2 puv = in.dst;
        float pIn = 1.0f;
        if (uni.u[4].w > 0.5f) {
            puv = float2(uni.u[4].x * in.src.x + uni.u[4].y * in.src.y + uni.u[4].z,
                         uni.u[5].x * in.src.x + uni.u[5].y * in.src.y + uni.u[5].z);
            pIn = step(0.0f, puv.x) * step(puv.x, 1.0f) * step(0.0f, puv.y) * step(puv.y, 1.0f);
        }
        float personProb = mix(1.0f, tex1.sample(kLinearClamp, toMtlUv(clamp(puv, 0.0f, 1.0f))).r, pIn);
        float personKeep = max(inFace, smoothstep(0.38f, 0.68f, personProb));
        nonHair *= mix(1.0f, personKeep, clamp(uni.u[5].w, 0.0f, 1.0f));
    }
    return float4(0.0f, 0.0f, 0.0f, nonHair);
}

fragment float4 fs_bg_hair_merge(QuadOut in [[stage_in]],
                                 texture2d<float> tex0 [[texture(0)]],
                                 texture2d<float> tex1 [[texture(1)]],
                                 constant Uniforms& uni [[buffer(1)]]) {
    float2 muvBase = toMtlUv(in.uv);
    float person = tex0.sample(kLinearClamp, muvBase).r;
    float2 muv = float2(uni.u[0].x * in.uv.x + uni.u[0].y * in.uv.y + uni.u[0].z,
                        uni.u[1].x * in.uv.x + uni.u[1].y * in.uv.y + uni.u[1].z);
    float inBounds = step(0.0f, muv.x) * step(muv.x, 1.0f) * step(0.0f, muv.y) * step(muv.y, 1.0f);
    float hair = tex1.sample(kLinearClamp, toMtlUv(muv)).r * inBounds;
    bool hasPri = (uni.u[3].w > 0.5f);
    bool hasSec = (uni.u[5].z > 0.5f);
    float head = 1.0f;
    if (hasPri || hasSec) {
        float asp = max(uni.u[3].z, 0.0001f);
        head = 0.0f;
        if (hasPri) head = max(head, 1.0f - smoothstep(2.0f, 2.8f, sqrt(ellipseE(in.uv, uni.u[2], uni.u[3].xy, asp))));
        if (hasSec) head = max(head, 1.0f - smoothstep(2.0f, 2.8f, sqrt(ellipseE(in.uv, uni.u[4], uni.u[5].xy, asp))));
    }
    float merged = max(person, head * uni.u[0].w * smoothstep(0.30f, 0.65f, hair));
    return float4(merged, merged, merged, 1.0f);
}

inline float personAnchorShieldMtl(float2 uv, float4 o, float2 u, float aspect, float presence) {
    if (presence <= 0.001f) return 0.0f;
    float2 d = float2(uv.x - o.x, (uv.y - o.y) / aspect);
    float a = clamp(dot(d, u) / max(o.z, 0.0001f), -6.0f, 6.0f);
    float b = clamp(dot(d, float2(-u.y, u.x)) / max(o.w, 0.0001f), -6.0f, 6.0f);
    float jawT = clamp((-b - 0.05f) / 0.75f, 0.0f, 1.0f);
    float browT = clamp((b - 0.25f) / 0.55f, 0.0f, 1.0f);
    float halfW = mix(0.66f, 0.34f, jawT) * (1.0f - 0.25f * browT);
    float2 q = float2(a / max(halfW, 0.15f), (b + 0.04f) / 0.68f);
    float rShield = sqrt(dot(q, q));
    float faceCore = (1.0f - smoothstep(0.72f, 0.92f, rShield)) * 0.98f;
    float down = -b;
    float neckBand = smoothstep(0.65f, 0.88f, down) * (1.0f - smoothstep(1.32f, 1.54f, down));
    float neckCore = neckBand * (1.0f - smoothstep(0.28f, 0.42f, abs(a))) * 0.97f;
    return clamp(max(faceCore, neckCore) * presence, 0.0f, 1.0f);
}

fragment float4 fs_bg_virtual_mix(QuadOut in [[stage_in]],
                                  texture2d<float> tex0 [[texture(0)]],
                                  texture2d<float> tex1 [[texture(1)]],
                                  texture2d<float> tex2 [[texture(2)]],
                                  constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float4 color = tex0.sample(kLinearClamp, muv);
    float2 bgUv = clamp(float2(in.uv.x * uni.u[1].x + uni.u[1].z, (1.0f - in.uv.y) * uni.u[1].y + uni.u[1].w), 0.0f, 1.0f);
    float3 vbg = tex1.sample(kLinearClamp, bgUv).rgb;
    float person = tex2.sample(kLinearClamp, muv).r;
    float asp = max(uni.u[3].z, 0.0001f);
    float shield0 = personAnchorShieldMtl(in.uv, uni.u[2], uni.u[3].xy, asp, clamp(uni.u[0].w, 0.0f, 1.0f));
    float shield1 = personAnchorShieldMtl(in.uv, uni.u[4], uni.u[5].xy, asp, clamp(uni.u[3].w, 0.0f, 1.0f));
    float keep = clamp(max(smoothstep(uni.u[0].y, uni.u[0].z, person), max(shield0, shield1)), 0.0f, 1.0f);
    float2 wrapD = float2(0.020f, 0.020f);
    float3 vbgAmb = 0.20f * (
        vbg +
        tex1.sample(kLinearClamp, clamp(bgUv + float2( wrapD.x, 0.0f), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(-wrapD.x, 0.0f), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(0.0f,  wrapD.y), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(0.0f, -wrapD.y), 0.0f, 1.0f)).rgb
    );
    float edgeBand = smoothstep(0.05f, 0.45f, keep) * (1.0f - smoothstep(0.55f, 0.92f, keep));
    float darkBgSpill = clamp((dot(vbgAmb, float3(0.299f, 0.587f, 0.114f)) -
                               dot(color.rgb, float3(0.299f, 0.587f, 0.114f))) * 1.6f, 0.0f, 1.0f);
    float3 despilled = mix(color.rgb, max(color.rgb, mix(color.rgb, vbgAmb, 0.65f)),
                           edgeBand * (1.0f - keep) * darkBgSpill * 0.85f);
    float3 rimGlow = max(despilled, vbgAmb * 0.90f);
    float3 fgWrapped = mix(despilled, mix(rimGlow, vbgAmb, 0.14f), edgeBand * 0.14f);
    return float4(mix(color.rgb, mix(vbg, fgWrapped, keep), uni.u[0].x), color.a);
}

fragment float4 fs_sticker_quad(QuadOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float4 s = tex0.sample(kLinearClamp, in.uv);
    return float4(s.rgb, s.a * uni.u[0].x);
}

fragment float4 fs_matte_refine(QuadOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                texture2d<float> tex1 [[texture(1)]],
                                texture2d<float> tex2 [[texture(2)]],
                                texture2d<float> tex3 [[texture(3)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float cMask = tex0.sample(kLinearClamp, muv).r;
    float3 cRgb = tex1.sample(kLinearClamp, muv).rgb;
    float inv2Sig2 = 0.5f / max(uni.u[1].x * uni.u[1].x, 0.0005f);
    float2 dIn = uni.u[0].xy * 1.6f;
    float2 dOut = uni.u[0].xy * 4.2f;
    float sumW = 0.85f;
    float sumM = cMask * 0.85f;
    float minSameBg = 1.0f;
    float contrastFg = 0.0f;
    float spatialGrad = 0.0f;

    float2 offs[8] = {
        float2(-dIn.x, -dIn.y), float2(dIn.x, -dIn.y),
        float2(-dIn.x,  dIn.y), float2(dIn.x,  dIn.y),
        float2(-dOut.x, 0.0f),  float2(dOut.x, 0.0f),
        float2(0.0f, -dOut.y),  float2(0.0f,  dOut.y)
    };
    float3 cRgb0 = cRgb;
    float3 cRgb3 = cRgb;
    for (int i = 0; i < 8; ++i) {
        float2 nuv = clamp(muv + offs[i], 0.0f, 1.0f);
        float3 nRgb = tex1.sample(kLinearClamp, nuv).rgb;
        float nM = tex0.sample(kLinearClamp, nuv).r;
        if (i == 0) cRgb0 = nRgb;
        if (i == 3) cRgb3 = nRgb;
        float3 dc = nRgb - cRgb;
        float w = exp(-dot(dc, dc) * inv2Sig2);
        sumW += w;
        sumM += w * nM;
        minSameBg = min(minSameBg, mix(1.0f, nM, w));
        contrastFg = max(contrastFg, smoothstep(0.72f, 0.92f, nM) * smoothstep(0.10f, 0.22f, length(dc)));
        if (i < 4) {
            float3 ad = abs(dc);
            spatialGrad = max(spatialGrad, max(ad.x, max(ad.y, ad.z)));
        }
    }

    float bilat = clamp(sumM / sumW, 0.0f, 1.0f);
    float haloZone = 1.0f - smoothstep(0.86f, 0.96f, bilat);
    float guidedMask = mix(bilat, min(bilat, minSameBg), contrastFg * haloZone);
    float outMask = guidedMask;
    if (uni.u[0].w > 0.5f && uni.u[0].z > 0.001f) {
        float pMask = tex2.sample(kLinearClamp, muv).r;
        float3 pRgb = tex3.sample(kLinearClamp, muv).rgb;
        float3 pRgb0 = tex3.sample(kLinearClamp, clamp(muv + offs[0], 0.0f, 1.0f)).rgb;
        float3 pRgb3 = tex3.sample(kLinearClamp, clamp(muv + offs[3], 0.0f, 1.0f)).rgb;
        float3 dC = abs(cRgb - pRgb);
        float3 d0 = abs(cRgb0 - pRgb0);
        float3 d3 = abs(cRgb3 - pRgb3);
        float rgbDiff = max(max(dC.r, max(dC.g, dC.b)),
                        0.75f * max(max(d0.r, max(d0.g, d0.b)), max(d3.r, max(d3.g, d3.b))));
        // v3.9.8 (seg-9): Symmetric edge motion release (both fast arm expansion and retreat) & lighter spatialGrad clamp.
        float effRgbDiff = max(rgbDiff - 0.26f * spatialGrad, 0.0f);
        float shrinkClear = max(abs(pMask - guidedMask) - 0.42f, 0.0f) * 0.16f;
        float motion = max(effRgbDiff, shrinkClear);
        float lowContrastRelease = smoothstep(0.35f, 0.70f, abs(guidedMask - pMask)) * smoothstep(0.008f, 0.025f, rgbDiff);
        float keep = uni.u[0].z * (1.0f - smoothstep(uni.u[1].y, uni.u[1].z, motion)) * (1.0f - lowContrastRelease);
        outMask = mix(guidedMask, pMask, keep);
    }
    outMask = mix(cMask, outMask, clamp(uni.u[1].w, 0.0f, 1.0f));
    return float4(outMask, outMask, outMask, 1.0f);
}

fragment float4 fs_blemish_heal(QuadOut in [[stage_in]],
                                texture2d<float> tex0 [[texture(0)]],
                                texture2d<float> tex1 [[texture(1)]],
                                constant Uniforms& uni [[buffer(1)]]) {
    float2 uv = in.uv;
    float4 orig = tex0.sample(kLinearClamp, toMtlUv(uv));
    float4 sem = tex1.sample(kLinearClamp, toMtlUv(uv));
    float skinMask = sem.r * (1.0f - sem.g) * clamp(sem.a * 1.04f - 0.02f, 0.0f, 1.0f) * uni.u[0].w;
    if (skinMask <= 0.01f || uni.u[0].z <= 0.001f) {
        return orig;
    }
    float2 r = uni.u[0].xy * 5.5f;
    float2 rd = r * 0.7071f;
    float3 s0 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( r.x, 0.0f), 0.0f, 1.0f))).rgb;
    float3 s1 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-r.x, 0.0f), 0.0f, 1.0f))).rgb;
    float3 s2 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(0.0f,  r.y), 0.0f, 1.0f))).rgb;
    float3 s3 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(0.0f, -r.y), 0.0f, 1.0f))).rgb;
    float3 s4 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( rd.x,  rd.y), 0.0f, 1.0f))).rgb;
    float3 s5 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-rd.x,  rd.y), 0.0f, 1.0f))).rgb;
    float3 s6 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( rd.x, -rd.y), 0.0f, 1.0f))).rgb;
    float3 s7 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-rd.x, -rd.y), 0.0f, 1.0f))).rgb;
    float3 ringAvg = (s0 + s1 + s2 + s3 + s4 + s5 + s6 + s7) * 0.125f;

    float3 d0 = s0 - ringAvg; float3 d1 = s1 - ringAvg;
    float3 d2 = s2 - ringAvg; float3 d3 = s3 - ringAvg;
    float spread = 0.25f * (
        sqrt(0.24f * d0.r * d0.r + 0.58f * d0.g * d0.g + 0.18f * d0.b * d0.b) +
        sqrt(0.24f * d1.r * d1.r + 0.58f * d1.g * d1.g + 0.18f * d1.b * d1.b) +
        sqrt(0.24f * d2.r * d2.r + 0.58f * d2.g * d2.g + 0.18f * d2.b * d2.b) +
        sqrt(0.24f * d3.r * d3.r + 0.58f * d3.g * d3.g + 0.18f * d3.b * d3.b)
    ) * 1.73205f;
    float yC = luma709(orig.rgb);
    float yR = luma709(ringAvg);
    float darkDeficit = max(yR - yC, 0.0f);
    float redC = orig.r - 0.5f * (orig.g + orig.b);
    float redR = ringAvg.r - 0.5f * (ringAvg.g + ringAvg.b);
    float redExcess = max(redC - redR, 0.0f);

    // v3.9.8 (skin-6): Anisotropic line/stubble guard + dual-scale 10.5px outer ring for larger acne marks.
    float pH = max(0.5f * (luma709(s0) + luma709(s1)) - yC, 0.0f);
    float pV = max(0.5f * (luma709(s2) + luma709(s3)) - yC, 0.0f);
    float pD1 = max(0.5f * (luma709(s4) + luma709(s7)) - yC, 0.0f);
    float pD2 = max(0.5f * (luma709(s5) + luma709(s6)) - yC, 0.0f);
    float minAxis = min(min(pH, pV), min(pD1, pD2));
    float maxAxis = max(max(pH, pV), max(pD1, pD2));
    float anisoGuard = mix(1.0f, smoothstep(0.05f, 0.35f, minAxis / max(maxAxis, 0.005f)),
                           smoothstep(0.025f, 0.070f, darkDeficit));

    float uniformRing = 1.0f - smoothstep(0.055f, 0.145f, spread);
    float spot1 = max(smoothstep(0.032f, 0.110f, darkDeficit), smoothstep(0.028f, 0.095f, redExcess)) *
                  uniformRing * anisoGuard;

    float2 r2 = uni.u[0].xy * 10.5f;
    float2 rd2 = r2 * 0.7071f;
    float3 o0 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( r2.x, 0.0f), 0.0f, 1.0f))).rgb;
    float3 o1 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-r2.x, 0.0f), 0.0f, 1.0f))).rgb;
    float3 o2 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(0.0f,  r2.y), 0.0f, 1.0f))).rgb;
    float3 o3 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(0.0f, -r2.y), 0.0f, 1.0f))).rgb;
    float3 o4 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( rd2.x,  rd2.y), 0.0f, 1.0f))).rgb;
    float3 o5 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-rd2.x,  rd2.y), 0.0f, 1.0f))).rgb;
    float3 o6 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2( rd2.x, -rd2.y), 0.0f, 1.0f))).rgb;
    float3 o7 = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + float2(-rd2.x, -rd2.y), 0.0f, 1.0f))).rgb;
    float3 ringAvg2 = (o0 + o1 + o2 + o3 + o4 + o5 + o6 + o7) * 0.125f;
    float3 od0 = o0 - ringAvg2; float3 od1 = o1 - ringAvg2;
    float3 od2 = o2 - ringAvg2; float3 od3 = o3 - ringAvg2;
    float spread2 = 0.25f * (
        sqrt(0.24f * od0.r * od0.r + 0.58f * od0.g * od0.g + 0.18f * od0.b * od0.b) +
        sqrt(0.24f * od1.r * od1.r + 0.58f * od1.g * od1.g + 0.18f * od1.b * od1.b) +
        sqrt(0.24f * od2.r * od2.r + 0.58f * od2.g * od2.g + 0.18f * od2.b * od2.b) +
        sqrt(0.24f * od3.r * od3.r + 0.58f * od3.g * od3.g + 0.18f * od3.b * od3.b)
    ) * 1.73205f;
    float yR2 = luma709(ringAvg2);
    float redR2 = ringAvg2.r - 0.5f * (ringAvg2.g + ringAvg2.b);
    float darkDef2 = max(yR2 - yC, 0.0f);
    float redEx2 = max(redC - redR2, 0.0f);
    float oH = max(0.5f * (luma709(o0) + luma709(o1)) - yC, 0.0f);
    float oV = max(0.5f * (luma709(o2) + luma709(o3)) - yC, 0.0f);
    float oD1 = max(0.5f * (luma709(o4) + luma709(o7)) - yC, 0.0f);
    float oD2 = max(0.5f * (luma709(o5) + luma709(o6)) - yC, 0.0f);
    float oMinAxis = min(min(oH, oV), min(oD1, oD2));
    float oMaxAxis = max(max(oH, oV), max(oD1, oD2));
    float aniso2 = mix(1.0f, smoothstep(0.08f, 0.40f, oMinAxis / max(oMaxAxis, 0.005f)),
                       smoothstep(0.025f, 0.070f, darkDef2));
    // v3.9.9: Reject diagonal stubble/hairs & small dots on the 10.5px ring via inner isotropy & body extent.
    float innerIsotropic = 1.0f - smoothstep(0.06f, 0.16f, maxAxis - minAxis);
    float largeBody = smoothstep(0.015f, 0.055f, max(yR2 - yR, redR - redR2));
    float spot2 = max(smoothstep(0.036f, 0.120f, darkDef2), smoothstep(0.032f, 0.105f, redEx2)) *
                  (1.0f - smoothstep(0.055f, 0.140f, spread2)) * aniso2 * innerIsotropic * largeBody;

    float spot = max(spot1, spot2);
    float outerW = smoothstep(0.05f, 0.35f, spot2 - spot1 * 0.65f);
    float3 healTarget = mix(ringAvg, ringAvg2, outerW);
    float notBlack = smoothstep(0.08f, 0.18f, yC);
    float healAlpha = clamp(spot * notBlack * skinMask * uni.u[0].z * 0.92f, 0.0f, 0.90f);
    return float4(mix(orig.rgb, healTarget, healAlpha), orig.a);
}

fragment float4 fs_ai_residual_blend(QuadOut in [[stage_in]],
                                     texture2d<float> tex0 [[texture(0)]],
                                     texture2d<float> tex1 [[texture(1)]],
                                     texture2d<float> tex2 [[texture(2)]],
                                     constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float4 base = tex0.sample(kLinearClamp, muv);
    float2 roiUv = (muv - uni.u[0].xy) / max(uni.u[0].zw, float2(0.001f));
    if (roiUv.x <= 0.0f || roiUv.x >= 1.0f || roiUv.y <= 0.0f || roiUv.y >= 1.0f || uni.u[1].x <= 0.001f) {
        return base;
    }
    float edge = smoothstep(0.0f, 0.06f, roiUv.x) * (1.0f - smoothstep(0.94f, 1.0f, roiUv.x)) *
                 smoothstep(0.0f, 0.06f, roiUv.y) * (1.0f - smoothstep(0.94f, 1.0f, roiUv.y));
    float4 res = tex1.sample(kLinearClamp, clamp(roiUv, 0.0f, 1.0f));
    float4 sem = tex2.sample(kLinearClamp, muv);
    float semMask = mix(1.0f, sem.r * (1.0f - sem.g) * clamp(sem.a * 1.04f - 0.02f, 0.0f, 1.0f), uni.u[1].y);
    float3 delta = (res.rgb - float3(0.5f)) * 0.50f;
    float3 outRgb = clamp(base.rgb + delta * (res.a * edge * semMask * uni.u[1].x), 0.0f, 1.0f);
    return float4(outRgb, base.a);
}

fragment float4 fs_head_depth_shell(Ar3dOut in [[stage_in]]) {
    float d = clamp(in.depth, 0.0f, 1.0f);
    return float4(d, d, d, 1.0f);
}

fragment float4 fs_ar3d_mesh(Ar3dOut in [[stage_in]],
                             texture2d<float> tex0 [[texture(0)]],
                             texture2d<float> tex1 [[texture(1)]],
                             constant Uniforms& uni [[buffer(1)]]) {
    float4 s = tex0.sample(kLinearClamp, in.uv);
    float a = s.a * uni.u[0].x;
    if (a <= 0.002f) discard_fragment();
    if (uni.u[0].y > 0.5f) {
        float headD = tex1.sample(kLinearClamp, toMtlUv(clamp(in.screenUv, 0.0f, 1.0f))).r;
        float vis = smoothstep(headD - 0.030f, headD - 0.004f, in.depth);
        a *= vis;
        if (a <= 0.002f) discard_fragment();
    }
    return float4(s.rgb, clamp(a, 0.0f, 1.0f));
}

fragment float4 fs_hair_dye(QuadOut in [[stage_in]],
                            texture2d<float> tex0 [[texture(0)]],
                            texture2d<float> tex1 [[texture(1)]],
                            texture2d<float> tex2 [[texture(2)]],
                            constant Uniforms& uni [[buffer(1)]]) {
    float2 uv = in.uv;
    float4 orig = tex0.sample(kLinearClamp, toMtlUv(uv));
    float2 muv = float2(uni.u[0].x * uv.x + uni.u[0].y * uv.y + uni.u[0].z,
                        uni.u[1].x * uv.x + uni.u[1].y * uv.y + uni.u[1].z);
    float inBounds = step(0.0f, muv.x) * step(muv.x, 1.0f) * step(0.0f, muv.y) * step(muv.y, 1.0f);
    float rawHair = tex1.sample(kLinearClamp, toMtlUv(clamp(muv, 0.0f, 1.0f))).r * inBounds;
    float refinedHair = rawHair;
    if (uni.u[5].z > 0.0001f && uni.u[5].w > 0.0001f) {
        float2 duX = float2(uni.u[5].z, 0.0f);
        float2 duY = float2(0.0f, uni.u[5].w);
        float2 dmX = float2(uni.u[0].x, uni.u[1].x) * uni.u[5].z;
        float2 dmY = float2(uni.u[0].y, uni.u[1].y) * uni.u[5].w;
        float2 mLuv = muv - dmX;
        float2 mRuv = muv + dmX;
        float2 mUuv = muv + dmY;
        float2 mDuv = muv - dmY;
        float mL = tex1.sample(kLinearClamp, toMtlUv(clamp(mLuv, 0.0f, 1.0f))).r *
                   step(0.0f, mLuv.x) * step(mLuv.x, 1.0f) * step(0.0f, mLuv.y) * step(mLuv.y, 1.0f);
        float mR = tex1.sample(kLinearClamp, toMtlUv(clamp(mRuv, 0.0f, 1.0f))).r *
                   step(0.0f, mRuv.x) * step(mRuv.x, 1.0f) * step(0.0f, mRuv.y) * step(mRuv.y, 1.0f);
        float mU = tex1.sample(kLinearClamp, toMtlUv(clamp(mUuv, 0.0f, 1.0f))).r *
                   step(0.0f, mUuv.x) * step(mUuv.x, 1.0f) * step(0.0f, mUuv.y) * step(mUuv.y, 1.0f);
        float mD = tex1.sample(kLinearClamp, toMtlUv(clamp(mDuv, 0.0f, 1.0f))).r *
                   step(0.0f, mDuv.x) * step(mDuv.x, 1.0f) * step(0.0f, mDuv.y) * step(mDuv.y, 1.0f);
        float maxN = max(rawHair, max(max(mL, mR), max(mU, mD)));
        if (maxN <= 0.04f) {
            return orig;
        }
        float minN = min(rawHair, min(min(mL, mR), min(mU, mD)));
        if (minN < 0.85f) {
            float3 cL = tex0.sample(kLinearClamp, toMtlUv(clamp(uv - duX, 0.0f, 1.0f))).rgb;
            float3 cR = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + duX, 0.0f, 1.0f))).rgb;
            float3 cU = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + duY, 0.0f, 1.0f))).rgb;
            float3 cD = tex0.sample(kLinearClamp, toMtlUv(clamp(uv - duY, 0.0f, 1.0f))).rgb;
            float2 mULuv = muv - dmX + dmY;
            float2 mURuv = muv + dmX + dmY;
            float2 mDLuv = muv - dmX - dmY;
            float2 mDRuv = muv + dmX - dmY;
            float mUL = tex1.sample(kLinearClamp, toMtlUv(clamp(mULuv, 0.0f, 1.0f))).r *
                        step(0.0f, mULuv.x) * step(mULuv.x, 1.0f) * step(0.0f, mULuv.y) * step(mULuv.y, 1.0f);
            float mUR = tex1.sample(kLinearClamp, toMtlUv(clamp(mURuv, 0.0f, 1.0f))).r *
                        step(0.0f, mURuv.x) * step(mURuv.x, 1.0f) * step(0.0f, mURuv.y) * step(mURuv.y, 1.0f);
            float mDL = tex1.sample(kLinearClamp, toMtlUv(clamp(mDLuv, 0.0f, 1.0f))).r *
                        step(0.0f, mDLuv.x) * step(mDLuv.x, 1.0f) * step(0.0f, mDLuv.y) * step(mDLuv.y, 1.0f);
            float mDR = tex1.sample(kLinearClamp, toMtlUv(clamp(mDRuv, 0.0f, 1.0f))).r *
                        step(0.0f, mDRuv.x) * step(mDRuv.x, 1.0f) * step(0.0f, mDRuv.y) * step(mDRuv.y, 1.0f);
            float3 cUL = tex0.sample(kLinearClamp, toMtlUv(clamp(uv - duX + duY, 0.0f, 1.0f))).rgb;
            float3 cUR = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + duX + duY, 0.0f, 1.0f))).rgb;
            float3 cDL = tex0.sample(kLinearClamp, toMtlUv(clamp(uv - duX - duY, 0.0f, 1.0f))).rgb;
            float3 cDR = tex0.sample(kLinearClamp, toMtlUv(clamp(uv + duX - duY, 0.0f, 1.0f))).rgb;
            float3 fgSum = float3(0.0f); float fgW = 0.0f;
            float3 bgSum = float3(0.0f); float bgW = 0.0f;
            float wF; float wB;
            wF = smoothstep(0.62f, 0.90f, mL); wB = smoothstep(0.62f, 0.90f, 1.0f - mL); fgSum += cL * wF; fgW += wF; bgSum += cL * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mR); wB = smoothstep(0.62f, 0.90f, 1.0f - mR); fgSum += cR * wF; fgW += wF; bgSum += cR * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mU); wB = smoothstep(0.62f, 0.90f, 1.0f - mU); fgSum += cU * wF; fgW += wF; bgSum += cU * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mD); wB = smoothstep(0.62f, 0.90f, 1.0f - mD); fgSum += cD * wF; fgW += wF; bgSum += cD * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mUL) * 0.75f; wB = smoothstep(0.62f, 0.90f, 1.0f - mUL) * 0.75f; fgSum += cUL * wF; fgW += wF; bgSum += cUL * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mUR) * 0.75f; wB = smoothstep(0.62f, 0.90f, 1.0f - mUR) * 0.75f; fgSum += cUR * wF; fgW += wF; bgSum += cUR * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mDL) * 0.75f; wB = smoothstep(0.62f, 0.90f, 1.0f - mDL) * 0.75f; fgSum += cDL * wF; fgW += wF; bgSum += cDL * wB; bgW += wB;
            wF = smoothstep(0.62f, 0.90f, mDR) * 0.75f; wB = smoothstep(0.62f, 0.90f, 1.0f - mDR) * 0.75f; fgSum += cDR * wF; fgW += wF; bgSum += cDR * wB; bgW += wB;
            if (fgW > 0.20f && bgW > 0.20f) {
                float3 F = fgSum / fgW;
                float3 B = bgSum / bgW;
                float3 D = F - B;
                float dLen2 = dot(D, D);
                float contrast = smoothstep(0.010f, 0.060f, dLen2);
                float proj = clamp(dot(orig.rgb - B, D) / max(dLen2, 0.0001f), 0.0f, 1.0f);
                float3 err = orig.rgb - (B + D * proj);
                float onLine = exp(-dot(err, err) * 18.0f);
                float boundaryConf = smoothstep(0.20f, 1.00f, fgW) * smoothstep(0.20f, 1.00f, bgW) * contrast * onLine;
                refinedHair = mix(rawHair, proj, boundaryConf * 0.90f);
            } else if (fgW > 1.50f && bgW < 0.08f) {
                float3 F = fgSum / fgW;
                float3 df = orig.rgb - F;
                float holeFill = smoothstep(1.50f, 3.00f, fgW) * (1.0f - smoothstep(0.02f, 0.08f, bgW)) * exp(-dot(df, df) * 55.0f);
                refinedHair = max(refinedHair, holeFill * 0.88f);
            }
        }
    }
    float hairMask = smoothstep(0.16f, 0.58f, refinedHair);
    if (uni.u[2].w > 0.5f) {
        float4 sem = tex2.sample(kLinearClamp, toMtlUv(uv));
        float eyeBrowLip = smoothstep(0.22f, 0.62f, sem.g);
        float weakHairFace = sem.r * (1.0f - smoothstep(0.45f, 0.78f, refinedHair));
        hairMask *= (1.0f - eyeBrowLip) * (1.0f - smoothstep(0.35f, 0.78f, weakHairFace));
    }
    if (hairMask <= 0.002f) {
        return orig;
    }
    float3 color = orig.rgb;
    if (uni.u[0].w > 0.001f) {
        float y = luma709(color);
        float strandLift = smoothstep(0.008f, 0.08f, y);
        float dyeY = max(luma709(uni.u[2].rgb), 0.08f);
        float bleachNeed = smoothstep(0.22f, 0.68f, dyeY) * smoothstep(0.006f, 0.06f, y) * (1.0f - smoothstep(0.20f, 0.52f, y));
        float strandDetail = 0.0f;
        if (uni.u[5].x > 0.0001f) {
            float2 stepLat = uni.u[4].xy * uni.u[5].xy * 1.5f;
            float avgLat = 0.5f * (
                luma709(tex0.sample(kLinearClamp, toMtlUv(clamp(uv + stepLat, 0.0f, 1.0f))).rgb) +
                luma709(tex0.sample(kLinearClamp, toMtlUv(clamp(uv - stepLat, 0.0f, 1.0f))).rgb)
            );
            strandDetail = clamp(y - avgLat, -0.06f, 0.06f);
        }
        float liftedY = clamp(
            mix(y, clamp(y * (0.65f + dyeY * 1.35f) + dyeY * 0.36f * strandLift + bleachNeed * dyeY * 0.34f, 0.0f, 0.95f), 0.82f) +
            strandDetail * 1.20f,
            0.0f, 0.96f);
        float3 tinted = fitGamut(clamp(uni.u[2].rgb * (liftedY / dyeY), 0.0f, 1.28f), liftedY);
        color = mix(color, clamp(tinted, 0.0f, 1.0f), clamp(hairMask * uni.u[0].w * (0.62f + 0.38f * strandLift), 0.0f, 0.94f));
    }
    if (uni.u[1].w > 0.001f) {
        float2 axisU = uni.u[4].xy;
        float2 axisV = float2(-axisU.y, axisU.x);
        float2 d = float2(uv.x - uni.u[3].x, (uv.y - uni.u[3].y) / max(uni.u[4].z, 0.001f));
        float su = dot(d, axisU) / max(uni.u[3].z, 0.04f);
        float sv = dot(d, axisV) / max(uni.u[3].w, 0.04f);
        float latKeep = 1.0f - smoothstep(0.65f, 1.35f, abs(su));
        float arcR = (sv + 0.18f * su * su) * 4.2f;
        float arcTrt = (sv + 0.18f * su * su - 0.12f) * 6.5f;
        float ringBand = (exp(-(arcR * arcR)) + 0.32f * exp(-(arcTrt * arcTrt))) * latKeep;
        float yawPeak = clamp(-uni.u[4].w * 0.45f, -0.35f, 0.35f);
        float du = su - yawPeak;
        float viewLobe = 0.65f + 0.35f * exp(-(du * du) * 2.5f);
        float strandCatch = smoothstep(0.04f, 0.32f, luma709(color)) * (0.55f + 0.45f * smoothstep(0.10f, 0.45f, orig.r));
        float sheen = clamp(ringBand * viewLobe * strandCatch * hairMask * uni.u[1].w * 0.50f, 0.0f, 0.46f);
        float3 sheenCol = mix(float3(1.0f, 0.99f, 0.97f), clamp(uni.u[2].rgb * 1.35f + float3(0.25f), 0.0f, 1.0f), clamp(uni.u[0].w * 0.45f, 0.0f, 0.45f));
        color = clamp(color + (sheenCol - color) * sheen, 0.0f, 1.0f);
    }
    return float4(color, orig.a);
}

inline float2 toCbCrMtl(float3 c) {
    return float2(0.5f + dot(c, float3(-0.168736f, -0.331264f, 0.5f)),
                  0.5f + dot(c, float3(0.5f, -0.418688f, -0.081312f)));
}

fragment float4 fs_chroma_key(QuadOut in [[stage_in]],
                              texture2d<float> tex0 [[texture(0)]],
                              texture2d<float> tex1 [[texture(1)]],
                              constant Uniforms& uni [[buffer(1)]]) {
    float2 muv = toMtlUv(in.uv);
    float4 color = tex0.sample(kLinearClamp, muv);
    float2 bgUv = clamp(float2(in.uv.x * uni.u[1].x + uni.u[1].z, (1.0f - in.uv.y) * uni.u[1].y + uni.u[1].w), 0.0f, 1.0f);
    float3 vbg = tex1.sample(kLinearClamp, bgUv).rgb;
    float2 cc = toCbCrMtl(color.rgb);
    float2 kc = toCbCrMtl(uni.u[2].rgb);
    float dist = length(cc - kc);
    float sim = clamp(uni.u[0].y, 0.05f, 0.95f) * 0.55f;
    float sm = max(uni.u[0].z * 0.45f, 0.008f);
    float rawKeyed = 1.0f - smoothstep(sim, sim + sm, dist);
    float dom = (uni.u[2].w < 0.5f)
        ? (color.g - max(color.r, color.b))
        : (color.b - max(color.r, color.g));
    float domGate = smoothstep(0.015f, 0.075f, dom);
    float faceShield = 0.0f;
    if (uni.u[4].w > 0.001f) {
        float2 df = float2(in.uv.x - uni.u[3].x, (in.uv.y - uni.u[3].y) / max(uni.u[4].z, 0.0001f));
        float af = clamp(dot(df, uni.u[4].xy) / max(uni.u[3].z, 0.0001f), -4.0f, 4.0f);
        float bf = clamp(dot(df, float2(-uni.u[4].y, uni.u[4].x)) / max(uni.u[3].w, 0.0001f), -4.0f, 4.0f);
        faceShield = (1.0f - smoothstep(0.86f, 1.12f, sqrt(af * af + bf * bf))) * clamp(uni.u[4].w, 0.0f, 1.0f);
    }
    if (uni.u[6].z > 0.001f) {
        float2 df2 = float2(in.uv.x - uni.u[5].x, (in.uv.y - uni.u[5].y) / max(uni.u[4].z, 0.0001f));
        float af2 = clamp(dot(df2, uni.u[6].xy) / max(uni.u[5].z, 0.0001f), -4.0f, 4.0f);
        float bf2 = clamp(dot(df2, float2(-uni.u[6].y, uni.u[6].x)) / max(uni.u[5].w, 0.0001f), -4.0f, 4.0f);
        float faceShield2 = (1.0f - smoothstep(0.86f, 1.12f, sqrt(af2 * af2 + bf2 * bf2))) * clamp(uni.u[6].z, 0.0f, 1.0f);
        faceShield = max(faceShield, faceShield2);
    }
    float keep = clamp(max(1.0f - rawKeyed * domGate, faceShield), 0.0f, 1.0f);

    float baseY = luma709(color.rgb);
    float3 fg = color.rgb;
    if (uni.u[2].w < 0.5f) {
        float refMax = mix(0.5f * (fg.r + fg.b), max(fg.r, fg.b), 0.35f);
        float spill = max(fg.g - refMax, 0.0f) * clamp(uni.u[0].w, 0.0f, 1.0f);
        fg.g -= spill;
    } else {
        float refMax = mix(0.5f * (fg.r + fg.g), max(fg.r, fg.g), 0.35f);
        float spill = max(fg.b - refMax, 0.0f) * clamp(uni.u[0].w, 0.0f, 1.0f);
        fg.b -= spill;
    }
    fg = clamp(fg + float3((baseY - luma709(fg)) * 0.65f), 0.0f, 1.0f);

    float2 wrapD = float2(0.022f, 0.022f);
    float3 vbgAmb = 0.20f * (
        vbg +
        tex1.sample(kLinearClamp, clamp(bgUv + float2( wrapD.x, 0.0f), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(-wrapD.x, 0.0f), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(0.0f,  wrapD.y), 0.0f, 1.0f)).rgb +
        tex1.sample(kLinearClamp, clamp(bgUv + float2(0.0f, -wrapD.y), 0.0f, 1.0f)).rgb
    );
    float edgeBand = smoothstep(0.04f, 0.45f, keep) * (1.0f - smoothstep(0.55f, 0.96f, keep));
    float3 fgWrapped = mix(fg, mix(max(fg, vbgAmb * 0.92f), vbgAmb, 0.20f), edgeBand * 0.24f);
    return float4(mix(color.rgb, mix(vbg, fgWrapped, keep), clamp(uni.u[0].x, 0.0f, 1.0f)), color.a);
}

inline float sdHeartMtl(float2 p) {
    float2 q = float2(abs(p.x) * 1.15f, p.y * 1.15f + 0.55f);
    if (q.y + q.x > 1.0f) {
        return length(q - float2(0.25f, 0.75f)) - 0.3536f;
    }
    float2 a = q - float2(0.0f, 1.0f);
    float h = clamp(0.5f * (q.x + q.y), 0.0f, 1.0f);
    float2 b = q - float2(h, h);
    float d = sqrt(min(dot(a, a), dot(b, b)));
    float s = (q.x - q.y < 0.0f) ? -1.0f : 1.0f;
    return d * s;
}

inline float sdStar5Mtl(float2 p) {
    float2 k1 = float2(0.809017f, -0.587785f);
    float2 k2 = float2(-0.809017f, -0.587785f);
    float2 q = float2(abs(p.x), p.y) * 1.28f;
    q -= 2.0f * max(dot(k1, q), 0.0f) * k1;
    q -= 2.0f * max(dot(k2, q), 0.0f) * k2;
    q.x = abs(q.x);
    q.y -= 1.0f;
    float2 ba = float2(0.270381f, -0.627852f);
    float h = clamp(dot(q, ba) / 0.467304f, 0.0f, 1.0f);
    float s = (q.y * ba.x - q.x * ba.y < 0.0f) ? -1.0f : 1.0f;
    return length(q - ba * h) * s * 0.78f;
}

fragment float4 fs_particle_burst(RetouchOut in [[stage_in]]) {
    float shape = floor(in.attr.w * 0.5f + 0.001f);
    float alpha = clamp(in.attr.w - shape * 2.0f, 0.0f, 1.0f);
    if (alpha <= 0.003f) discard_fragment();
    float2 p = in.src;
    float sd = 1.0f;
    if (shape < 0.5f) {
        sd = sdHeartMtl(p);
    } else if (shape < 1.5f) {
        sd = sdStar5Mtl(p);
    } else if (shape < 2.5f) {
        float2 a = abs(p);
        sd = (a.x * 1.25f + a.y * 0.95f - 0.72f) * 0.64f;
    } else {
        float2 a = sqrt(abs(p) + float2(0.004f));
        sd = (a.x + a.y - 0.94f) * 0.85f;
    }
    float bodyMask = 1.0f - smoothstep(-0.06f, 0.05f, sd);
    float halo = exp(-max(sd, 0.0f) * 6.5f) * 0.36f;
    float finalA = clamp((bodyMask + halo) * alpha, 0.0f, 1.0f);
    if (finalA <= 0.003f) discard_fragment();
    // v3.10.5 (#9): Monotonic smoothstep edges (edge0 < edge1) so Metal shader compiler never hits UB.
    float core = (1.0f - smoothstep(-0.32f, -0.02f, sd)) * 0.55f;
    float3 outRgb = clamp(mix(in.attr.rgb, float3(1.0f, 0.99f, 0.96f), core), 0.0f, 1.0f);
    return float4(outRgb, finalA);
}

fragment float4 fs_post_bloom_extract(QuadOut in [[stage_in]],
                                      texture2d<float> tex0 [[texture(0)]],
                                      constant Uniforms& uni [[buffer(1)]]) {
    float2 d = uni.u[0].zw * 0.75f;
    float3 c0 = tex0.sample(kLinearClamp, toMtlUv(in.uv)).rgb;
    float3 c1 = tex0.sample(kLinearClamp, toMtlUv(clamp(in.uv + float2(-d.x, -d.y), 0.0f, 1.0f))).rgb;
    float3 c2 = tex0.sample(kLinearClamp, toMtlUv(clamp(in.uv + float2( d.x, -d.y), 0.0f, 1.0f))).rgb;
    float3 c3 = tex0.sample(kLinearClamp, toMtlUv(clamp(in.uv + float2(-d.x,  d.y), 0.0f, 1.0f))).rgb;
    float3 c4 = tex0.sample(kLinearClamp, toMtlUv(clamp(in.uv + float2( d.x,  d.y), 0.0f, 1.0f))).rgb;
    float3 c = c0 * 0.36f + (c1 + c2 + c3 + c4) * 0.16f;
    float br = max(max(c.r, c.g), c.b);
    float thresh = max(uni.u[0].x, 0.05f);
    float knee = max(uni.u[0].y, 0.01f);
    float rq = clamp(br - thresh + knee, 0.0f, 2.0f * knee);
    rq = (rq * rq) / (4.0f * knee);
    float w = max(rq, br - thresh) / max(br, 0.0001f);
    return float4(clamp(c * w, 0.0f, 1.0f), 1.0f);
}

fragment float4 fs_post_atmosphere(QuadOut in [[stage_in]],
                                   texture2d<float> tex0 [[texture(0)]],
                                   texture2d<float> tex1 [[texture(1)]],
                                   texture2d<float> tex2 [[texture(2)]],
                                   constant Uniforms& uni [[buffer(1)]]) {
    float4 src = tex0.sample(kLinearClamp, toMtlUv(in.uv));
    float3 c = src.rgb;
    if (uni.u[0].w > 0.5f) {
        c = clamp(float3(dot(c, uni.u[1].xyz), dot(c, uni.u[2].xyz), dot(c, uni.u[3].xyz)), 0.0f, 1.0f);
    }
    if (uni.u[0].x > 0.0001f) {
        float3 bTight = tex1.sample(kLinearClamp, toMtlUv(in.uv)).rgb;
        float3 bWide  = tex2.sample(kLinearClamp, toMtlUv(in.uv)).rgb;
        float3 glow   = (bTight * 0.62f + bWide * 0.38f) * (uni.u[0].x * 0.72f);
        float3 bloomed = clamp(c + glow * (1.0f - c * 0.42f), 0.0f, 1.0f);
        c = max(c, bloomed);
    }
    if (uni.u[0].y > 0.0001f) {
        float2 grid = max(float2(uni.u[1].w, uni.u[2].w), float2(64.0f));
        float2 p = fmod(floor(in.uv * grid) + float2(uni.u[0].z * 37.0f, uni.u[0].z * 73.0f), 256.0f);
        float h = fract(sin(dot(p, float2(12.9898f, 78.233f))) * 43758.5453f);
        float s = clamp(uni.u[0].y, 0.0f, 0.50f);
        float y = luma601(c);
        float midW = smoothstep(0.05f, 0.22f, y) * (1.0f - smoothstep(0.78f, 0.96f, y));
        // v3.9.8 (tone-6): Zero-mean organic film grain preserves midtone exposure without grey washout.
        c = clamp(c + float3((h - 0.5f) * s * 0.24f * midW), 0.0f, 1.0f);
    }
    return float4(clamp(c, 0.0f, 1.0f), src.a);
}
)MSL";

}  // namespace livebeauty::rhi::metal
