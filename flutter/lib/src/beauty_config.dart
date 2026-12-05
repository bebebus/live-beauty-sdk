import 'package:flutter/foundation.dart';

/// Built-in 1D/matrix color grading styles supported on both Android and iOS.
enum LiveBeautyColorFilter {
  none('none'),
  warm('warm'),
  cool('cool'),
  monochrome('monochrome'),
  sepia('sepia'),
  rose('rose');

  const LiveBeautyColorFilter(this.wireValue);

  final String wireValue;

  static LiveBeautyColorFilter fromWire(String value) {
    for (final LiveBeautyColorFilter candidate in values) {
      if (candidate.wireValue == value) {
        return candidate;
      }
    }
    throw ArgumentError.value(value, 'filter', 'Unsupported color filter.');
  }
}

/// Immutable cross-platform snapshot of all 87 Live Beauty parameters.
///
/// Matches Android `io.bebebus.livebeauty.VideoEffectsConfig` and iOS
/// `FLTVideoEffects` / `FLTLiveBeautyMetalEngine` dictionary keys 1-to-1.
@immutable
class LiveBeautyConfig {
  const LiveBeautyConfig({
    this.enabled = true,
    this.smoothing = 0.0,
    this.brightness = 0.0,
    this.filter = LiveBeautyColorFilter.none,
    this.skinOnly = false,
    this.sharpness = 0.0,
    this.saturation = 1.0,
    this.filterIntensity = 1.0,
    this.compareOriginal = false,
    this.faceSlim = 0.0,
    this.eyeEnlarge = 0.0,
    this.whiten = 0.0,
    this.rosy = 0.0,
    this.waistSlim = 0.0,
    this.bustEnhance = 0.0,
    this.legLengthen = 0.0,
    this.shoulderSlim = 0.0,
    this.neckLengthen = 0.0,
    this.chinShape = 0.0,
    this.foreheadShape = 0.0,
    this.cranialTop = 0.0,
    this.noseSlim = 0.0,
    this.vFace = 0.0,
    this.faceNarrow = 0.0,
    this.faceSmall = 0.0,
    this.cheekboneSlim = 0.0,
    this.eyeDistance = 0.0,
    this.eyeCorner = 0.0,
    this.noseLength = 0.0,
    this.mouthSize = 0.0,
    this.mouthSmile = 0.0,
    this.darkCircles = 0.0,
    this.brightEyes = 0.0,
    this.teethWhiten = 0.0,
    this.nasolabial = 0.0,
    this.backgroundBlur = 0.0,
    this.lutUrl = '',
    this.lutIntensity = 1.0,
    this.skinTexture = 0.0,
    this.radiance = 0.0,
    this.lipstick = 0.0,
    this.lipstickColor = 'rose_bean',
    this.lipstickFinish = 'velvet',
    this.blush = 0.0,
    this.blushStyle = 'apple',
    this.blushColor = 'peach',
    this.eyebrow = 0.0,
    this.eyebrowStyle = 'natural',
    this.eyebrowColor = 'dark_brown',
    this.eyeshadow = 0.0,
    this.eyeshadowColor = 'earth',
    this.eyeliner = 0.0,
    this.aegyoSal = 0.0,
    this.contour = 0.0,
    this.highlight = 0.0,
    this.contactLens = 0.0,
    this.contactLensStyle = 'hazel',
    this.catchlight = 0.0,
    this.relight = 0.0,
    this.relightStyle = 'natural',
    this.oilControl = 0.0,
    this.neckTone = 0.0,
    this.ambientMakeupBlend = 0.5,
    this.matteTemporal = 0.6,
    this.blemishRemove = 0.0,
    this.performanceTier = 'auto',
    this.preferHalfFloat = true,
    this.virtualBgPreset = 'none',
    this.virtualBgImagePath = '',
    this.virtualBgVideoPath = '',
    this.virtualBgStrength = 1.0,
    this.chromaKeyEnabled = false,
    this.chromaKeyColor = 'green',
    this.chromaKeySimilarity = 0.38,
    this.chromaKeySmoothness = 0.12,
    this.chromaKeyDespill = 0.75,
    this.gestureEffects = false,
    this.arAccessory = 'none',
    this.arExpressionTrigger = true,
    this.maxFaces = 1,
    this.hairDye = 0.0,
    this.hairDyeColor = 'milk_tea_brown',
    this.hairShine = 0.0,
    this.bloom = 0.0,
    this.filmGrain = 0.0,
    this.colorTemp = 0.0,
    this.colorTint = 0.0,
    this.autoWhiteBalance = 0.0,
  });

  final bool enabled;
  final double smoothing;
  final double brightness;
  final LiveBeautyColorFilter filter;
  final bool skinOnly;
  final double sharpness;
  final double saturation;
  final double filterIntensity;
  final bool compareOriginal;

