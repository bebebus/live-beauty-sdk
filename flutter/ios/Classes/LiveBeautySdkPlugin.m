#import "LiveBeautySdkPlugin.h"
#import <CoreFoundation/CoreFoundation.h>
#import <math.h>

static FLTVideoEffects *_sharedEffects = nil;
static FLTLiveBeautyMetalEngine *_sharedMetalEngine = nil;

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
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _pipelineOptions = [@{@"maxFaces": @1, @"frameDelayFrames": @0} mutableCopy];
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

- (FlutterError *)onListenWithArguments:(id)arguments eventSink:(FlutterEventSink)events {
    _eventSink = events;
    return nil;
}

- (FlutterError *)onCancelWithArguments:(id)arguments {
    _eventSink = nil;
    return nil;
}

- (void)emitEvent:(NSDictionary *)payload {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (self->_eventSink) {
            self->_eventSink(payload);
        }
    });
}

- (FLTVideoEffects *)ensureEffects {
    if (!_sharedEffects) {
        __weak typeof(self) weakSelf = self;
        _sharedEffects = [[FLTVideoEffects alloc] initWithFailure:^{
            [weakSelf emitEvent:@{@"type": @"engineFailed"}];
        } faceFailure:^{
            [weakSelf emitEvent:@{@"type": @"faceTrackingFailed"}];
        }];
    }
    if (!_sharedMetalEngine) {
        FLTLiveBeautyMetalEngine *metal = [[FLTLiveBeautyMetalEngine alloc] init];
        if (metal.isReady) {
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
    if (_pipelineOptions[@"maxFaces"] && !merged[@"maxFaces"]) {
        merged[@"maxFaces"] = _pipelineOptions[@"maxFaces"];
    }
    if (_pipelineOptions[@"frameDelayFrames"] && !merged[@"frameDelayFrames"]) {
        merged[@"frameDelayFrames"] = _pipelineOptions[@"frameDelayFrames"];
    }
    if (_virtualBgState[@"mode"] && !merged[@"backgroundMode"]) {
        merged[@"backgroundMode"] = _virtualBgState[@"mode"];
    }
    if (_virtualBgState[@"strength"] && !merged[@"virtualBgStrength"]) {
        merged[@"virtualBgStrength"] = _virtualBgState[@"strength"];
    }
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
        NSString *mode = [args[@"mode"] isKindOfClass:[NSString class]] ? args[@"mode"] : @"none";
        if (!isValidVirtualBgMode(mode)) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Unsupported virtual background mode."
                                       details:nil]);
            return;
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
        if ([stickerObj isKindOfClass:[NSDictionary class]]) {
            NSDictionary *stickerDict = [(NSDictionary *)stickerObj copy];
            _stickers[@(slot)] = stickerDict;
            id rawEnabled = stickerDict[@"enabled"];
            if ([rawEnabled isKindOfClass:[NSNumber class]] && ![(NSNumber *)rawEnabled boolValue]) {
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
            }
        } else {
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
            });
        }
    } else if ([@"dispose" isEqualToString:call.method]) {
        _sharedEffects = nil;
        _sharedMetalEngine = nil;
        [_stickers removeAllObjects];
        [_virtualBgState removeAllObjects];
        _pipelineOptions[@"maxFaces"] = @1;
        _pipelineOptions[@"frameDelayFrames"] = @0;
        result(nil);
    } else {
        result(FlutterMethodNotImplemented);
    }
}

@end
