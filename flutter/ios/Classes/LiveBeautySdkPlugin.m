#import "LiveBeautySdkPlugin.h"
#import <CoreFoundation/CoreFoundation.h>
#import <math.h>

static FLTVideoEffects *_sharedEffects = nil;
static FLTLiveBeautyMetalEngine *_sharedMetalEngine = nil;
static FlutterEventSink _activeEventSink = nil;

static void emitActiveEvent(NSDictionary *payload) {
    dispatch_async(dispatch_get_main_queue(), ^{
        FlutterEventSink sink = _activeEventSink;
        if (sink) {
            sink(payload);
        }
    });
}

static BOOL isStrictNumber(id val) {
    return [val isKindOfClass:[NSNumber class]] &&
           CFGetTypeID((__bridge CFTypeRef)val) != CFBooleanGetTypeID();
}

static BOOL parseStrictInteger(id val, NSInteger *outVal) {
    if (!isStrictNumber(val)) return NO;
    double d = [val doubleValue];
    if (!isfinite(d) || floor(d) != d || d < (double)NSIntegerMin || d > (double)NSIntegerMax) {
        return NO;
    }
    if (outVal) *outVal = (NSInteger)d;
    return YES;
}

static BOOL isValidVirtualBgMode(NSString *mode) {
    return [mode isEqualToString:@"none"] ||
           [mode isEqualToString:@"blur"] ||
           [mode isEqualToString:@"virtual_image"] ||
           [mode isEqualToString:@"virtual_blur"] ||
           [mode isEqualToString:@"chroma_key"];
}

@implementation LiveBeautySdkPlugin {
    FlutterEventSink _eventSink;
    NSMutableDictionary<NSString *, id> *_pipelineOptions;
    NSMutableDictionary<NSString *, id> *_virtualBgState;
    NSMutableDictionary<NSNumber *, NSDictionary *> *_stickers;
    NSNumber *_lastConfigMaxFaces;
    NSNumber *_lastConfigBgBlur;
    NSString *_lastConfigVbgPreset;
    NSNumber *_lastConfigVbgStrength;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        // v3.10.2 (#7): Keep _pipelineOptions empty until caller explicitly invokes setPipelineOptions
        // so FLTVideoEffects preserves automatic zero-lag FrameDelayRing alignment by default.
        _pipelineOptions = [NSMutableDictionary dictionary];
        _virtualBgState = [NSMutableDictionary dictionary];
        _stickers = [NSMutableDictionary dictionary];
    }
    return self;
}

+ (FLTVideoEffects *)sharedEffects {
    return _sharedEffects;
}

+ (FLTLiveBeautyMetalEngine *)sharedMetalEngine {
    return _sharedMetalEngine;
}

+ (void)registerWithRegistrar:(NSObject<FlutterPluginRegistrar> *)registrar {
    LiveBeautySdkPlugin *instance = [[LiveBeautySdkPlugin alloc] init];
    FlutterMethodChannel *methodChannel =
        [FlutterMethodChannel methodChannelWithName:@"io.bebebus.livebeauty/controller"
                                    binaryMessenger:[registrar messenger]];
    [registrar addMethodCallDelegate:instance channel:methodChannel];

    FlutterEventChannel *eventChannel =
        [FlutterEventChannel eventChannelWithName:@"io.bebebus.livebeauty/events"
                                  binaryMessenger:[registrar messenger]];
    [eventChannel setStreamHandler:instance];
}

- (void)detachFromEngineForRegistrar:(NSObject<FlutterPluginRegistrar> *)registrar {
    if (_eventSink && _activeEventSink == _eventSink) {
        _activeEventSink = nil;
    }
    _eventSink = nil;
}

- (FlutterError *)onListenWithArguments:(id)arguments eventSink:(FlutterEventSink)events {
    _eventSink = events;
    _activeEventSink = events;
    return nil;
}

- (FlutterError *)onCancelWithArguments:(id)arguments {
    if (_eventSink && _activeEventSink == _eventSink) {
        _activeEventSink = nil;
    }
    _eventSink = nil;
    return nil;
}