  // 15-item 478-pt C-infinity diffeomorphic face & cranial crown reshape
  final double faceSlim;
  final double eyeEnlarge;
  final double vFace;
  final double faceNarrow;
  final double faceSmall;
  final double cheekboneSlim;
  final double chinShape;
  final double foreheadShape;
  final double cranialTop;
  final double eyeDistance;
  final double eyeCorner;
  final double noseSlim;
  final double noseLength;
  final double mouthSize;
  final double mouthSmile;

  // Skin tone, texture & lighting
  final double whiten;
  final double rosy;
  final double skinTexture;
  final double radiance;

  // Local retouching
  final double darkCircles;
  final double brightEyes;
  final double teethWhiten;
  final double nasolabial;

  // 3D LUT & portrait bokeh
  final String lutUrl;
  final double lutIntensity;
  final double backgroundBlur;

  // Body reshape
  final double waistSlim;
  final double bustEnhance;
  final double legLengthen;
  final double shoulderSlim;
  final double neckLengthen;

  // 6-layer real-time makeup
  final double lipstick;
  final String lipstickColor;
  final String lipstickFinish;
  final double blush;
  final String blushStyle;
  final String blushColor;
  final double eyebrow;
  final String eyebrowStyle;
  final String eyebrowColor;
  final double eyeshadow;
  final String eyeshadowColor;
  final double eyeliner;
  final double aegyoSal;
  final double contour;
  final double highlight;
  final double contactLens;
  final String contactLensStyle;
  final double catchlight;

  // v3.0-v3.9 studio relight, skin/neck pro retouch & performance tier
  final double relight;
  final String relightStyle;
  final double oilControl;
  final double neckTone;
  final double ambientMakeupBlend;
  final double matteTemporal;
  final double blemishRemove;
  final String performanceTier;
  final bool preferHalfFloat;

  // Virtual background, chroma key, 3D AR accessories, gestures & co-streaming
  final String virtualBgPreset;
  final String virtualBgImagePath;
  final String virtualBgVideoPath;
  final double virtualBgStrength;
  final bool chromaKeyEnabled;
  final String chromaKeyColor;
  final double chromaKeySimilarity;
  final double chromaKeySmoothness;
  final double chromaKeyDespill;
  final bool gestureEffects;
  final String arAccessory;
  final bool arExpressionTrigger;
  final int maxFaces;

  // Real-time salon hair dye & shine
  final double hairDye;
  final String hairDyeColor;
  final double hairShine;

  // Cinematic atmosphere & CIE CAT02 white balance
  final double bloom;
  final double filmGrain;
  final double colorTemp;
  final double colorTint;
  final double autoWhiteBalance;

  /// Official live demo & on-device experience testbed powered by this SDK.
  static const String demoSiteUrl = 'https://dh.video';

  static final RegExp assetLutPattern =
      RegExp(r'^asset://luts/[a-z0-9_]{1,32}\.png$');

  /// Built-in 512x512 (`64^3`) 3D LUT IDs bundled inside the SDK assets.
  static const List<String> builtInLutIds = <String>[
    'natural_studio',
    'clear_white',
    'peach_milk',
    'pure_pink',
    'korean_glow',
    'japanese_airy',
    'soft_film',
    'night_vibe',
    'champagne_glam',
    'sweet_berry',
  ];

  static const Set<String> lipstickColors = <String>{
    'rose_bean',
    'coral_peach',
    'cherry_red',
    'milk_tea',
    'berry_plum',
    'orange_soda',
  };

  static const Set<String> lipstickFinishes = <String>{'velvet', 'glossy'};

  static const Set<String> blushStyles = <String>{
    'apple',
    'drunk',
    'under_eye',
  };

  static const Set<String> blushColors = <String>{
    'peach',
    'rose',
    'apricot',
    'berry',
  };

  static const Set<String> eyebrowStyles = <String>{'natural', 'arched'};

  static const Set<String> eyebrowColors = <String>{
    'dark_brown',
    'soft_brown',
    'grey_black',
  };

  static const Set<String> eyeshadowColors = <String>{
    'earth',
    'peach_pink',
    'rose_wine',
    'champagne',
  };

  static const Set<String> contactLensStyles = <String>{
    'hazel',
    'chocolate',
    'mist_grey',
    'sakura_pink',
  };

  static const Set<String> hairDyeColors = <String>{
    'milk_tea_brown',
    'haze_blue',
    'ash_purple',
    'rose_gold',
    'cool_black',
    'caramel_copper',
  };

  static const Set<String> relightStyles = <String>{
    'natural',
    'studio_softbox',
    'butterfly',
    'rembrandt',
  };

  static const Set<String> performanceTiers = <String>{
    'auto',
    'lite',
    'standard',
    'ultra',
  };

  static const Set<String> virtualBgPresets = <String>{
    'none',
    'studio_warm',
    'cyber_neon',
    'cream_room',
    'minimal_slate',
    'aurora_motion',
    'custom',
    'custom_video',
  };

  static const Set<String> chromaKeyColors = <String>{
    'green',
    'blue',
  };

  static const Set<String> arAccessories = <String>{
    'none',
    'sunglasses',
    'bunny_ears',
    'star_crown',
    'angel_halo',
  };

