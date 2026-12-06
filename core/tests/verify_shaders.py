#!/usr/bin/env python3
"""
Shader Parity & Pixel-Level Numerical Gate for live-beauty-sdk (runs as CTest on all platforms).
Parses actual production GLES (gles_shaders.cpp) and Metal (metal_shaders.h) shader source to assert:
1. skin-k1/tone-k1: exclM is NOT multiplied by ramping pres -> lip w <= 0.05 at pres=0.25!
2. tone-m1/tone-k3: rawPoly decouples face polygon from portraitPrior -> |w_face - w_neck| <= 0.05 & max dL <= 3/255!
3. tone-c1 + skin-m2: headHalo smoothstep(1.02, 1.56) keeps cheek band >= 48px AND beige wall at pa=1.5 <= 2/255!
4. segmentation-k1/gpuperf-k1: kMatteRefineFrag & fs_matte_refine blend cMask -> outMask by uU1.w!
5. skin-k2: Prototype B lineScore + lineScore-masked kSpot numerical probes (circle spot r=2, blackhead, 1px line, pore)
   + explicit uU5.z / uEye1.z secondary prior guard in BOTH GLES and Metal!
"""
import math
import os
import re
import sys


def smoothstep(e0: float, e1: float, x: float) -> float:
    t = max(0.0, min(1.0, (x - e0) / (e1 - e0)))
    return t * t * (3.0 - 2.0 * t)


def clamp(x: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, x))


def luma(r: float, g: float, b: float) -> float:
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def skin_weight(r: float, g: float, b: float) -> float:
    cb = 0.5 + (-0.168736 * r - 0.331264 * g + 0.5 * b)
    cr = 0.5 + (0.5 * r - 0.418688 * g - 0.081312 * b)
    return (smoothstep(0.26, 0.34, cb) * (1.0 - smoothstep(0.48, 0.56, cb)) *
            smoothstep(0.50, 0.55, cr) * (1.0 - smoothstep(0.72, 0.80, cr)))


def extract_body(src: str, marker: str, end_marker: str) -> str:
    s = src.find(marker)
    assert s >= 0, f"missing marker {marker}"
    e = src.find(end_marker, s)
    assert e > s, f"missing end marker {end_marker}"
    return src[s:e]