- (FLTVideoEffects *)ensureEffects {
    if (!_sharedEffects) {
        // v3.10.1 (#23): Route singleton callbacks through active sink forwarder so Hot Restart /
        // FlutterEngine re-attach never drops events or retains detached plugin instances.
        _sharedEffects = [[FLTVideoEffects alloc] initWithFailure:^{
            emitActiveEvent(@{@"type": @"engineFailed"});
        } faceFailure:^{
            emitActiveEvent(@{@"type": @"faceTrackingFailed"});
        }];
    }
    if (!_sharedMetalEngine) {
        FLTLiveBeautyMetalEngine *metal = [[FLTLiveBeautyMetalEngine alloc] init];
        if (metal.isReady) {
            // v3.10.2 (#8): Forward Metal telemetry callbacks to active Flutter EventChannel sink.
            metal.onEffectsReducedChanged = ^(int level) {
                emitActiveEvent(@{@"type": @"loadReduced", @"level": @(level)});
            };
            metal.onBodyLegsHiddenChanged = ^(BOOL hidden) {
                emitActiveEvent(@{@"type": @"legsHiddenChanged", @"hidden": @(hidden)});
            };
            metal.onLowLightChanged = ^(BOOL lowLight) {
                emitActiveEvent(@{@"type": @"lowLightChanged", @"lowLight": @(lowLight)});
            };
            _sharedMetalEngine = metal;
        }
    }
    if (_sharedMetalEngine && !_sharedEffects.metalBackend) {
        _sharedEffects.metalBackend = _sharedMetalEngine;
    }
    return _sharedEffects;
}

- (void)applyMergedConfig:(NSDictionary *)dict {
    NSMutableDictionary *merged = [dict mutableCopy];
    // v3.10.2 (#7) + v3.10.3 (#13): Keep setPipelineOptions / setVirtualBackgroundTexture overrides only while
    // subsequent setConfig calls leave those fields unchanged; explicit changes in setConfig take precedence (matching Android).
    NSNumber *inMaxFaces = isStrictNumber(dict[@"maxFaces"]) ? (NSNumber *)dict[@"maxFaces"] : nil;
    if (_pipelineOptions[@"maxFaces"]) {
        if (inMaxFaces && _lastConfigMaxFaces && ![inMaxFaces isEqualToNumber:_lastConfigMaxFaces]) {
            [_pipelineOptions removeObjectForKey:@"maxFaces"];
        } else {
            merged[@"maxFaces"] = _pipelineOptions[@"maxFaces"];
        }
    }
    if (_pipelineOptions[@"frameDelayFrames"] && !merged[@"frameDelayFrames"]) {
        merged[@"frameDelayFrames"] = _pipelineOptions[@"frameDelayFrames"];
    }
    NSNumber *inBgBlur = isStrictNumber(dict[@"backgroundBlur"]) ? (NSNumber *)dict[@"backgroundBlur"] : nil;
    NSString *inVbgPreset = [dict[@"virtualBgPreset"] isKindOfClass:[NSString class]] ? (NSString *)dict[@"virtualBgPreset"] : nil;
    NSNumber *inVbgStrength = isStrictNumber(dict[@"virtualBgStrength"]) ? (NSNumber *)dict[@"virtualBgStrength"] : nil;
    BOOL bgModeChangedInConfig =
        (inBgBlur && _lastConfigBgBlur && fabs([inBgBlur doubleValue] - [_lastConfigBgBlur doubleValue]) > 1e-6) ||
        (inVbgPreset && _lastConfigVbgPreset && ![inVbgPreset isEqualToString:_lastConfigVbgPreset]);
    if (_virtualBgState[@"mode"]) {
        if (bgModeChangedInConfig) {
            [_virtualBgState removeObjectForKey:@"mode"];
        } else {
            merged[@"backgroundMode"] = _virtualBgState[@"mode"];
        }
    }
    BOOL bgStrengthChangedInConfig =
        (inVbgStrength && _lastConfigVbgStrength && fabs([inVbgStrength doubleValue] - [_lastConfigVbgStrength doubleValue]) > 1e-6);
    if (_virtualBgState[@"strength"]) {
        if (bgStrengthChangedInConfig || bgModeChangedInConfig) {
            [_virtualBgState removeObjectForKey:@"strength"];
        } else {
            merged[@"virtualBgStrength"] = _virtualBgState[@"strength"];
        }
    }
    _lastConfigMaxFaces = inMaxFaces ?: @1;
    _lastConfigBgBlur = inBgBlur ?: @0.0;
    _lastConfigVbgPreset = inVbgPreset ?: @"none";
    _lastConfigVbgStrength = inVbgStrength ?: @1.0;

    [[self ensureEffects] setConfiguration:merged];
    [_sharedMetalEngine setConfiguration:merged];
}