  /// Validates an empty string or an absolute local sandbox media path without NUL or `..`.
  static bool isValidLocalMediaPath(String path) {
    if (path.isEmpty) {
      return true;
    }
    if (path.length > 1024 || !path.startsWith('/') || path.contains('\x00')) {
      return false;
    }
    return !path.split('/').contains('..');
  }

  /// Builds an `asset://luts/<id>.png` URI for a bundled 3D LUT.
  static String assetLutUrl(String id) {
    final String url = 'asset://luts/$id.png';
    if (!isValidLutUrl(url)) {
      throw ArgumentError.value(id, 'id', 'Invalid built-in LUT identifier.');
    }
    return url;
  }

  /// Validates an empty string, `https://` LUT URL, or `asset://luts/<id>.png`.
  static bool isValidLutUrl(String url) {
    if (url.isEmpty) {
      return true;
    }
    if (url.startsWith('https://')) {
      if (url.length > 2048) {
        return false;
      }
      for (int i = 0; i < url.length; i++) {
        final int code = url.codeUnitAt(i);
        if (code <= 0x20 || code == 0x7F) {
          return false;
        }
      }
      return true;
    }
    return assetLutPattern.hasMatch(url);
  }

  // ---------------------------------------------------------------------------
  // Studio Presets
  // ---------------------------------------------------------------------------

  /// Zero-effect camera pass-through.
  static const LiveBeautyConfig original = LiveBeautyConfig(enabled: false);

  /// Natural studio skin & subtle micro-reshape (recommended default).
  static const LiveBeautyConfig naturalStudio = LiveBeautyConfig(
    enabled: true,
    smoothing: 0.52,
    brightness: 0.10,
    skinOnly: true,
    skinTexture: 0.45,
    whiten: 0.32,
    rosy: 0.16,
    radiance: 0.25,
    sharpness: 0.20,
    faceSlim: 0.35,
    vFace: 0.25,
    eyeEnlarge: 0.28,
    noseSlim: 0.20,
    darkCircles: 0.35,
    brightEyes: 0.30,
    teethWhiten: 0.25,
    lutUrl: 'asset://luts/natural_studio.png',
    lutIntensity: 0.45,
  );

  /// Cool porcelain skin with glossy rose-bean lip & soft catchlight.
  static const LiveBeautyConfig clearColdWhite = LiveBeautyConfig(
    enabled: true,
    smoothing: 0.68,
    brightness: 0.10,
    skinOnly: true,
    skinTexture: 0.38,
    whiten: 0.58,
    rosy: 0.22,
    radiance: 0.38,
    sharpness: 0.20,
    faceSlim: 0.52,
    vFace: 0.42,
    faceSmall: 0.20,
    eyeEnlarge: 0.42,
    noseSlim: 0.20,
    darkCircles: 0.35,
    brightEyes: 0.30,
    teethWhiten: 0.25,
    lipstick: 0.45,
    lipstickColor: 'rose_bean',
    lipstickFinish: 'glossy',
    blush: 0.30,
    blushStyle: 'apple',
    blushColor: 'peach',
    catchlight: 0.35,
    lutUrl: 'asset://luts/clear_white.png',
    lutIntensity: 0.55,
  );

  /// Korean water-glow peach makeup with aegyo-sal & hazel contact lens.
  static const LiveBeautyConfig koreanWaterGlow = LiveBeautyConfig(
    enabled: true,
    smoothing: 0.68,
    brightness: 0.10,
    skinOnly: true,
    skinTexture: 0.38,
    whiten: 0.58,
    rosy: 0.30,
    radiance: 0.52,
    sharpness: 0.20,
    faceSlim: 0.52,
    vFace: 0.42,
    faceSmall: 0.20,
    eyeEnlarge: 0.42,
    noseSlim: 0.20,
    darkCircles: 0.35,
    brightEyes: 0.30,
    teethWhiten: 0.25,
    lipstick: 0.45,
    lipstickColor: 'rose_bean',
    lipstickFinish: 'glossy',
    blush: 0.30,
    blushStyle: 'apple',
    blushColor: 'peach',
    aegyoSal: 0.40,
    eyeshadow: 0.32,
    eyeshadowColor: 'peach_pink',
    eyeliner: 0.28,
    contactLens: 0.38,
    contactLensStyle: 'hazel',
    catchlight: 0.48,
    lutUrl: 'asset://luts/korean_glow.png',
    lutIntensity: 0.50,
  );

  /// Men's clean studio preset preserving beard hair texture & jawline structure.
  static const LiveBeautyConfig mensClean = LiveBeautyConfig(
    enabled: true,
    smoothing: 0.38,
    brightness: 0.08,
    skinOnly: true,
    skinTexture: 0.65,
    whiten: 0.18,
    sharpness: 0.25,
    faceSlim: 0.20,
    cheekboneSlim: 0.15,
    noseSlim: 0.15,
    darkCircles: 0.42,
    brightEyes: 0.25,
    lutUrl: 'asset://luts/natural_studio.png',
    lutIntensity: 0.35,
  );