def main() -> int:
    root = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    gles_path = os.path.join(root, "src/rhi/gles/gles_shaders.cpp")
    metal_path = os.path.join(root, "src/rhi/metal/metal_shaders.h")
    with open(gles_path, "r", encoding="utf-8") as f:
        gles = f.read()
    with open(metal_path, "r", encoding="utf-8") as f:
        metal = f.read()

    failures = []

    def check(cond: bool, msg: str):
        if cond:
            print(f"PASS  {msg}")
        else:
            print(f"FAIL  {msg}")
            failures.append(msg)

    g_comp = extract_body(gles, "kCompositeProFrag", "kTemporalDenoiseFrag")
    m_comp = extract_body(metal, "fs_composite_pro", "fs_temporal_denoise")
    g_matte = extract_body(gles, "kMatteRefineFrag", "kBlemishHealFrag")
    m_matte = extract_body(metal, "fs_matte_refine", "fs_blemish_heal")

    # 1. skin-k1 / tone-k1: exclM must NOT be multiplied by ramping `pres` in GLES & Metal!
    g_excl_unscaled = ("exclM = sem.g * polyActive" in g_comp) and ("vec3 poly = sem.rgb * pres" not in g_comp)
    m_excl_unscaled = ("exclM = sem.g * polyActive" in m_comp) and ("float3 poly = sem.rgb * pres" not in m_comp)
    check(g_excl_unscaled, "GLES kCompositePro keeps exclM unscaled by ramping pres (skin-k1/tone-k1)")
    check(m_excl_unscaled, "Metal fs_composite_pro keeps exclM unscaled by ramping pres (skin-k1/tone-k1)")

    # 2. tone-m1 / tone-k3: rawPoly decouples face polygon from portraitPrior in GLES & Metal!
    g_raw_poly = ("(1.0 - rawPoly) * bodyGate * portraitPrior" in g_comp)
    m_raw_poly = ("(1.0f - rawPoly) * bodyGate * portraitPrior" in m_comp)
    check(g_raw_poly, "GLES kCompositePro uses (1.0 - rawPoly) to prevent 2p-p^2 face/neck seam (tone-m1/k3)")
    check(m_raw_poly, "Metal fs_composite_pro uses (1.0f - rawPoly) to prevent 2p-p^2 face/neck seam (tone-m1/k3)")

    # Numerical check of skin/w on lip, face, neck at pres=0.25 (reacquire frame 1):
    # If shader still uses old formula, mark failure explicitly via parsed flags above AND numerical check.
    def eval_skin_w(sem_r: float, sem_g: float, pres: float, prior: float, uses_fix: bool):
        poly_act = smoothstep(0.0, 0.02, pres)
        if uses_fix:
            face_m = sem_r * pres
            raw_poly = sem_r * poly_act
            excl_m = sem_g * poly_act
        else:
            face_m = sem_r * pres
            raw_poly = face_m
            excl_m = sem_g * pres
        skin = clamp(face_m * 1.0 + (1.0 - raw_poly) * 1.0 * prior * (1.0 - 0.70 * excl_m), 0.0, 1.0)
        tone_keep = 1.0 - smoothstep(0.58, 0.88, excl_m)
        return skin, skin * tone_keep

    both_fixed = g_excl_unscaled and m_excl_unscaled and g_raw_poly and m_raw_poly
    _, w_lip_reacq = eval_skin_w(0.0, 1.0, 0.25, 0.25, both_fixed)
    _, w_face_reacq = eval_skin_w(1.0, 0.0, 0.50, 0.50, both_fixed)
    _, w_neck_reacq = eval_skin_w(0.0, 0.0, 0.50, 0.50, both_fixed)
    check(w_lip_reacq <= 0.05, f"Reacquire pres=0.25 lip weight w={w_lip_reacq:.3f} <= 0.05 (skin-k1/tone-k1)")
    check(abs(w_face_reacq - w_neck_reacq) <= 0.05,
          f"Reacquire pres=0.50 |w_face({w_face_reacq:.3f}) - w_neck({w_neck_reacq:.3f})| <= 0.05 (tone-m1/k3)")

    # 3. segmentation-k1 / gpuperf-k1: kMatteRefineFrag & fs_matte_refine blend cMask->outMask by uU1.w
    g_matte_blend = ("mix(cMask, outMask, clamp(uU1.w" in g_matte)
    m_matte_blend = ("mix(cMask, outMask, clamp(uni.u[1].w" in m_matte)
    check(g_matte_blend, "GLES kMatteRefineFrag blends raw cMask with refined outMask via uU1.w (segmentation-k1)")
    check(m_matte_blend, "Metal fs_matte_refine blends raw cMask with refined outMask via uni.u[1].w (segmentation-k1)")

    # 4. skin-m2 + tone-c1: Parse actual headHalo smoothstep bounds from GLES & Metal evalPortraitPrior
    m_g = re.search(r"headHalo\s*=\s*\(1\.0\s*-\s*smoothstep\(([0-9.]+),\s*([0-9.]+),\s*length", gles)
    m_m = re.search(r"headHalo\s*=\s*\(1\.0f\s*-\s*smoothstep\(([0-9.]+)f,\s*([0-9.]+)f,\s*length", metal)
    check(m_g is not None and m_m is not None, "Found headHalo smoothstep in both GLES & Metal")
    if m_g and m_m:
        g_lo, g_hi = float(m_g.group(1)), float(m_g.group(2))
        m_lo, m_hi = float(m_m.group(1)), float(m_m.group(2))
        check(abs(g_lo - m_lo) < 1e-4 and abs(g_hi - m_hi) < 1e-4,
              f"GLES ({g_lo}..{g_hi}) == Metal ({m_lo}..{m_hi}) headHalo parity")
        # Beige wall at pa=1.50 (with naturalStudio whiten=0.35 -> max wall lift ~16/255)
        wall_prior = 1.0 - smoothstep(g_lo, g_hi, 1.50)
        wall_lift_lv = wall_prior * 16.0
        # Cheek transition band width (5%-95% on rx=0.18*720=129.6px)
        band_px = (g_hi - g_lo) * 0.72 * 129.6
        check(wall_lift_lv <= 2.0, f"Beige wall at pa=1.50 lift={wall_lift_lv:.2f}/255 <= 2.0 (skin-m2)")
        check(band_px >= 48.0, f"Cheek hand-lift transition 5-95% width={band_px:.1f}px >= 48px (tone-c1)")

    # 5. skin-k2: Explicit secondary prior flag uU5.z / uEye1.z AND Prototype B lineScore + kSpot probes
    check("if (uU5.z > 0.5)" in g_comp and "if (uEye1.z > 0.5f)" in m_comp,
          "Explicit uU5.z / uEye1.z secondary prior gate present in GLES & Metal (skin-k2/m5)")
    check("pmaxMin / max(pmaxMean" in g_comp and "pmaxMin / max(pmaxMean" in m_comp,
          "Prototype B lineScore (pmaxMin/pmaxMean) present in GLES & Metal (skin-k2/m1)")
    check("(1.0 - lineScore)" in g_comp and "(1.0f - lineScore)" in m_comp,
          "lineScore-masked kSpot present in GLES & Metal (skin-k2/m4)")

    # Numerical Prototype B lineScore probes (r=2 45lv spot diagonal vs 1px 35lv diagonal line):
    def proto_b_line_score(patch_3x3):
        c = patch_3x3[1][1]
        # 4 pairs: H, V, diag1, diag2
        pairs = [
            (patch_3x3[1][2] - c, patch_3x3[1][0] - c),
            (patch_3x3[2][1] - c, patch_3x3[0][1] - c),
            (patch_3x3[2][2] - c, patch_3x3[0][0] - c),
            (patch_3x3[0][2] - c, patch_3x3[2][0] - c),
        ]
        lm = [0.5 * (a + b) for a, b in pairs]
        ln = [max(min(a, b), 0.0) for a, b in pairs]
        pmax_m, pmin_m = max(lm), min(lm)
        pmax_n = max(ln)
        return (smoothstep(0.45, 0.75, (pmax_m - pmin_m) / max(pmax_m, 0.004)) *
                smoothstep(0.35, 0.65, pmax_n / max(pmax_m, 0.004)))

    bg = 0.65
    # 1px 35lv diagonal dark hair (top-left to bottom-right)
    hair_patch = [
        [bg - 35/255, bg, bg],
        [bg, bg - 35/255, bg],
        [bg, bg, bg - 35/255],
    ]
    # r=2 45lv circular dark spot (real disk: distance <= 2.0 centered at (0,0), probed at diagonal (+1,+1))
    def disk_val(x, y):
        d = math.hypot(x, y)
        return bg - (45/255) * (1.0 - smoothstep(1.5, 2.3, d))

    spot_rim_patch = [
        [disk_val(1 + dx, 1 + dy) for dx in (-1, 0, 1)]
        for dy in (-1, 0, 1)
    ]
    # sigma=0.8 40lv Gaussian blackhead centered at (0,0), probed at center (0,0)
    def gauss_spot(x, y):
        return bg - (40/255) * math.exp(-0.5 * (x * x + y * y) / (0.8 * 0.8))

    blackhead_patch = [
        [gauss_spot(dx, dy) for dx in (-1, 0, 1)]
        for dy in (-1, 0, 1)
    ]
    ls_hair = proto_b_line_score(hair_patch)
    ls_spot_rim = proto_b_line_score(spot_rim_patch)
    ls_blackhead = proto_b_line_score(blackhead_patch)
    check(ls_hair >= 0.90, f"Prototype B 1px 35lv diagonal hair lineScore={ls_hair:.3f} >= 0.90 (skin-k2)")
    check(ls_spot_rim <= 0.15, f"Prototype B r=2 45lv spot diagonal rim lineScore={ls_spot_rim:.3f} <= 0.15 (skin-k2)")
    check(ls_blackhead <= 0.05, f"Prototype B sigma=0.8 40lv blackhead center lineScore={ls_blackhead:.3f} <= 0.05 (skin-k2)")

    # 6. v3.9.8 Wave 2 (Task 2.2): Dual-face per-face pre-weighted polygon mask sentinel (>= 7.5) in GLES & Metal
    g_dual_poly = ("uU0.w >= 7.5" in g_comp)
    m_dual_poly = ("uFrame.w >= 7.5f" in m_comp)
    check(g_dual_poly, "GLES kCompositePro handles dual-face pre-weighted polygon sentinel uU0.w >= 7.5 (v3.9.8 Task 2.2)")
    check(m_dual_poly, "Metal fs_composite_pro handles dual-face pre-weighted polygon sentinel uFrame.w >= 7.5f (v3.9.8 Task 2.2)")

    # 7. v3.9.8/v3.9.9: MetalDevice implements race-free GPU frame timing with zero-render reset & status guard
    metal_dev_h = open(os.path.join(root, "src/rhi/metal/metal_device.h"), "r", encoding="utf-8").read()
    metal_dev_mm = open(os.path.join(root, "src/rhi/metal/metal_device.mm"), "r", encoding="utf-8").read()
    check("beginFrameGpuTimer() override" in metal_dev_h and "lastGpuFrameTimeNs() const override" in metal_dev_h,
          "MetalDevice header declares GPU frame timer overrides (v3.9.8 Task 2.5)")
    check("GPUEndTime" in metal_dev_mm and "GPUStartTime > 0.0" in metal_dev_mm and
          "MTLCommandBufferStatusCompleted" in metal_dev_mm and "addCompletedHandler" not in metal_dev_mm,
          "MetalDevice records synchronous completed GPUStartTime/GPUEndTime without handler race (v3.9.9)")

    # 8. v3.9.8 Wave 3 (Tasks 3.1..3.4): GLES + Metal shader parity for algorithm & quality fixes
    g_blem = extract_body(gles, "kBlemishHealFrag", "kAiResidualBlendFrag")
    m_blem = extract_body(metal, "fs_blemish_heal", "fs_ai_residual_blend")
    g_ret = extract_body(gles, "kRetouchSkinFrag", "kRetouchEyeTeethFrag")
    m_ret = extract_body(metal, "fs_retouch_skin", "fs_retouch_eye_teeth")
    g_mkl = extract_body(gles, "kMakeupLayerFrag", "kMakeupLipFrag")
    m_mkl = extract_body(metal, "fs_makeup_layer", "fs_makeup_lip")
    g_lip = extract_body(gles, "kMakeupLipFrag", "kMakeupIrisFrag")
    m_lip = extract_body(metal, "fs_makeup_lip", "fs_makeup_iris")
    g_body = extract_body(gles, "kBodyWarpFrag", "kCompositeProFrag")
    m_body = extract_body(metal, "fs_body_warp", "diag4Sample")
    g_hair_a = extract_body(gles, "kHairAlphaFrag", "kBgHairMergeFrag")
    m_hair_a = extract_body(metal, "fs_hair_alpha", "fs_bg_hair_merge")
    g_post = extract_body(gles, "kPostAtmosphereFrag", "getShaderSources")
    m_post = extract_body(metal, "fs_post_atmosphere", ")MSL")

    check("10.5" in g_blem and "10.5f" in m_blem and "anisoGuard" in g_blem and "anisoGuard" in m_blem,
          "Dual-scale 10.5px blemish ring + anisotropic stubble guard in GLES & Metal (skin-6)")
    check("mix(0.85, 0.72, lowLightT)" in g_comp and "mix(0.85f, 0.72f, lowLightT)" in m_comp,
          "Softened lowLightT smoothing boost preserves dark-light hair/detail in GLES & Metal (skin-1/skin-2)")
    check("kSkinMaskBlurPersonFrag" in gles and "fs_skin_mask_blur_person" in metal,
          "6-class person-constrained skin mask blur shader present in GLES & Metal (skin-5/tone-v1)")
    check("uU3.w > 1.5" in g_hair_a and "uni.u[3].w > 1.5f" in m_hair_a,
          "blurOnlyHair high-confidence outside-face hair guard in GLES & Metal (skin-d2)")
    check("0.065" in g_ret and "0.065f" in m_ret,
          "Expanded vascular dark-circle Cb/Cr clamp (0.065) in GLES & Metal (makeup-10)")
    check("mix(0.32, 0.58" in g_mkl and "mix(0.32f, 0.58f" in m_mkl and "abs(uU2.w)" in g_mkl and "abs(uMode.w)" in m_mkl,
          "Dark-skin highlight ceiling & steep-yaw cheek attenuation in GLES & Metal (makeup-4/makeup-7)")
    check("relLipHue" in g_lip and "relLipHue" in m_lip and "uU5.x" in g_lip and "uni.u[5].x" in m_lip,
          "Luminance-normalized lip rim gate & pitch-linked lip gloss in GLES & Metal (makeup-3/makeup-14)")
    check("smoothstep(0.24, 0.58, y2)" in g_comp and "smoothstep(0.24f, 0.58f, y2)" in m_comp,
          "Deep-skin porcelain washout guard smoothstep(0.24, 0.58, y2) in GLES & Metal (tone-7)")
    check("(h - 0.5)" in g_comp and "(h - 0.5f)" in m_comp and "(h - 0.5)" in g_post and "(h - 0.5f)" in m_post,
          "Zero-mean organic film grain in kCompositePro & kPostAtmosphere (GLES & Metal, tone-6)")
    check("if (uU2.z > 1.0)" in g_comp and "if (uDetails.z > 1.0f)" in m_comp,
          "Saturation gamut protection fitGamut in GLES & Metal (tone-12)")
    check("0.26 * spatialGrad" in g_matte and "0.26f * spatialGrad" in m_matte and
          "abs(pMask - guidedMask)" in g_matte and "abs(pMask - guidedMask)" in m_matte,
          "Symmetric matte edge motion release in GLES & Metal (seg-9)")
    check("2.80 * width" in g_body and "2.80f * width" in m_body and "3.80 * width" in g_body and "3.80f * width" in m_body,
          "Widened C1 neck & leg lateral falloff in GLES & Metal (shape-10)")
    check("1.85 * width" in g_body and "1.85f * width" in m_body and "0.56 * width" in g_body and "0.56f * width" in m_body,
          "Widened shoulder envelope (1.85w) & bust radius (0.56w) in GLES & Metal (v3.10.9)")

    # 9. v3.9.9 Code Review shader fixes (GLES + Metal parity)
    g_skin_blur = extract_body(gles, "kSkinMaskBlurPersonFrag", "kGuidedDiffFrag")
    m_skin_blur = extract_body(metal, "fs_skin_mask_blur_person", "fs_guided_diff")
    check("smoothstep(0.55, 0.85, s.r)" in g_skin_blur and "smoothstep(0.55f, 0.85f, s.r)" in m_skin_blur and
          "smoothstep(0.15, 0.45, s.g)" in g_skin_blur and "smoothstep(0.15f, 0.45f, s.g)" in m_skin_blur and
          "smoothstep(0.38, 0.68, person)" in g_skin_blur and "smoothstep(0.38f, 0.68f, person)" in m_skin_blur,
          "kSkinMaskBlurPerson protects inner face/eyes/lips and aligns contour threshold [0.38..0.68] in GLES & Metal (v3.10.7)")
    check("uU7.z > 0.5" in g_hair_a and "uni.u[7].z > 0.5f" in m_hair_a,
          "kHairAlpha protects secondary face oval in dual-face mode in GLES & Metal (v3.9.9 Critical #5)")
    check("sem.r / max(portraitPrior" not in g_comp and "sem.r / max(portraitPrior" not in m_comp and
          "uU9.w" in g_comp and "uEyeMask1.w" in m_comp,
          "Dual-face rawPoly decodes exact per-face localPres instead of dividing by portraitPrior (v3.9.9 Important #1)")
    check("innerIsotropic" in g_blem and "innerIsotropic" in m_blem and
          "largeBody" in g_blem and "largeBody" in m_blem and
          "oD1" in g_blem and "oD1" in m_blem,
          "kBlemishHeal 10.5px ring enforces 8-tap aniso2 + innerIsotropic + largeBody guards (v3.9.9 Important #2)")

    # 10. v3.9.10 Deep Audit shader & RHI parity checks (#18, #44, #49)
    g_bg_mix = extract_body(gles, "kBgMixFrag", "kHairAlphaFrag")
    m_bg_mix = extract_body(metal, "fs_bg_mix", "fs_hair_alpha")
    g_chroma = extract_body(gles, "kChromaKeyFrag", "kParticleBurstFrag")
    m_chroma = extract_body(metal, "fs_chroma_key", "fs_particle_burst")
    g_hair_dye = extract_body(gles, "kHairDyeFrag", "kChromaKeyFrag")
    m_hair_dye = extract_body(metal, "fs_hair_dye", "toCbCrMtl")
    check("uU4.z > 0.001" in g_bg_mix and "uni.u[4].z > 0.001f" in m_bg_mix,
          "kBgMix protects secondary face oval in dual-face mode in GLES & Metal (v3.9.10 #44)")
    check("uU6.z > 0.001" in g_chroma and "uni.u[6].z > 0.001f" in m_chroma,
          "kChromaKey protects secondary face oval in dual-face mode in GLES & Metal (v3.9.10 #44)")
    check("uU4.xy * uU5.xy * 1.5" in g_hair_dye and "uni.u[4].xy * uni.u[5].xy * 1.5f" in m_hair_dye,
          "kHairDye lateral strand step scales X/Y by uU5.xy (1/w, 1/h) in GLES & Metal (v3.9.10 #49)")
    rb_idx_unwrap = metal_dev_mm.find("id<MTLTexture> mtlTex = unwrapMetalTexture(tex);")
    rb_idx_fn = metal_dev_mm.find("MetalDevice::readbackTextureRgba8")
    rb_idx_flush = metal_dev_mm.find("flush();", rb_idx_fn) if rb_idx_fn >= 0 else -1
    check(rb_idx_fn >= 0 and rb_idx_unwrap > rb_idx_fn and rb_idx_flush > rb_idx_unwrap and
          "MTLStorageModePrivate" in metal_dev_mm[rb_idx_fn:rb_idx_fn + 800],
          "MetalDevice::readbackTextureRgba8 unwraps before flush() and validates storageMode/bounds/format (v3.9.10 #18)")

    # 11. v3.10.7 Portrait-background brightness cohesion & contour halo elimination
    check("smoothstep(0.38, 0.68, personProb)" in g_hair_a and
          "smoothstep(0.38f, 0.68f, personProb)" in m_hair_a,
          "kHairAlpha aligns outside-face personProb threshold [0.38..0.68] in GLES & Metal (v3.10.7)")
    check("smoothstep(0.55, 0.85, rawPoly)" in g_comp and
          "smoothstep(0.55f, 0.85f, rawPoly)" in m_comp,
          "hairSkinGuard restricted to inner face (rawPoly 0.55..0.85) in GLES & Metal (v3.10.7)")
    check("pinkRatio" in g_comp and "hemoGate" in g_comp and
          "pinkRatio" in m_comp and "hemoGate" in m_comp,
          "Hemoglobin-aware bodyGate rejects warm/beige walls in GLES & Metal (v3.10.7)")
    check("0.16 * uU3.x" in g_comp and "0.16f * uTone.x" in m_comp and
          "0.82 * uU3.x" in g_comp and "0.82f * uTone.x" in m_comp and
          "* toneKeep" in g_comp and "* toneKeep" in m_comp,
          "Cohesive whiten scene-exposure lift (0.16 * toneKeep) & recalibrated skin lift (0.82) in GLES & Metal (v3.10.8)")

    # 12. v3.10.10 Fast-shake forehead dark shadow prevention guards (GLES + Metal parity)
    check("darkBleedGuard" in g_comp and "darkBleedGuard" in m_comp,
          "Guided dark-hair bleed guard (darkBleedGuard) in kCompositePro for GLES & Metal (v3.10.10)")
    check("uU1.y > 0.5" in g_skin_blur and "uni.u[1].y > 0.5f" in m_skin_blur and
          "uU2.x" in g_skin_blur and "uni.u[2].x" in m_skin_blur,
          "Head-motion affine compensation in kSkinMaskBlurPerson for GLES & Metal (v3.10.10)")

    # 13. v3.10.11 White-clothing dense shadow & speckle prevention (GLES + Metal parity)
    check("whiteClothGuard" in g_comp and "whiteClothGuard" in m_comp,
          "White-clothing guard (whiteClothGuard) present in GLES & Metal (v3.10.11)")
    check("hiNegKeep" in g_comp and "hiNegKeep" in m_comp and
          "whiteSharpKeep" in g_comp and "whiteSharpKeep" in m_comp,
          "Highlight & white-fabric sharpening undershoot roll-off (hiNegKeep/whiteSharpKeep) in GLES & Metal (v3.10.11)")
    check("oilFace" in g_comp and "oilFace" in m_comp,
          "Oil-control restricted inside faceM (oilFace) in GLES & Metal (v3.10.11)")

    def sim_v3107(rgb255, face_m, raw_poly, prior, non_hair, whiten):
        c = [v / 255.0 for v in rgb255]
        y_fine = max(luma(*c), 1e-4)
        gate = skin_weight(*c)
        chroma_gate = smoothstep(0.045, 0.10, c[0] - c[2])
        rel_rb = (c[0] - c[2]) / max(y_fine, 0.08)
        rel_rg = (c[0] - c[1]) / max(y_fine, 0.08)
        max_f = max(c)
        min_f = min(c)
        sat_f = (max_f - min_f) / max(max_f, 0.001)
        white_cloth_guard = 1.0 - smoothstep(0.68, 0.82, y_fine) * (1.0 - smoothstep(0.125, 0.175, sat_f))
        warm_poly = smoothstep(0.065, 0.165, rel_rb) * smoothstep(0.010, 0.065, rel_rg + 0.015)
        poly_gate = smoothstep(0.05, 0.14, y_fine) * (
            (1.0 - smoothstep(0.0, 0.25, gate)) * 0.90 * smoothstep(0.04, 0.22, raw_poly) * warm_poly +
            smoothstep(0.0, 0.25, gate)
        ) * ((1.0 - smoothstep(0.45, 0.75, raw_poly)) * white_cloth_guard + smoothstep(0.45, 0.75, raw_poly))
        norm_scale = clamp(0.68 / max(y_fine, 0.14), 1.0, 3.0)
        gate_norm = skin_weight(*(clamp(v * norm_scale, 0.0, 1.0) for v in c))
        pink_ratio = (c[0] - c[1]) / max(c[0] - c[2], 0.001)
        hemo_gate = max(smoothstep(0.51, 0.60, pink_ratio), smoothstep(0.15, 0.23, rel_rg))
        rg_gate = smoothstep(0.052, 0.092, rel_rg)
        body_chroma = smoothstep(0.090, 0.150, rel_rb) * rg_gate * hemo_gate
        body_gate = max(gate * chroma_gate * rg_gate * hemo_gate,
                        gate_norm * body_chroma * smoothstep(0.16, 0.25, y_fine)) * white_cloth_guard
        hair_skin_guard = face_m * smoothstep(0.55, 0.85, raw_poly) * smoothstep(0.22, 0.36, y_fine) * warm_poly
        eff_non_hair = max(non_hair, hair_skin_guard * smoothstep(0.05, 0.35, non_hair))
        skin = clamp(face_m * poly_gate + (1.0 - raw_poly) * body_gate * prior, 0.0, 1.0) * eff_non_hair

        col = list(c)
        if whiten > 0.001:
            y_sc = luma(*col)
            black_keep = smoothstep(0.06, 0.22, y_sc)
            hi_protect = 1.0 - 0.85 * smoothstep(0.68, 0.92, y_sc)
            g_sc = 0.16 * whiten * black_keep * hi_protect
            y_new_sc = y_sc * (1.0 + g_sc) / (1.0 + g_sc * y_sc)
            col = [v * y_new_sc / max(y_sc, 1e-4) for v in col]
        lift_a = 0.82 * whiten * skin
        if lift_a > 0.0:
            y0 = luma(*col)
            y1 = max(y0, 1e-4)
            sh_gate = smoothstep(0.04, 0.13, y0) * (0.80 + 0.20 * smoothstep(0.10, 0.30, y0))
            hi_roll = 1.0 - 0.55 * smoothstep(0.78, 0.96, y0)
            a = lift_a * sh_gate * hi_roll
            y2 = y0 * (1.0 + a) / (1.0 + a * y0)
            col = [v * y2 / y1 for v in col]
        return body_gate, (luma(*col) - luma(*c)) * 255.0

    white_clothes = [
        ("skin_bounce_white", (250, 232, 219)),
        ("noisy_warm_white",  (242, 224, 214)),
        ("warm_pink_white",   (237, 222, 209)),
    ]
    for c_name, c_rgb in white_clothes:
        wc_gate, wc_dy = sim_v3107(c_rgb, 0.0, 0.0, 1.0, 1.0, 0.50)
        wc_gate_far, wc_dy_far = sim_v3107(c_rgb, 0.0, 0.0, 0.0, 1.0, 0.50)
        check(wc_gate == 0.0 and abs(wc_dy - wc_dy_far) < 1e-5,
              f"White shirt {c_name} bodyGate={wc_gate:.3f} zero blotch (near={wc_dy:+.2f}, far={wc_dy_far:+.2f})")

    fair_neck_gate, dy_fair_neck = sim_v3107((232, 202, 186), 0.0, 0.0, 1.0, 1.0, 0.50)
    check(fair_neck_gate == 1.0 and dy_fair_neck >= 10.0,
          f"Bright fair neck preserved (bodyGate={fair_neck_gate:.3f}, dY={dy_fair_neck:+.2f})")

    indoor_walls = [
        ("warm_white_LED", (205, 192, 178)),
        ("cream_beige",    (185, 168, 150)),
        ("dim_beige",      (130, 116, 102)),
        ("warm_grey",      (140, 130, 118)),
        ("off_white",      (215, 206, 195)),
    ]
    for w_name, w_rgb in indoor_walls:
        bg_gate, dy_near = sim_v3107(w_rgb, 0.0, 0.0, 1.0, 1.0, 0.50)
        _, dy_far = sim_v3107(w_rgb, 0.0, 0.0, 0.0, 1.0, 0.50)
        check(bg_gate == 0.0 and abs(dy_near - dy_far) < 1e-5,
              f"Indoor wall {w_name} bodyGate={bg_gate:.3f} zero contour halo (near={dy_near:+.2f}, far={dy_far:+.2f})")

    _, dy_face60 = sim_v3107((175, 135, 112), 1.0, 1.0, 1.0, 1.0, 0.60)
    _, dy_lit = sim_v3107((135, 114, 106), 0.0, 0.0, 1.0, 1.0, 0.50)
    _, dy_hollow = sim_v3107((115, 102, 99), 0.0, 0.0, 1.0, 1.0, 0.50)
    _, dy_deep = sim_v3107((85, 72, 66), 0.0, 0.0, 1.0, 1.0, 0.50)
    _, dy_cool = sim_v3107((138, 126, 123), 0.0, 0.0, 1.0, 1.0, 0.50)
    check(dy_face60 >= 26.0 and dy_lit >= 22.0 and dy_hollow >= 20.0 and dy_deep >= 18.0 and dy_cool >= 11.0,
          f"Skin whitening preserved across face/neck/cool-fair ({dy_face60:.1f}, {dy_lit:.1f}, {dy_hollow:.1f}, {dy_deep:.1f}, {dy_cool:.1f})")

    _, dy_gray_w05 = sim_v3107((120, 120, 120), 0.0, 0.0, 0.0, 1.0, 0.50)
    _, dy_black_w05 = sim_v3107((28, 26, 27), 0.0, 0.0, 1.0, 1.0, 0.50)
    _, dy_bright_w05 = sim_v3107((220, 215, 210), 0.0, 0.0, 0.0, 1.0, 0.50)
    _, dy_gray_w00 = sim_v3107((120, 120, 120), 0.0, 0.0, 0.0, 1.0, 0.00)
    check(4.0 <= dy_gray_w05 <= 8.0 and dy_black_w05 <= 1.0 and dy_bright_w05 <= 3.0 and abs(dy_gray_w00) < 1e-5,
          f"Scene cohesion lift bounded (gray={dy_gray_w05:+.2f}, black={dy_black_w05:+.2f}, bright={dy_bright_w05:+.2f}, w0={dy_gray_w00:+.2f})")

    if failures:
        print(f"\nFAIL  {len(failures)} shader gate check(s) failed.")
        return 1
    print("\nPASS  all shader parity & pixel-level numerical checks passed!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