- (void)handleMethodCall:(FlutterMethodCall *)call result:(FlutterResult)result {
    if ([@"initialize" isEqualToString:call.method] || [@"setConfig" isEqualToString:call.method]) {
        if (![call.arguments isKindOfClass:[NSDictionary class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Expected configuration dictionary."
                                       details:nil]);
            return;
        }
        NSDictionary *dict = (NSDictionary *)call.arguments;
        if (![FLTVideoEffects validConfiguration:dict]) {
            result([FlutterError errorWithCode:@"invalid_effects"
                                       message:@"Configuration violated native bounds."
                                       details:nil]);
            return;
        }
        [self applyMergedConfig:dict];
        result(nil);
    } else if ([@"resetTracking" isEqualToString:call.method]) {
        [_sharedEffects resetFaceTracking];
        [_sharedMetalEngine resetTracking];
        result(nil);
    } else if ([@"setPipelineOptions" isEqualToString:call.method]) {
        if (![call.arguments isKindOfClass:[NSDictionary class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Expected options dictionary."
                                       details:nil]);
            return;
        }
        NSDictionary *opts = (NSDictionary *)call.arguments;
        id rawMaxFaces = opts[@"maxFaces"];
        id rawDelay = opts[@"frameDelayFrames"];
        NSInteger maxFaces = 1;
        NSInteger delayFrames = 0;
        if ((rawMaxFaces && !parseStrictInteger(rawMaxFaces, &maxFaces)) ||
            (rawDelay && !parseStrictInteger(rawDelay, &delayFrames))) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"maxFaces and frameDelayFrames must be finite integers."
                                       details:nil]);
            return;
        }
        if (maxFaces < 1 || maxFaces > 2 || delayFrames < 0 || delayFrames > 4) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"maxFaces must be 1..2 and frameDelayFrames must be 0..4."
                                       details:nil]);
            return;
        }
        _pipelineOptions[@"maxFaces"] = @(maxFaces);
        _pipelineOptions[@"frameDelayFrames"] = @(delayFrames);
        NSDictionary *cur = _sharedEffects.configuration;
        if (cur) {
            NSMutableDictionary *updated = [cur mutableCopy];
            updated[@"maxFaces"] = @(maxFaces);
            updated[@"frameDelayFrames"] = @(delayFrames);
            [_sharedEffects setConfiguration:updated];
            [_sharedMetalEngine setConfiguration:updated];
        }
        result(nil);
    } else if ([@"setVirtualBackgroundTexture" isEqualToString:call.method]) {
        if (![call.arguments isKindOfClass:[NSDictionary class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Expected virtual background dictionary."
                                       details:nil]);
            return;
        }
        NSDictionary *args = (NSDictionary *)call.arguments;
        id rawMode = args[@"mode"];
        if (rawMode != nil && ![rawMode isKindOfClass:[NSString class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"mode must be a string."
                                       details:nil]);
            return;
        }
        NSString *mode = rawMode ? (NSString *)rawMode : @"none";
        if (!isValidVirtualBgMode(mode)) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Unsupported virtual background mode."
                                       details:nil]);
            return;
        }
        id rawGlTex = args[@"glTextureId"];
        NSInteger glTexId = 0;
        if (rawGlTex != nil && rawGlTex != [NSNull null]) {
            if (!parseStrictInteger(rawGlTex, &glTexId) || glTexId < 0) {
                result([FlutterError errorWithCode:@"invalid_args"
                                           message:@"glTextureId must be a non-negative integer."
                                           details:nil]);
                return;
            }
            if (glTexId > 0) {
                result([FlutterError errorWithCode:@"unsupported_texture_handle"
                                           message:@"iOS Metal backend requires CGImage/MTLTexture via setVirtualBackgroundImage: instead of OpenGL glTextureId."
                                           details:nil]);
                return;
            }
        }
        id rawStrength = args[@"strength"];
        if (rawStrength && !isStrictNumber(rawStrength)) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"strength must be a finite number in [0.0, 1.0]."
                                       details:nil]);
            return;
        }
        double strength = rawStrength ? [rawStrength doubleValue] : 1.0;
        if (!isfinite(strength) || strength < 0.0 || strength > 1.0) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"strength must be in [0.0, 1.0]."
                                       details:nil]);
            return;
        }
        _virtualBgState[@"mode"] = mode;
        _virtualBgState[@"strength"] = @(strength);
        NSDictionary *cur = _sharedEffects.configuration;
        if (cur) {
            NSMutableDictionary *updated = [cur mutableCopy];
            updated[@"backgroundMode"] = mode;
            updated[@"virtualBgStrength"] = @(strength);
            [_sharedEffects setConfiguration:updated];
            [_sharedMetalEngine setConfiguration:updated];
        }
        result(nil);
    } else if ([@"setSticker" isEqualToString:call.method]) {
        if (![call.arguments isKindOfClass:[NSDictionary class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Expected sticker payload."
                                       details:nil]);
            return;
        }
        NSDictionary *args = (NSDictionary *)call.arguments;
        id rawSlot = args[@"slot"];
        NSInteger slot = -1;
        if (!parseStrictInteger(rawSlot, &slot)) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"slot must be a finite integer in [0, 3]."
                                       details:nil]);
            return;
        }
        if (slot < 0 || slot > 3) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"slot must be in [0, 3]."
                                       details:nil]);
            return;
        }
        id stickerObj = args[@"sticker"];
        if (stickerObj == nil || stickerObj == [NSNull null]) {
            [_stickers removeObjectForKey:@(slot)];
            [_sharedMetalEngine setStickerAtSlot:(int)slot
                                         enabled:NO
                                          anchor:0
                                         texture:nil
                                           scale:1.0f
                                         offsetX:0.0f
                                         offsetY:0.0f
                                     rotationRad:0.0f
                                         opacity:0.0f
                                   textureAspect:1.0f
                                     triggerRule:0];
        } else if ([stickerObj isKindOfClass:[NSDictionary class]]) {
            NSDictionary *stickerDict = [(NSDictionary *)stickerObj copy];
            id rawEnabled = stickerDict[@"enabled"];
            if (rawEnabled != nil &&
                (![rawEnabled isKindOfClass:[NSNumber class]] ||
                 CFGetTypeID((__bridge CFTypeRef)rawEnabled) != CFBooleanGetTypeID())) {
                result([FlutterError errorWithCode:@"invalid_args"
                                           message:@"sticker.enabled must be a boolean."
                                           details:nil]);
                return;
            }
            BOOL enabled = rawEnabled ? [(NSNumber *)rawEnabled boolValue] : YES;
            if (!enabled) {
                _stickers[@(slot)] = stickerDict;
                [_sharedMetalEngine setStickerAtSlot:(int)slot
                                             enabled:NO
                                              anchor:0
                                             texture:nil
                                               scale:1.0f
                                             offsetX:0.0f
                                             offsetY:0.0f
                                         rotationRad:0.0f
                                             opacity:0.0f
                                       textureAspect:1.0f
                                         triggerRule:0];
            } else {
                id rawScale = stickerDict[@"scale"];
                id rawOpacity = stickerDict[@"opacity"];
                id rawAspect = stickerDict[@"textureAspect"];
                if ((rawScale && (!isStrictNumber(rawScale) || [rawScale doubleValue] <= 0.0 || [rawScale doubleValue] > 4.0)) ||
                    (rawOpacity && (!isStrictNumber(rawOpacity) || [rawOpacity doubleValue] < 0.0 || [rawOpacity doubleValue] > 1.0)) ||
                    (rawAspect && (!isStrictNumber(rawAspect) || [rawAspect doubleValue] <= 0.0 || [rawAspect doubleValue] > 16.0))) {
                    result([FlutterError errorWithCode:@"invalid_args"
                                               message:@"Invalid sticker scale, opacity, or textureAspect."
                                               details:nil]);
                    return;
                }
                result([FlutterError errorWithCode:@"unsupported_texture_handle"
                                           message:@"iOS Metal backend requires an MTLTexture via FLTLiveBeautyMetalEngine.setStickerAtSlot:."
                                           details:nil]);
                return;
            }
        } else {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"sticker must be a dictionary or null."
                                       details:nil]);
            return;
        }
        result(nil);
    } else if ([@"clearStickers" isEqualToString:call.method]) {
        [_stickers removeAllObjects];
        [_sharedMetalEngine clearStickers];
        result(nil);
    } else if ([@"getPerfStats" isEqualToString:call.method]) {
        NSDictionary<NSString *, NSNumber *> *live = [_sharedMetalEngine statsDictionary];
        if (live.count > 0) {
            result(live);
        } else {
            result(@{
                @"lastFrameMs": @0.0,
                @"emaFrameMs": @0.0,
                @"fps": @0.0,
                @"loadLevel": @0,
                @"facePresence": @0.0,
                @"hairShown": @0.0,
                @"activePassesMask": @0,
                @"frameCount": @0,
                @"activeFaces": @0,
                @"resolvedTier": @2,
            });
        }
    } else if ([@"dispose" isEqualToString:call.method]) {
        _sharedEffects = nil;
        _sharedMetalEngine = nil;
        [_stickers removeAllObjects];
        [_virtualBgState removeAllObjects];
        [_pipelineOptions removeAllObjects];
        _lastConfigMaxFaces = nil;
        _lastConfigBgBlur = nil;
        _lastConfigVbgPreset = nil;
        _lastConfigVbgStrength = nil;
        result(nil);
    } else {
        result(FlutterMethodNotImplemented);
    }
}

@end