  bool get hasFaceReshape =>
      faceSlim > 0 ||
      eyeEnlarge > 0 ||
      vFace > 0 ||
      faceNarrow > 0 ||
      faceSmall > 0 ||
      cheekboneSlim > 0 ||
      chinShape != 0 ||
      foreheadShape != 0 ||
      cranialTop > 0 ||
      eyeDistance != 0 ||
      eyeCorner != 0 ||
      noseSlim > 0 ||
      noseLength != 0 ||
      mouthSize != 0 ||
      mouthSmile > 0;

  bool get hasMakeup =>
      lipstick > 0 ||
      blush > 0 ||
      eyebrow > 0 ||
      eyeshadow > 0 ||
      eyeliner > 0 ||
      aegyoSal > 0 ||
      contour > 0 ||
      highlight > 0 ||
      contactLens > 0 ||
      catchlight > 0;

  bool get hasBodyReshape =>
      waistSlim > 0 ||
      bustEnhance > 0 ||
      legLengthen > 0 ||
      shoulderSlim > 0 ||
      neckLengthen > 0;

  /// Throws [RangeError] or [ArgumentError] if any parameter violates native bounds.
  void validate() {
    void unit(String name, double v, [double max = 1.0]) {
      if (!v.isFinite || v < 0.0 || v > max) {
        throw RangeError.value(v, name, 'Must be finite and in [0.0, $max]');
      }
    }

    void signed(String name, double v) {
      if (!v.isFinite || v < -1.0 || v > 1.0) {
        throw RangeError.value(v, name, 'Must be finite and in [-1.0, 1.0]');
      }
    }

    void allow(String name, String v, Set<String> allowed) {
      if (!allowed.contains(v)) {
        throw ArgumentError.value(v, name, 'Must be one of $allowed');
      }
    }

    void range(String name, double v, double min, double max) {
      if (!v.isFinite || v < min || v > max) {
        throw RangeError.value(v, name, 'Must be finite and in [$min, $max]');
      }
    }

    unit('smoothing', smoothing);
    unit('brightness', brightness);
    unit('sharpness', sharpness);
    unit('saturation', saturation, 2.0);
    unit('filterIntensity', filterIntensity);
    unit('faceSlim', faceSlim);
    unit('eyeEnlarge', eyeEnlarge);
    unit('whiten', whiten);
    unit('rosy', rosy);
    unit('waistSlim', waistSlim);
    unit('bustEnhance', bustEnhance);
    unit('legLengthen', legLengthen);
    unit('shoulderSlim', shoulderSlim);
    unit('neckLengthen', neckLengthen);
    signed('chinShape', chinShape);
    signed('foreheadShape', foreheadShape);
    unit('cranialTop', cranialTop);
    unit('noseSlim', noseSlim);
    unit('vFace', vFace);
    unit('faceNarrow', faceNarrow);
    unit('faceSmall', faceSmall);
    unit('cheekboneSlim', cheekboneSlim);
    signed('eyeDistance', eyeDistance);
    signed('eyeCorner', eyeCorner);
    signed('noseLength', noseLength);
    signed('mouthSize', mouthSize);
    unit('mouthSmile', mouthSmile);
    unit('darkCircles', darkCircles);
    unit('brightEyes', brightEyes);
    unit('teethWhiten', teethWhiten);
    unit('nasolabial', nasolabial);
    unit('backgroundBlur', backgroundBlur);
    unit('lutIntensity', lutIntensity);
    unit('skinTexture', skinTexture);
    unit('radiance', radiance);
    unit('lipstick', lipstick);
    unit('blush', blush);
    unit('eyebrow', eyebrow);
    unit('eyeshadow', eyeshadow);
    unit('eyeliner', eyeliner);
    unit('aegyoSal', aegyoSal);
    unit('contour', contour);
    unit('highlight', highlight);
    unit('contactLens', contactLens);
    unit('catchlight', catchlight);
    unit('relight', relight);
    unit('oilControl', oilControl);
    unit('neckTone', neckTone);
    unit('ambientMakeupBlend', ambientMakeupBlend);
    unit('matteTemporal', matteTemporal);
    unit('blemishRemove', blemishRemove);
    unit('virtualBgStrength', virtualBgStrength);
    range('chromaKeySimilarity', chromaKeySimilarity, 0.05, 0.95);
    range('chromaKeySmoothness', chromaKeySmoothness, 0.01, 0.80);
    unit('chromaKeyDespill', chromaKeyDespill);
    if (maxFaces < 1 || maxFaces > 2) {
      throw RangeError.value(maxFaces, 'maxFaces', 'Must be 1 or 2');
    }
    unit('hairDye', hairDye);
    unit('hairShine', hairShine);
    unit('bloom', bloom);
    unit('filmGrain', filmGrain);
    signed('colorTemp', colorTemp);
    signed('colorTint', colorTint);
    unit('autoWhiteBalance', autoWhiteBalance);

    if (!isValidLutUrl(lutUrl)) {
      throw ArgumentError.value(lutUrl, 'lutUrl', 'Invalid LUT URL');
    }
    if (!isValidLocalMediaPath(virtualBgImagePath)) {
      throw ArgumentError.value(
        virtualBgImagePath,
        'virtualBgImagePath',
        'Invalid local media path',
      );
    }
    if (!isValidLocalMediaPath(virtualBgVideoPath)) {
      throw ArgumentError.value(
        virtualBgVideoPath,
        'virtualBgVideoPath',
        'Invalid local media path',
      );
    }
    allow('lipstickColor', lipstickColor, lipstickColors);
    allow('lipstickFinish', lipstickFinish, lipstickFinishes);
    allow('blushStyle', blushStyle, blushStyles);
    allow('blushColor', blushColor, blushColors);
    allow('eyebrowStyle', eyebrowStyle, eyebrowStyles);
    allow('eyebrowColor', eyebrowColor, eyebrowColors);
    allow('eyeshadowColor', eyeshadowColor, eyeshadowColors);
    allow('contactLensStyle', contactLensStyle, contactLensStyles);
    allow('relightStyle', relightStyle, relightStyles);
    allow('performanceTier', performanceTier, performanceTiers);
    allow('virtualBgPreset', virtualBgPreset, virtualBgPresets);
    allow('chromaKeyColor', chromaKeyColor, chromaKeyColors);
    allow('arAccessory', arAccessory, arAccessories);
    allow('hairDyeColor', hairDyeColor, hairDyeColors);
  }

