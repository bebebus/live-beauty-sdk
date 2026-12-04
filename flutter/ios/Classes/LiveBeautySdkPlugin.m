#import "LiveBeautySdkPlugin.h"

static FLTVideoEffects *_sharedEffects = nil;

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
        result(nil);
    } else if ([@"setPipelineOptions" isEqualToString:call.method]) {
        if (![call.arguments isKindOfClass:[NSDictionary class]]) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"Expected options dictionary."
                                       details:nil]);
            return;
        }
        NSDictionary *opts = (NSDictionary *)call.arguments;
        NSInteger maxFaces = [opts[@"maxFaces"] isKindOfClass:[NSNumber class]] ? [opts[@"maxFaces"] integerValue] : 1;
        NSInteger delayFrames = [opts[@"frameDelayFrames"] isKindOfClass:[NSNumber class]] ? [opts[@"frameDelayFrames"] integerValue] : 0;
        maxFaces = MIN(MAX(maxFaces, 1), 2);
        delayFrames = MIN(MAX(delayFrames, 0), 4);
        _pipelineOptions[@"maxFaces"] = @(maxFaces);
        _pipelineOptions[@"frameDelayFrames"] = @(delayFrames);
        NSDictionary *cur = _sharedEffects.configuration;
        if (cur) {
            NSMutableDictionary *updated = [cur mutableCopy];
            updated[@"maxFaces"] = @(maxFaces);
            updated[@"frameDelayFrames"] = @(delayFrames);
            [_sharedEffects setConfiguration:updated];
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
        double strength = [args[@"strength"] isKindOfClass:[NSNumber class]] ? [args[@"strength"] doubleValue] : 1.0;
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
        NSInteger slot = [args[@"slot"] isKindOfClass:[NSNumber class]] ? [args[@"slot"] integerValue] : -1;
        if (slot < 0 || slot > 3) {
            result([FlutterError errorWithCode:@"invalid_args"
                                       message:@"slot must be in [0, 3]."
                                       details:nil]);
            return;
        }
        id stickerObj = args[@"sticker"];
        if ([stickerObj isKindOfClass:[NSDictionary class]]) {
            _stickers[@(slot)] = [(NSDictionary *)stickerObj copy];
        } else {
            [_stickers removeObjectForKey:@(slot)];
        }
        result(nil);
    } else if ([@"clearStickers" isEqualToString:call.method]) {
        [_stickers removeAllObjects];
        result(nil);
    } else if ([@"getPerfStats" isEqualToString:call.method]) {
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
    } else if ([@"dispose" isEqualToString:call.method]) {
        _sharedEffects = nil;
        [_stickers removeAllObjects];
        [_virtualBgState removeAllObjects];
        result(nil);
    } else {
        result(FlutterMethodNotImplemented);
    }
}

@end
