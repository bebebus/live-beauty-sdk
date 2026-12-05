#include "livebeauty/math/ar_3d_accessory.h"

#include <algorithm>
#include <cmath>

namespace livebeauty::math {

namespace {

constexpr float kDepthCenter = 0.50f;
constexpr float kDepthScale = 0.032f;  // Maps canonical Z (~[-8, +8]) safely into [0.24, 0.76]

inline float normalizeDepth(float zCanonicalScaled) {
    return detail::clampf(kDepthCenter + zCanonicalScaled * kDepthScale, 0.02f, 0.98f);
}

inline Vec3 rotateLocalEuler(const Vec3& v, float yaw, float pitch, float roll) {
    const float cr = std::cos(roll), sr = std::sin(roll);
    const float cy = std::cos(yaw), sy = std::sin(yaw);
    const float cp = std::cos(pitch), sp = std::sin(pitch);

    // Rx(-pitch) (pitch > 0 tilts +Z upward toward +Y, matching FaceRelightSolver)
    const float x1 = v.x;
    const float y1 = cp * v.y + sp * v.z;
    const float z1 = -sp * v.y + cp * v.z;
    // Ry(yaw)
    const float x2 = cy * x1 + sy * z1;
    const float y2 = y1;
    const float z2 = -sy * x1 + cy * z1;
    // Rz(roll)
    return {cr * x2 - sr * y2, sr * x2 + cr * y2, z2};
}

struct ResolvedAr3dAnchor {
    float ax = 0.5f;
    float ay = 0.5f;
    float baseZ = 4.5f;
    float defaultWidth = 0.35f;
};

ResolvedAr3dAnchor resolveAr3dAnchor(
    Ar3dAnchor anchor,
    const float* landmarks478x2,
    const HeadPose3D& pose,
    float aspect,
    float fw,
    float mirrorSign) {
    constexpr float kCanonicalFw = 15.328f;
    const auto& xyz = FaceMeshTopology::kCanonicalXyz;
    const float cosRoll = std::cos(pose.rollRad);
    const float sinRoll = std::sin(pose.rollRad);
    auto lm = [&](int idx) -> std::pair<float, float> {
        return {landmarks478x2[idx * 2], landmarks478x2[idx * 2 + 1]};
    };
    auto canPt = [&](int idx) -> Vec3 {
        return {xyz[idx * 3 + 0] * mirrorSign, xyz[idx * 3 + 1], xyz[idx * 3 + 2]};
    };

    ResolvedAr3dAnchor out{};
    out.ax = pose.centerX;
    out.ay = pose.centerY;
    out.defaultWidth = 0.85f * fw;
    Vec3 anchorLocal{0.0f, 0.0f, 4.5f};

    switch (anchor) {
        case Ar3dAnchor::kHeadCrown: {
            const auto p10 = lm(10);
            const auto p152 = lm(152);
            out.ax = p10.first + (p10.first - p152.first) * 0.24f;
            out.ay = p10.second + (p10.second - p152.second) * 0.24f;
            const Vec3 c10 = canPt(10);
            const Vec3 c152 = canPt(152);
            anchorLocal = {
                c10.x + (c10.x - c152.x) * 0.24f,
                c10.y + (c10.y - c152.y) * 0.24f,
                c10.z + (c10.z - c152.z) * 0.24f + 0.07f,
            };
            out.defaultWidth = 1.25f * fw;
            break;
        }
        case Ar3dAnchor::kGlassesBridge: {
            const auto p168 = lm(168);
            out.ax = p168.first;
            out.ay = p168.second;
            const Vec3 c168 = canPt(168);
            anchorLocal = {c168.x, c168.y, c168.z + 0.96f};
            out.defaultWidth = 1.12f * fw;
            break;
        }
        case Ar3dAnchor::kLeftEar: {
            const auto p454 = lm(454);
            const auto p361 = lm(361);
            const float outX = mirrorSign * 0.06f * fw;
            const float downY = -0.14f * fw;
            out.ax = 0.5f * (p454.first + p361.first) + (outX * cosRoll - downY * sinRoll);
            out.ay = 0.5f * (p454.second + p361.second) + (outX * sinRoll + downY * cosRoll) * aspect;
            const Vec3 c454 = canPt(454);
            const Vec3 c361 = canPt(361);
            anchorLocal = {
                0.5f * (c454.x + c361.x) + mirrorSign * 0.06f * kCanonicalFw,
                0.5f * (c454.y + c361.y) - 0.14f * kCanonicalFw,
                0.5f * (c454.z + c361.z) + 0.144f,
            };
            out.defaultWidth = 0.34f * fw;
            break;
        }
        case Ar3dAnchor::kRightEar: {
            const auto p234 = lm(234);
            const auto p132 = lm(132);
            const float outX = -mirrorSign * 0.06f * fw;
            const float downY = -0.14f * fw;
            out.ax = 0.5f * (p234.first + p132.first) + (outX * cosRoll - downY * sinRoll);
            out.ay = 0.5f * (p234.second + p132.second) + (outX * sinRoll + downY * cosRoll) * aspect;
            const Vec3 c234 = canPt(234);
            const Vec3 c132 = canPt(132);
            anchorLocal = {
                0.5f * (c234.x + c132.x) - mirrorSign * 0.06f * kCanonicalFw,
                0.5f * (c234.y + c132.y) - 0.14f * kCanonicalFw,
                0.5f * (c234.z + c132.z) + 0.144f,
            };
            out.defaultWidth = 0.34f * fw;
            break;
        }
        case Ar3dAnchor::kNoseTip: {
            const auto p1 = lm(1);
            out.ax = p1.first;
            out.ay = p1.second;
            const Vec3 c1 = canPt(1);
            anchorLocal = {c1.x, c1.y, c1.z + 0.72f};
            out.defaultWidth = 0.36f * fw;
            break;
        }
        case Ar3dAnchor::kChin: {
            const auto p152 = lm(152);
            out.ax = p152.first;
            out.ay = p152.second - 0.08f * fw * aspect;
            const Vec3 c152 = canPt(152);
            anchorLocal = {c152.x, c152.y - 0.08f * kCanonicalFw, c152.z + 0.14f};
            out.defaultWidth = 0.80f * fw;
            break;
        }
    }
    // Rotate canonical anchor 3D position by head pose so depth tracks buildHeadDepthShell under yaw/pitch/roll
    out.baseZ = FaceRelightSolver::rotateVec(pose, anchorLocal).z;
    return out;
}

}  // namespace

void SpringPendulum::reset() {
    initialized_ = false;
    lastMs_ = kTimeInvalid;
    prevAnchorX_ = 0.0f;
    prevAnchorY_ = 0.0f;
    prevVelX_ = 0.0f;
    prevVelY_ = 0.0f;
    prevRoll_ = 0.0f;
    angle_ = 0.0f;
    angleVel_ = 0.0f;
    offsetX_ = 0.0f;
    offsetY_ = 0.0f;
}

void SpringPendulum::update(
    float anchorX, float anchorY, float headRollRad,
    float stiffness, float damping, int64_t nowMs) {
    // v3.9.15 (#16): Reject NaN/Inf inputs so pendulum state can never be permanently poisoned.
    if (!std::isfinite(stiffness) || !(stiffness > 1e-3f) ||
        !std::isfinite(anchorX) || !std::isfinite(anchorY) || !std::isfinite(headRollRad)) {
        angle_ = 0.0f;
        angleVel_ = 0.0f;
        offsetX_ = 0.0f;
        offsetY_ = 0.0f;
        initialized_ = false;
        lastMs_ = nowMs;
        return;
    }
    if (!initialized_ || lastMs_ == kTimeInvalid || nowMs < lastMs_ || (nowMs - lastMs_) > 250) {
        initialized_ = true;
        lastMs_ = nowMs;
        prevAnchorX_ = anchorX;
        prevAnchorY_ = anchorY;
        prevVelX_ = 0.0f;
        prevVelY_ = 0.0f;
        prevRoll_ = headRollRad;
        angle_ = 0.0f;
        angleVel_ = 0.0f;
        offsetX_ = 0.0f;
        offsetY_ = 0.0f;
        return;
    }
    // v3.9.13 (#57): Same-timestamp re-entry (e.g. dual preview/encode pass on the same frame)
    // must keep current pendulum state instead of clamping dt=1ms and injecting a -25.0 spike.
    if (nowMs == lastMs_) {
        return;
    }

    const float dt = detail::clampf(static_cast<float>(nowMs - lastMs_) * 0.001f, 0.001f, 0.05f);
    lastMs_ = nowMs;

    const float vx = (anchorX - prevAnchorX_) / dt;
    const float vy = (anchorY - prevAnchorY_) / dt;
    const float ax = detail::clampf((vx - prevVelX_) / dt, -25.0f, 25.0f);
    const float rollVel = detail::clampf((headRollRad - prevRoll_) / dt, -12.0f, 12.0f);

    prevAnchorX_ = anchorX;
    prevAnchorY_ = anchorY;
    prevVelX_ = vx;
    prevVelY_ = vy;
    prevRoll_ = headRollRad;

    // Damped harmonic oscillator: theta'' = -k * (theta - target) - c * theta' - drive
    const float k = detail::clampf(stiffness, 2.0f, 80.0f);
    const float c = detail::clampf(damping, 1.0f, 20.0f);
    const float drive = ax * 0.14f + rollVel * 0.22f;
    const float acc = -k * angle_ - c * angleVel_ - drive;
    angleVel_ = detail::clampf(angleVel_ + acc * dt, -10.0f, 10.0f);
    angle_ = detail::clampf(angle_ + angleVel_ * dt, -0.58f, 0.58f);

    // Subtle secondary translation lag coupled to pendulum swing
    offsetX_ = std::sin(angle_) * 0.018f;
    offsetY_ = (1.0f - std::cos(angle_)) * 0.008f;
}

void Ar3dSolver::getCurvedGlassesMesh(
    const Ar3dMeshVertex*& outVerts, int& outVertCount,
    const uint16_t*& outIndices, int& outIndexCount) {
    // 5x2 curved front frame (10 verts) + left 3D temple (4 verts) + right 3D temple (4 verts) = 18 verts, 36 indices
    static const Ar3dMeshVertex kVerts[18] = {
        // Row 0 (bottom, v=1.0) & Row 1 (top, v=0.0) across curved front bridge
        {-1.00f, -1.00f, -0.16f, 0.00f, 1.00f}, {-1.00f,  1.00f, -0.16f, 0.00f, 0.00f},
        {-0.50f, -1.00f, -0.04f, 0.25f, 1.00f}, {-0.50f,  1.00f, -0.04f, 0.25f, 0.00f},
        { 0.00f, -1.00f,  0.02f, 0.50f, 1.00f}, { 0.00f,  1.00f,  0.02f, 0.50f, 0.00f},
        { 0.50f, -1.00f, -0.04f, 0.75f, 1.00f}, { 0.50f,  1.00f, -0.04f, 0.75f, 0.00f},
        { 1.00f, -1.00f, -0.16f, 1.00f, 1.00f}, { 1.00f,  1.00f, -0.16f, 1.00f, 0.00f},
        // Left side temple receding to ear (-Z)
        {-0.96f,  0.18f, -0.16f, 0.03f, 0.42f}, {-0.96f,  0.46f, -0.16f, 0.03f, 0.28f},
        {-0.92f, -0.05f, -1.30f, 0.08f, 0.42f}, {-0.92f,  0.22f, -1.30f, 0.08f, 0.28f},
        // Right side temple receding to ear (-Z)
        { 0.96f,  0.18f, -0.16f, 0.97f, 0.42f}, { 0.96f,  0.46f, -0.16f, 0.97f, 0.28f},
        { 0.92f, -0.05f, -1.30f, 0.92f, 0.42f}, { 0.92f,  0.22f, -1.30f, 0.92f, 0.28f},
    };
    // Painter's back-to-front order: draw receding -Z side temples (10..17) BEFORE front frame (0..9)
    static const uint16_t kIndices[36] = {
        10, 12, 11,  11, 12, 13,
        14, 16, 15,  15, 16, 17,
        0, 2, 1,  1, 2, 3,
        2, 4, 3,  3, 4, 5,
        4, 6, 5,  5, 6, 7,
        6, 8, 7,  7, 8, 9,
    };
    outVerts = kVerts;
    outVertCount = 18;
    outIndices = kIndices;
    outIndexCount = 36;
}

void Ar3dSolver::getCurvedTiaraMesh(
    const Ar3dMeshVertex*& outVerts, int& outVertCount,
    const uint16_t*& outIndices, int& outIndexCount) {
    struct StaticTiara {
        Ar3dMeshVertex verts[18];
        uint16_t indices[48];
        StaticTiara() {
            constexpr int kCols = 9;
            constexpr float kMaxTheta = 0.85f;
            const float invSin = 1.0f / std::sin(kMaxTheta);
            for (int c = 0; c < kCols; ++c) {
                const float u = static_cast<float>(c) / static_cast<float>(kCols - 1);
                const float theta = (u * 2.0f - 1.0f) * kMaxTheta;
                const float x = std::sin(theta) * invSin;
                const float z = (std::cos(theta) - 1.0f) * 1.15f;
                verts[c * 2 + 0] = {x, -1.0f, z, u, 1.0f};
                verts[c * 2 + 1] = {x,  1.0f, z, u, 0.0f};
            }
            // Painter's back-to-front order from outer -Z cranium wings inward to front center
            constexpr int kColOrder[8] = {0, 7, 1, 6, 2, 5, 3, 4};
            int idx = 0;
            for (int k = 0; k < 8; ++k) {
                const int c = kColOrder[k];
                const uint16_t b0 = static_cast<uint16_t>(c * 2);
                const uint16_t t0 = static_cast<uint16_t>(b0 + 1);
                const uint16_t b1 = static_cast<uint16_t>(b0 + 2);
                const uint16_t t1 = static_cast<uint16_t>(b0 + 3);
                indices[idx++] = b0; indices[idx++] = b1; indices[idx++] = t0;
                indices[idx++] = t0; indices[idx++] = b1; indices[idx++] = t1;
            }
        }
    };
    static const StaticTiara kTiara;
    outVerts = kTiara.verts;
    outVertCount = 18;
    outIndices = kTiara.indices;
    outIndexCount = 48;
}

bool Ar3dSolver::validateCustomMesh(
    const Ar3dMeshVertex* verts, int vertCount,
    const uint16_t* indices, int indexCount,
    int maxVertices) {
    const int capVerts = std::min(maxVertices, kMaxMeshVertices);
    if (!verts || !indices || vertCount < 3 || vertCount > capVerts ||
        indexCount < 3 || indexCount > kMaxMeshIndices || (indexCount % 3) != 0) {
        return false;
    }
    for (int i = 0; i < vertCount; ++i) {
        if (!std::isfinite(verts[i].x) || !std::isfinite(verts[i].y) || !std::isfinite(verts[i].z) ||
            !std::isfinite(verts[i].u) || !std::isfinite(verts[i].v)) {
            return false;
        }
    }
    for (int i = 0; i < indexCount; ++i) {
        if (static_cast<int>(indices[i]) >= vertCount) {
            return false;
        }
    }
    return true;
}

void Ar3dSolver::buildHeadDepthShell(
    const float* landmarks478x2,
    const HeadPose3D& pose,
    float* outShell468x5,
    bool mirrored) {
    if (!landmarks478x2 || !outShell468x5) return;
    const auto& xyz = FaceMeshTopology::kCanonicalXyz;
    const float mirrorSign = mirrored ? -1.0f : 1.0f;
    for (int i = 0; i < FaceMeshTopology::kFaceVertexCount; ++i) {
        const Vec3 pLocal{xyz[i * 3 + 0] * mirrorSign, xyz[i * 3 + 1], xyz[i * 3 + 2]};
        const Vec3 pWorld = pose.valid ? FaceRelightSolver::rotateVec(pose, pLocal) : pLocal;
        const float depth01 = normalizeDepth(pWorld.z);
        const int k = i * kFloatsPerVertex;
        outShell468x5[k + 0] = landmarks478x2[i * 2 + 0] * 2.0f - 1.0f;
        outShell468x5[k + 1] = landmarks478x2[i * 2 + 1] * 2.0f - 1.0f;
        outShell468x5[k + 2] = 0.0f;
        outShell468x5[k + 3] = 0.0f;
        outShell468x5[k + 4] = depth01;
    }
}

bool Ar3dSolver::buildAccessoryQuad(
    const Ar3dAccessoryConfig& cfg,
    const float* landmarks478x2,
    const HeadPose3D& pose,
    float aspect,
    const SpringPendulum* spring,
    float* outQuad20,
    float& outAnchorX,
    float& outAnchorY,
    bool mirrored) {
    if (!cfg.enabled || cfg.texture == rhi::kInvalidTexture ||
        !std::isfinite(cfg.opacity) || !(cfg.opacity > 1e-4f) ||
        !landmarks478x2 || !pose.valid || !outQuad20 ||
        !std::isfinite(aspect) || !(aspect > 0.0f)) {
        return false;
    }

    const float fw = std::max(pose.scale, 0.02f);
    // Canonical face width in kCanonicalXyz is ~15.328 units (lm[454].x - lm[234].x)
    constexpr float kCanonicalFw = 15.328f;
    const float pxPerCanonical = fw / kCanonicalFw;
    const float mirrorSign = mirrored ? -1.0f : 1.0f;

    const ResolvedAr3dAnchor resolved = resolveAr3dAnchor(
        cfg.anchor, landmarks478x2, pose, aspect, fw, mirrorSign);
    const float ax = resolved.ax;
    const float ay = resolved.ay;
    const float baseZ = resolved.baseZ;
    const float defaultWidth = resolved.defaultWidth;

    outAnchorX = ax;
    outAnchorY = ay;

    // Apply local user 3D offset rotated into camera space
    const float offX = std::isfinite(cfg.offsetX) ? cfg.offsetX : 0.0f;
    const float offY = std::isfinite(cfg.offsetY) ? cfg.offsetY : 0.0f;
    const float offZ = std::isfinite(cfg.offsetZ) ? cfg.offsetZ : 0.0f;
    const Vec3 offCanonical{
        offX * kCanonicalFw,
        offY * kCanonicalFw,
        offZ * kCanonicalFw,
    };
    const Vec3 offWorld = FaceRelightSolver::rotateVec(pose, offCanonical);
    const float swayDx = spring ? spring->swayOffsetX() : 0.0f;
    const float swayDy = spring ? spring->swayOffsetY() : 0.0f;
    const float swayAngle = spring ? spring->swayAngleRad() : 0.0f;

    const float cxIso = ax + offWorld.x * pxPerCanonical + swayDx;
    const float cyIso = ay / aspect + offWorld.y * pxPerCanonical + swayDy;
    const float czWorld = baseZ + offWorld.z;

    const float halfW = 0.5f * defaultWidth * detail::clampf(cfg.scale, 0.1f, 3.0f);
    const float texAsp = (std::isfinite(cfg.textureAspect) && cfg.textureAspect > 0.05f) ? cfg.textureAspect : 1.0f;
    const float halfH = halfW / texAsp;

    // 4 local quad corners in canonical units, rotated by user Euler + spring sway + head pose 3D rotation
    const float halfWCan = halfW / std::max(pxPerCanonical, 1e-5f);
    const float halfHCan = halfH / std::max(pxPerCanonical, 1e-5f);
    const float corners[4][4] = {
        {-halfWCan, -halfHCan, 0.0f, 1.0f},
        { halfWCan, -halfHCan, 1.0f, 1.0f},
        {-halfWCan,  halfHCan, 0.0f, 0.0f},
        { halfWCan,  halfHCan, 1.0f, 0.0f},
    };
    const float yawOff = std::isfinite(cfg.yawOffsetRad) ? cfg.yawOffsetRad : 0.0f;
    const float pitchOff = std::isfinite(cfg.pitchOffsetRad) ? cfg.pitchOffsetRad : 0.0f;
    const float rollOff = std::isfinite(cfg.rollOffsetRad) ? cfg.rollOffsetRad : 0.0f;

    for (int i = 0; i < 4; ++i) {
        const Vec3 cLocal = rotateLocalEuler(
            {corners[i][0], corners[i][1], 0.0f},
            yawOff, pitchOff, rollOff + swayAngle);
        const Vec3 cWorld = FaceRelightSolver::rotateVec(pose, cLocal);
        const float vx = cxIso + cWorld.x * pxPerCanonical;
        const float vy = (cyIso + cWorld.y * pxPerCanonical) * aspect;
        const float vz = czWorld + cWorld.z;
        const int k = i * kFloatsPerVertex;
        outQuad20[k + 0] = vx * 2.0f - 1.0f;
        outQuad20[k + 1] = vy * 2.0f - 1.0f;
        outQuad20[k + 2] = corners[i][2];
        outQuad20[k + 3] = corners[i][3];
        outQuad20[k + 4] = normalizeDepth(vz);
    }
    return true;
}

bool Ar3dSolver::buildAccessoryMesh(
    const Ar3dAccessoryConfig& cfg,
    const float* landmarks478x2,
    const HeadPose3D& pose,
    float aspect,
    const SpringPendulum* spring,
    float* outVertices,
    int maxVertices,
    int& outVertCount,
    const uint16_t*& outIndices,
    int& outIndexCount,
    float& outAnchorX,
    float& outAnchorY,
    bool mirrored) {
    outVertCount = 0;
    outIndices = nullptr;
    outIndexCount = 0;
    if (!cfg.enabled || cfg.texture == rhi::kInvalidTexture ||
        !std::isfinite(cfg.opacity) || !(cfg.opacity > 1e-4f) ||
        !landmarks478x2 || !pose.valid || !outVertices || maxVertices < 4 ||
        !std::isfinite(aspect) || !(aspect > 0.0f)) {
        return false;
    }

    static const Ar3dMeshVertex kQuadVerts[4] = {
        {-1.0f, -1.0f, 0.0f, 0.0f, 1.0f},
        { 1.0f, -1.0f, 0.0f, 1.0f, 1.0f},
        {-1.0f,  1.0f, 0.0f, 0.0f, 0.0f},
        { 1.0f,  1.0f, 0.0f, 1.0f, 0.0f},
    };
    static const uint16_t kQuadIndices[6] = {0, 1, 2, 2, 1, 3};

    const Ar3dMeshVertex* srcVerts = kQuadVerts;
    int srcVertCount = 4;
    const uint16_t* srcIdx = kQuadIndices;
    int srcIdxCount = 6;

    const Ar3dMeshVertex* candVerts = !cfg.ownedVertices.empty() ? cfg.ownedVertices.data() : cfg.customVertices;
    const int candVertCount = !cfg.ownedVertices.empty() ? static_cast<int>(cfg.ownedVertices.size()) : cfg.customVertexCount;
    const uint16_t* candIdx = !cfg.ownedIndices.empty() ? cfg.ownedIndices.data() : cfg.customIndices;
    const int candIdxCount = !cfg.ownedIndices.empty() ? static_cast<int>(cfg.ownedIndices.size()) : cfg.customIndexCount;

    if (candVerts != nullptr || candIdx != nullptr || candVertCount > 0 || candIdxCount > 0) {
        if (!validateCustomMesh(candVerts, candVertCount, candIdx, candIdxCount, maxVertices)) {
            return false;
        }
        srcVerts = candVerts;
        srcVertCount = candVertCount;
        srcIdx = candIdx;
        srcIdxCount = candIdxCount;
    } else if (cfg.meshPreset == Ar3dMeshPreset::kCurvedGlasses) {
        getCurvedGlassesMesh(srcVerts, srcVertCount, srcIdx, srcIdxCount);
    } else if (cfg.meshPreset == Ar3dMeshPreset::kCurvedTiara) {
        getCurvedTiaraMesh(srcVerts, srcVertCount, srcIdx, srcIdxCount);
    }
    if (srcVertCount > maxVertices) return false;

    const float fw = std::max(pose.scale, 0.02f);
    constexpr float kCanonicalFw = 15.328f;
    const float pxPerCanonical = fw / kCanonicalFw;
    const float mirrorSign = mirrored ? -1.0f : 1.0f;

    const ResolvedAr3dAnchor resolved = resolveAr3dAnchor(
        cfg.anchor, landmarks478x2, pose, aspect, fw, mirrorSign);
    const float ax = resolved.ax;
    const float ay = resolved.ay;
    const float baseZ = resolved.baseZ;
    const float defaultWidth = resolved.defaultWidth;

    outAnchorX = ax;
    outAnchorY = ay;

    const float offX = std::isfinite(cfg.offsetX) ? cfg.offsetX : 0.0f;
    const float offY = std::isfinite(cfg.offsetY) ? cfg.offsetY : 0.0f;
    const float offZ = std::isfinite(cfg.offsetZ) ? cfg.offsetZ : 0.0f;
    const Vec3 offCanonical{
        offX * kCanonicalFw,
        offY * kCanonicalFw,
        offZ * kCanonicalFw,
    };
    const Vec3 offWorld = FaceRelightSolver::rotateVec(pose, offCanonical);
    const float swayDx = spring ? spring->swayOffsetX() : 0.0f;
    const float swayDy = spring ? spring->swayOffsetY() : 0.0f;
    const float swayAngle = spring ? spring->swayAngleRad() : 0.0f;

    const float cxIso = ax + offWorld.x * pxPerCanonical + swayDx;
    const float cyIso = ay / aspect + offWorld.y * pxPerCanonical + swayDy;
    const float czWorld = baseZ + offWorld.z;

    const float halfW = 0.5f * defaultWidth * detail::clampf(cfg.scale, 0.1f, 3.0f);
    const float texAsp = (std::isfinite(cfg.textureAspect) && cfg.textureAspect > 0.05f) ? cfg.textureAspect : 1.0f;
    const float halfH = halfW / texAsp;
    const float halfWCan = halfW / std::max(pxPerCanonical, 1e-5f);
    const float halfHCan = halfH / std::max(pxPerCanonical, 1e-5f);
    const float yawOff = std::isfinite(cfg.yawOffsetRad) ? cfg.yawOffsetRad : 0.0f;
    const float pitchOff = std::isfinite(cfg.pitchOffsetRad) ? cfg.pitchOffsetRad : 0.0f;
    const float rollOff = std::isfinite(cfg.rollOffsetRad) ? cfg.rollOffsetRad : 0.0f;

    for (int i = 0; i < srcVertCount; ++i) {
        const auto& sv = srcVerts[i];
        const Vec3 cLocal = rotateLocalEuler(
            {sv.x * halfWCan, sv.y * halfHCan, sv.z * halfWCan},
            yawOff, pitchOff, rollOff + swayAngle);
        const Vec3 cWorld = FaceRelightSolver::rotateVec(pose, cLocal);
        const float persp = 1.0f / std::max(1.0f - (cWorld.z * 0.012f), 0.72f);
        const float vx = cxIso + (cWorld.x * persp) * pxPerCanonical;
        const float vy = (cyIso + (cWorld.y * persp) * pxPerCanonical) * aspect;
        const float vz = czWorld + cWorld.z;
        const int k = i * kFloatsPerVertex;
        outVertices[k + 0] = vx * 2.0f - 1.0f;
        outVertices[k + 1] = vy * 2.0f - 1.0f;
        outVertices[k + 2] = sv.u;
        outVertices[k + 3] = sv.v;
        outVertices[k + 4] = normalizeDepth(vz);
    }

    outVertCount = srcVertCount;
    outIndices = srcIdx;
    outIndexCount = srcIdxCount;
    return true;
}

}  // namespace livebeauty::math