  Map<String, Object> toMap() {
    return <String, Object>{
      'enabled': enabled,
      'smoothing': smoothing,
      'brightness': brightness,
      'filter': filter.wireValue,
      'skinOnly': skinOnly,
      'sharpness': sharpness,
      'saturation': saturation,
      'filterIntensity': filterIntensity,
      'compareOriginal': compareOriginal,
      'faceSlim': faceSlim,
      'eyeEnlarge': eyeEnlarge,
      'whiten': whiten,
      'rosy': rosy,
      'waistSlim': waistSlim,
      'bustEnhance': bustEnhance,
      'legLengthen': legLengthen,
      'shoulderSlim': shoulderSlim,
      'neckLengthen': neckLengthen,
      'chinShape': chinShape,
      'foreheadShape': foreheadShape,
      'cranialTop': cranialTop,
      'noseSlim': noseSlim,
      'vFace': vFace,
      'faceNarrow': faceNarrow,
      'faceSmall': faceSmall,
      'cheekboneSlim': cheekboneSlim,
      'eyeDistance': eyeDistance,
      'eyeCorner': eyeCorner,
      'noseLength': noseLength,
      'mouthSize': mouthSize,
      'mouthSmile': mouthSmile,
      'darkCircles': darkCircles,
      'brightEyes': brightEyes,
      'teethWhiten': teethWhiten,
      'nasolabial': nasolabial,
      'backgroundBlur': backgroundBlur,
      'lutUrl': lutUrl,
      'lutIntensity': lutIntensity,
      'skinTexture': skinTexture,
      'radiance': radiance,
      'lipstick': lipstick,
      'lipstickColor': lipstickColor,
      'lipstickFinish': lipstickFinish,
      'blush': blush,
      'blushStyle': blushStyle,
      'blushColor': blushColor,
      'eyebrow': eyebrow,
      'eyebrowStyle': eyebrowStyle,
      'eyebrowColor': eyebrowColor,
      'eyeshadow': eyeshadow,
      'eyeshadowColor': eyeshadowColor,
      'eyeliner': eyeliner,
      'aegyoSal': aegyoSal,
      'contour': contour,
      'highlight': highlight,
      'contactLens': contactLens,
      'contactLensStyle': contactLensStyle,
      'catchlight': catchlight,
      'relight': relight,
      'relightStyle': relightStyle,
      'oilControl': oilControl,
      'neckTone': neckTone,
      'ambientMakeupBlend': ambientMakeupBlend,
      'matteTemporal': matteTemporal,
      'blemishRemove': blemishRemove,
      'performanceTier': performanceTier,
      'preferHalfFloat': preferHalfFloat,
      'virtualBgPreset': virtualBgPreset,
      'virtualBgImagePath': virtualBgImagePath,
      'virtualBgVideoPath': virtualBgVideoPath,
      'virtualBgStrength': virtualBgStrength,
      'chromaKeyEnabled': chromaKeyEnabled,
      'chromaKeyColor': chromaKeyColor,
      'chromaKeySimilarity': chromaKeySimilarity,
      'chromaKeySmoothness': chromaKeySmoothness,
      'chromaKeyDespill': chromaKeyDespill,
      'gestureEffects': gestureEffects,
      'arAccessory': arAccessory,
      'arExpressionTrigger': arExpressionTrigger,
      'maxFaces': maxFaces,
      'hairDye': hairDye,
      'hairDyeColor': hairDyeColor,
      'hairShine': hairShine,
      'bloom': bloom,
      'filmGrain': filmGrain,
      'colorTemp': colorTemp,
      'colorTint': colorTint,
      'autoWhiteBalance': autoWhiteBalance,
    };
  }

  factory LiveBeautyConfig.fromMap(Map<Object?, Object?> map) {
    double numOr(String key, [double? fallback]) {
      if (!map.containsKey(key) && fallback != null) {
        return fallback;
      }
      final Object? v = map[key];
      if (v is num) {
        return v.toDouble();
      }
      throw ArgumentError.value(v, key, 'Expected numeric value');
    }

    bool boolOr(String key, [bool? fallback]) {
      if (!map.containsKey(key) && fallback != null) {
        return fallback;
      }
      final Object? v = map[key];
      if (v is bool) {
        return v;
      }
      throw ArgumentError.value(v, key, 'Expected boolean value');
    }

    String strOr(String key, [String? fallback]) {
      if (!map.containsKey(key) && fallback != null) {
        return fallback;
      }
      final Object? v = map[key];
      if (v is String) {
        return v;
      }
      throw ArgumentError.value(v, key, 'Expected string value');
    }

    int intOr(String key, [int? fallback]) {
      if (!map.containsKey(key) && fallback != null) {
        return fallback;
      }
      final Object? v = map[key];
      if (v is int) {
        return v;
      }
      if (v is num && v.isFinite && v.truncateToDouble() == v.toDouble()) {
        return v.toInt();
      }
      throw ArgumentError.value(v, key, 'Expected integer value');
    }

    final LiveBeautyConfig parsed = LiveBeautyConfig(
      enabled: boolOr('enabled'),
      smoothing: numOr('smoothing'),
      brightness: numOr('brightness'),
      filter: LiveBeautyColorFilter.fromWire(strOr('filter')),
      skinOnly: boolOr('skinOnly', false),
      sharpness: numOr('sharpness', 0.0),
      saturation: numOr('saturation', 1.0),
      filterIntensity: numOr('filterIntensity', 1.0),
      compareOriginal: boolOr('compareOriginal', false),
      faceSlim: numOr('faceSlim', 0.0),
      eyeEnlarge: numOr('eyeEnlarge', 0.0),
      whiten: numOr('whiten', 0.0),
      rosy: numOr('rosy', 0.0),
      waistSlim: numOr('waistSlim', 0.0),
      bustEnhance: numOr('bustEnhance', 0.0),
      legLengthen: numOr('legLengthen', 0.0),
      shoulderSlim: numOr('shoulderSlim', 0.0),
      neckLengthen: numOr('neckLengthen', 0.0),
      chinShape: numOr('chinShape', 0.0),
      foreheadShape: numOr('foreheadShape', 0.0),
      cranialTop: numOr('cranialTop', 0.0),
      noseSlim: numOr('noseSlim', 0.0),
      vFace: numOr('vFace', 0.0),
      faceNarrow: numOr('faceNarrow', 0.0),
      faceSmall: numOr('faceSmall', 0.0),
      cheekboneSlim: numOr('cheekboneSlim', 0.0),
      eyeDistance: numOr('eyeDistance', 0.0),
      eyeCorner: numOr('eyeCorner', 0.0),
      noseLength: numOr('noseLength', 0.0),
      mouthSize: numOr('mouthSize', 0.0),
      mouthSmile: numOr('mouthSmile', 0.0),
      darkCircles: numOr('darkCircles', 0.0),
      brightEyes: numOr('brightEyes', 0.0),
      teethWhiten: numOr('teethWhiten', 0.0),
      nasolabial: numOr('nasolabial', 0.0),
      backgroundBlur: numOr('backgroundBlur', 0.0),
      lutUrl: strOr('lutUrl', ''),
      lutIntensity: numOr('lutIntensity', 1.0),
      skinTexture: numOr('skinTexture', 0.0),
      radiance: numOr('radiance', 0.0),
      lipstick: numOr('lipstick', 0.0),
      lipstickColor: strOr('lipstickColor', 'rose_bean'),
      lipstickFinish: strOr('lipstickFinish', 'velvet'),
      blush: numOr('blush', 0.0),
      blushStyle: strOr('blushStyle', 'apple'),
      blushColor: strOr('blushColor', 'peach'),
      eyebrow: numOr('eyebrow', 0.0),
      eyebrowStyle: strOr('eyebrowStyle', 'natural'),
      eyebrowColor: strOr('eyebrowColor', 'dark_brown'),
      eyeshadow: numOr('eyeshadow', 0.0),
      eyeshadowColor: strOr('eyeshadowColor', 'earth'),
      eyeliner: numOr('eyeliner', 0.0),
      aegyoSal: numOr('aegyoSal', 0.0),
      contour: numOr('contour', 0.0),
      highlight: numOr('highlight', 0.0),
      contactLens: numOr('contactLens', 0.0),
      contactLensStyle: strOr('contactLensStyle', 'hazel'),
      catchlight: numOr('catchlight', 0.0),
      relight: numOr('relight', 0.0),
      relightStyle: strOr('relightStyle', 'natural'),
      oilControl: numOr('oilControl', 0.0),
      neckTone: numOr('neckTone', 0.0),
      ambientMakeupBlend: numOr('ambientMakeupBlend', 0.5),
      matteTemporal: numOr('matteTemporal', 0.6),
      blemishRemove: numOr('blemishRemove', 0.0),
      performanceTier: strOr('performanceTier', 'auto'),
      preferHalfFloat: boolOr('preferHalfFloat', true),
      virtualBgPreset: strOr('virtualBgPreset', 'none'),
      virtualBgImagePath: strOr('virtualBgImagePath', ''),
      virtualBgVideoPath: strOr('virtualBgVideoPath', ''),
      virtualBgStrength: numOr('virtualBgStrength', 1.0),
      chromaKeyEnabled: boolOr('chromaKeyEnabled', false),
      chromaKeyColor: strOr('chromaKeyColor', 'green'),
      chromaKeySimilarity: numOr('chromaKeySimilarity', 0.38),
      chromaKeySmoothness: numOr('chromaKeySmoothness', 0.12),
      chromaKeyDespill: numOr('chromaKeyDespill', 0.75),
      gestureEffects: boolOr('gestureEffects', false),
      arAccessory: strOr('arAccessory', 'none'),
      arExpressionTrigger: boolOr('arExpressionTrigger', true),
      maxFaces: intOr('maxFaces', 1),
      hairDye: numOr('hairDye', 0.0),
      hairDyeColor: strOr('hairDyeColor', 'milk_tea_brown'),
      hairShine: numOr('hairShine', 0.0),
      bloom: numOr('bloom', 0.0),
      filmGrain: numOr('filmGrain', 0.0),
      colorTemp: numOr('colorTemp', 0.0),
      colorTint: numOr('colorTint', 0.0),
      autoWhiteBalance: numOr('autoWhiteBalance', 0.0),
    );
    parsed.validate();
    return parsed;
  }

  LiveBeautyConfig copyWith({
    bool? enabled,
    double? smoothing,
    double? brightness,
    LiveBeautyColorFilter? filter,
    bool? skinOnly,
    double? sharpness,
    double? saturation,
    double? filterIntensity,
    bool? compareOriginal,
    double? faceSlim,
    double? eyeEnlarge,
    double? whiten,
    double? rosy,
    double? waistSlim,
    double? bustEnhance,
    double? legLengthen,
    double? shoulderSlim,
    double? neckLengthen,
    double? chinShape,
    double? foreheadShape,
    double? cranialTop,
    double? noseSlim,
    double? vFace,
    double? faceNarrow,
    double? faceSmall,
    double? cheekboneSlim,
    double? eyeDistance,
    double? eyeCorner,
    double? noseLength,
    double? mouthSize,
    double? mouthSmile,
    double? darkCircles,
    double? brightEyes,
    double? teethWhiten,
    double? nasolabial,
    double? backgroundBlur,
    String? lutUrl,
    double? lutIntensity,
    double? skinTexture,
    double? radiance,
    double? lipstick,
    String? lipstickColor,
    String? lipstickFinish,
    double? blush,
    String? blushStyle,
    String? blushColor,
    double? eyebrow,
    String? eyebrowStyle,
    String? eyebrowColor,
    double? eyeshadow,
    String? eyeshadowColor,
    double? eyeliner,
    double? aegyoSal,
    double? contour,
    double? highlight,
    double? contactLens,
    String? contactLensStyle,
    double? catchlight,
    double? relight,
    String? relightStyle,
    double? oilControl,
    double? neckTone,
    double? ambientMakeupBlend,
    double? matteTemporal,
    double? blemishRemove,
    String? performanceTier,
    bool? preferHalfFloat,
    String? virtualBgPreset,
    String? virtualBgImagePath,
    String? virtualBgVideoPath,
    double? virtualBgStrength,
    bool? chromaKeyEnabled,
    String? chromaKeyColor,
    double? chromaKeySimilarity,
    double? chromaKeySmoothness,
    double? chromaKeyDespill,
    bool? gestureEffects,
    String? arAccessory,
    bool? arExpressionTrigger,
    int? maxFaces,
    double? hairDye,
    String? hairDyeColor,
    double? hairShine,
    double? bloom,
    double? filmGrain,
    double? colorTemp,
    double? colorTint,
    double? autoWhiteBalance,
  }) {
    return LiveBeautyConfig(
      enabled: enabled ?? this.enabled,
      smoothing: smoothing ?? this.smoothing,
      brightness: brightness ?? this.brightness,
      filter: filter ?? this.filter,
      skinOnly: skinOnly ?? this.skinOnly,
      sharpness: sharpness ?? this.sharpness,
      saturation: saturation ?? this.saturation,
      filterIntensity: filterIntensity ?? this.filterIntensity,
      compareOriginal: compareOriginal ?? this.compareOriginal,
      faceSlim: faceSlim ?? this.faceSlim,
      eyeEnlarge: eyeEnlarge ?? this.eyeEnlarge,
      whiten: whiten ?? this.whiten,
      rosy: rosy ?? this.rosy,
      waistSlim: waistSlim ?? this.waistSlim,
      bustEnhance: bustEnhance ?? this.bustEnhance,
      legLengthen: legLengthen ?? this.legLengthen,
      shoulderSlim: shoulderSlim ?? this.shoulderSlim,
      neckLengthen: neckLengthen ?? this.neckLengthen,
      chinShape: chinShape ?? this.chinShape,
      foreheadShape: foreheadShape ?? this.foreheadShape,
      cranialTop: cranialTop ?? this.cranialTop,
      noseSlim: noseSlim ?? this.noseSlim,
      vFace: vFace ?? this.vFace,
      faceNarrow: faceNarrow ?? this.faceNarrow,
      faceSmall: faceSmall ?? this.faceSmall,
      cheekboneSlim: cheekboneSlim ?? this.cheekboneSlim,
      eyeDistance: eyeDistance ?? this.eyeDistance,
      eyeCorner: eyeCorner ?? this.eyeCorner,
      noseLength: noseLength ?? this.noseLength,
      mouthSize: mouthSize ?? this.mouthSize,
      mouthSmile: mouthSmile ?? this.mouthSmile,
      darkCircles: darkCircles ?? this.darkCircles,
      brightEyes: brightEyes ?? this.brightEyes,
      teethWhiten: teethWhiten ?? this.teethWhiten,
      nasolabial: nasolabial ?? this.nasolabial,
      backgroundBlur: backgroundBlur ?? this.backgroundBlur,
      lutUrl: lutUrl ?? this.lutUrl,
      lutIntensity: lutIntensity ?? this.lutIntensity,
      skinTexture: skinTexture ?? this.skinTexture,
      radiance: radiance ?? this.radiance,
      lipstick: lipstick ?? this.lipstick,
      lipstickColor: lipstickColor ?? this.lipstickColor,
      lipstickFinish: lipstickFinish ?? this.lipstickFinish,
      blush: blush ?? this.blush,
      blushStyle: blushStyle ?? this.blushStyle,
      blushColor: blushColor ?? this.blushColor,
      eyebrow: eyebrow ?? this.eyebrow,
      eyebrowStyle: eyebrowStyle ?? this.eyebrowStyle,
      eyebrowColor: eyebrowColor ?? this.eyebrowColor,
      eyeshadow: eyeshadow ?? this.eyeshadow,
      eyeshadowColor: eyeshadowColor ?? this.eyeshadowColor,
      eyeliner: eyeliner ?? this.eyeliner,
      aegyoSal: aegyoSal ?? this.aegyoSal,
      contour: contour ?? this.contour,
      highlight: highlight ?? this.highlight,
      contactLens: contactLens ?? this.contactLens,
      contactLensStyle: contactLensStyle ?? this.contactLensStyle,
      catchlight: catchlight ?? this.catchlight,
      relight: relight ?? this.relight,
      relightStyle: relightStyle ?? this.relightStyle,
      oilControl: oilControl ?? this.oilControl,
      neckTone: neckTone ?? this.neckTone,
      ambientMakeupBlend: ambientMakeupBlend ?? this.ambientMakeupBlend,
      matteTemporal: matteTemporal ?? this.matteTemporal,
      blemishRemove: blemishRemove ?? this.blemishRemove,
      performanceTier: performanceTier ?? this.performanceTier,
      preferHalfFloat: preferHalfFloat ?? this.preferHalfFloat,
      virtualBgPreset: virtualBgPreset ?? this.virtualBgPreset,
      virtualBgImagePath: virtualBgImagePath ?? this.virtualBgImagePath,
      virtualBgVideoPath: virtualBgVideoPath ?? this.virtualBgVideoPath,
      virtualBgStrength: virtualBgStrength ?? this.virtualBgStrength,
      chromaKeyEnabled: chromaKeyEnabled ?? this.chromaKeyEnabled,
      chromaKeyColor: chromaKeyColor ?? this.chromaKeyColor,
      chromaKeySimilarity: chromaKeySimilarity ?? this.chromaKeySimilarity,
      chromaKeySmoothness: chromaKeySmoothness ?? this.chromaKeySmoothness,
      chromaKeyDespill: chromaKeyDespill ?? this.chromaKeyDespill,
      gestureEffects: gestureEffects ?? this.gestureEffects,
      arAccessory: arAccessory ?? this.arAccessory,
      arExpressionTrigger: arExpressionTrigger ?? this.arExpressionTrigger,
      maxFaces: maxFaces ?? this.maxFaces,
      hairDye: hairDye ?? this.hairDye,
      hairDyeColor: hairDyeColor ?? this.hairDyeColor,
      hairShine: hairShine ?? this.hairShine,
      bloom: bloom ?? this.bloom,
      filmGrain: filmGrain ?? this.filmGrain,
      colorTemp: colorTemp ?? this.colorTemp,
      colorTint: colorTint ?? this.colorTint,
      autoWhiteBalance: autoWhiteBalance ?? this.autoWhiteBalance,
    );
  }

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      (other is LiveBeautyConfig && mapEquals(toMap(), other.toMap()));

  @override
  int get hashCode => Object.hashAll(toMap().values);
}
