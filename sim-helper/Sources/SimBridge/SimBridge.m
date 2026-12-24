// Portions of this file are derived from facebook/idb (FBSimulatorControl), MIT License,
// Copyright (c) Meta Platforms, Inc. and affiliates. See sim-helper/THIRD_PARTY_NOTICES.

#import "SimBridge.h"
#import <dlfcn.h>

#pragma mark - Private API declarations

// The selectors below exist on CoreSimulator's private classes (and on the ROCK remote proxies they
// vend). They are declared on NSObject only so the compiler emits plain message sends.
@interface NSObject (TNDCoreSimulatorPrivate)
+ (id)sharedServiceContextForDeveloperDir:(NSString *)developerDir error:(NSError **)error;
- (id)defaultDeviceSetWithError:(NSError **)error;
- (NSArray *)devices;
- (NSUUID *)UDID;
- (NSString *)stateString;
- (unsigned long long)state;
- (id)io;
- (id)deviceType;
- (CGSize)mainScreenSize;
- (float)mainScreenScale;
- (unsigned int)lookup:(NSString *)service error:(NSError **)error;
- (BOOL)setKeyboardLanguage:(NSString *)language error:(NSError **)error;
- (id)ioPorts;
- (id)descriptor;
- (unsigned short)displayClass;
- (id)screenProperties;
- (unsigned int)screenID;
- (unsigned int)uiOrientation;
- (id)framebufferSurface;
- (id)ioSurface;
- (void)registerScreenCallbacksWithUUID:(NSUUID *)uuid
                          callbackQueue:(dispatch_queue_t)queue
                          frameCallback:(void (^)(void))frameCallback
                surfacesChangedCallback:(void (^)(id _Nullable, id _Nullable))surfacesChangedCallback
              propertiesChangedCallback:(void (^)(id))propertiesChangedCallback;
- (void)unregisterScreenCallbacksWithUUID:(NSUUID *)uuid;
- (void)registerCallbackWithUUID:(NSUUID *)uuid ioSurfacesChangeCallback:(void (^)(id _Nullable))callback;
- (void)registerCallbackWithUUID:(NSUUID *)uuid ioSurfaceChangeCallback:(void (^)(id _Nullable))callback;
- (void)registerCallbackWithUUID:(NSUUID *)uuid damageRectanglesCallback:(void (^)(NSArray *_Nullable))callback;
- (void)unregisterIOSurfacesChangeCallbackWithUUID:(NSUUID *)uuid;
- (void)unregisterIOSurfaceChangeCallbackWithUUID:(NSUUID *)uuid;
- (void)unregisterDamageRectanglesCallbackWithUUID:(NSUUID *)uuid;
@end

static NSString *const TNDErrorDomain = @"dev.dockside.simhelper";

static NSError *TNDError(NSString *message) {
    return [NSError errorWithDomain:TNDErrorDomain code:1 userInfo:@{NSLocalizedDescriptionKey: message}];
}

BOOL TNDTry(NS_NOESCAPE void (^block)(void), NSError **error) {
    @try {
        block();
        return YES;
    } @catch (NSException *exception) {
        if (error) {
            *error = TNDError([NSString stringWithFormat:@"%@: %@", exception.name, exception.reason ?: @""]);
        }
        return NO;
    }
}

static id TNDGuardedValue(id (^block)(void)) {
    @try {
        return block();
    } @catch (NSException *exception) {
        return nil;
    }
}

#pragma mark - TNDSimulator

@interface TNDSimulator ()
@property (nonatomic, strong) id device;
@property (nonatomic, strong, nullable) id display;
@property (nonatomic, strong, nullable) NSUUID *callbackToken;
/// What is watched by [watchScreensOnQueue:changed:error:], with the token of each.
@property (nonatomic, strong, nullable) NSArray<NSArray *> *watched;
@property (nonatomic, assign) BOOL usesScreenCallbacks;
@property (nonatomic, strong, nullable) dispatch_source_t pollTimer;
@property (nonatomic, readwrite) NSString *coreSimulatorVersion;
@end

@implementation TNDSimulator {
    IOSurfaceRef _currentSurface;
    NSLock *_surfaceLock;
}

+ (instancetype)simulatorWithUDID:(NSString *)udid developerDir:(NSString *)developerDir error:(NSError **)error {
    NSString *frameworkPath = @"/Library/Developer/PrivateFrameworks/CoreSimulator.framework";
    if (!dlopen([frameworkPath stringByAppendingPathComponent:@"CoreSimulator"].fileSystemRepresentation, RTLD_NOW | RTLD_GLOBAL)) {
        if (error) *error = TNDError([NSString stringWithFormat:@"Could not load CoreSimulator: %s", dlerror()]);
        return nil;
    }
    Class contextClass = NSClassFromString(@"SimServiceContext");
    if (!contextClass) {
        if (error) *error = TNDError(@"SimServiceContext is not available in this CoreSimulator");
        return nil;
    }

    __block id device = nil;
    __block NSError *innerError = nil;
    BOOL ok = TNDTry(^{
        NSError *e = nil;
        id context = [contextClass sharedServiceContextForDeveloperDir:developerDir error:&e];
        if (!context) { innerError = e ?: TNDError(@"No CoreSimulator service context"); return; }
        id deviceSet = [context defaultDeviceSetWithError:&e];
        if (!deviceSet) { innerError = e ?: TNDError(@"No default device set"); return; }
        for (id candidate in [deviceSet devices]) {
            if ([[[candidate UDID] UUIDString] caseInsensitiveCompare:udid] == NSOrderedSame) {
                device = candidate;
                break;
            }
        }
    }, error);
    if (!ok) return nil;
    if (innerError) {
        if (error) *error = innerError;
        return nil;
    }
    if (!device) {
        if (error) *error = TNDError([NSString stringWithFormat:@"No simulator with UDID %@", udid]);
        return nil;
    }

    TNDSimulator *simulator = [[TNDSimulator alloc] init];
    simulator.device = device;
    simulator->_surfaceLock = [[NSLock alloc] init];
    NSBundle *bundle = [NSBundle bundleWithPath:frameworkPath];
    simulator.coreSimulatorVersion = [bundle objectForInfoDictionaryKey:@"CFBundleVersion"] ?: @"unknown";
    return simulator;
}

- (void)dealloc {
    [self stopFrames];
    [self stopWatchingScreens];
    if (_currentSurface) CFRelease(_currentSurface);
}

- (NSString *)name {
    return TNDGuardedValue(^id { return [self.device valueForKey:@"name"]; }) ?: @"Simulator";
}

- (NSString *)stateString {
    return TNDGuardedValue(^id { return [self.device stateString]; }) ?: @"Unknown";
}

- (CGSize)mainScreenSize {
    __block CGSize size = CGSizeZero;
    TNDTry(^{ size = [[self.device deviceType] mainScreenSize]; }, nil);
    return size;
}

- (float)mainScreenScale {
    __block float scale = 0;
    TNDTry(^{ scale = [[self.device deviceType] mainScreenScale]; }, nil);
    return scale;
}

#pragma mark Panels

static uint32_t TNDScreenID(id display) {
    __block uint32_t number = 0;
    TNDTry(^{
        if ([display respondsToSelector:@selector(screenProperties)]) number = [[display screenProperties] screenID];
    }, nil);
    return number;
}

/// The IO port descriptors of the device's own displays (display class 0) that have a screen ID.
- (NSArray *)panels {
    NSMutableArray *found = [NSMutableArray array];
    TNDTry(^{
        for (id port in [[self.device io] ioPorts]) {
            id descriptor = [port descriptor];
            if (![descriptor respondsToSelector:@selector(framebufferSurface)] || ![descriptor respondsToSelector:@selector(state)]) continue;
            id state = TNDGuardedValue(^id { return [descriptor performSelector:@selector(state)]; });
            if (state && [state respondsToSelector:@selector(displayClass)] && [state displayClass] == 0 && TNDScreenID(descriptor) != 0) {
                [found addObject:descriptor];
            }
        }
    }, nil);
    return found;
}

- (NSArray<NSNumber *> *)panelIDs {
    NSMutableArray *ids = [NSMutableArray array];
    for (id panel in [self panels]) [ids addObject:@(TNDScreenID(panel))];
    return ids;
}

/// Whether a foldable shows its interface in landscape. Its apps then still give the frame they have in portrait as their own.
- (BOOL)foldableInLandscape {
    NSArray *panels = [self panels];
    if (panels.count < 2) return NO;
    __block unsigned int orientation = 0;
    TNDTry(^{ orientation = [[panels.firstObject screenProperties] uiOrientation]; }, nil);
    return orientation == 3 || orientation == 4;
}

- (BOOL)watchScreensOnQueue:(dispatch_queue_t)queue changed:(void (^)(void))changed error:(NSError **)error {
    [self stopWatchingScreens];
    NSMutableArray *watched = [NSMutableArray array];
    __weak TNDSimulator *weakSelf = self;
    for (id panel in [self panels]) {
        uint32_t number = TNDScreenID(panel);
        NSUUID *token = [NSUUID UUID];
        BOOL registered = TNDTry(^{
            [panel registerScreenCallbacksWithUUID:token
                                     callbackQueue:queue
                                     frameCallback:^{ if (weakSelf && weakSelf.screenID != number) changed(); }
                           surfacesChangedCallback:^(id framebuffer, id masked) {}
                         propertiesChangedCallback:^(id properties) {}];
        }, error);
        if (!registered) {
            self.watched = watched;
            [self stopWatchingScreens];
            return NO;
        }
        [watched addObject:@[panel, token]];
    }
    self.watched = watched;
    return YES;
}

- (void)stopWatchingScreens {
    for (NSArray *pair in self.watched) TNDTry(^{ [pair[0] unregisterScreenCallbacksWithUUID:pair[1]]; }, nil);
    self.watched = nil;
}

#pragma mark Frames

/// The IO port descriptor of the panel `screenID`, else of the main display: display class 0, or the first renderable display.
- (nullable id)findMainDisplay:(NSError **)error {
    uint32_t wanted = self.screenID;
    if (wanted != 0) {
        for (id panel in [self panels]) if (TNDScreenID(panel) == wanted) return panel;
    }
    __block id main = nil;
    __block id fallback = nil;
    BOOL ok = TNDTry(^{
        id io = [self.device io];
        for (id port in [io ioPorts]) {
            id descriptor = [port descriptor];
            if (![descriptor respondsToSelector:@selector(framebufferSurface)] &&
                ![descriptor respondsToSelector:@selector(ioSurface)]) {
                continue;
            }
            if ([descriptor respondsToSelector:@selector(state)]) {
                id state = TNDGuardedValue(^id { return [descriptor performSelector:@selector(state)]; });
                if (state && [state respondsToSelector:@selector(displayClass)] && [state displayClass] == 0) {
                    main = descriptor;
                    break;
                }
            }
            if (!fallback) fallback = descriptor;
        }
    }, error);
    if (!ok) return nil;
    id display = main ?: fallback;
    if (!display && error) *error = TNDError(@"The simulator has no display. Is it booted?");
    return display;
}

- (void)setSurface:(id _Nullable)surface {
    IOSurfaceRef ref = (__bridge IOSurfaceRef)surface;
    if (ref && CFGetTypeID(ref) != IOSurfaceGetTypeID()) ref = NULL;
    [_surfaceLock lock];
    if (ref != _currentSurface) {
        if (_currentSurface) CFRelease(_currentSurface);
        _currentSurface = ref ? (IOSurfaceRef)CFRetain(ref) : NULL;
    }
    [_surfaceLock unlock];
}

- (IOSurfaceRef _Nullable)copySurface {
    [_surfaceLock lock];
    IOSurfaceRef surface = _currentSurface ? (IOSurfaceRef)CFRetain(_currentSurface) : NULL;
    [_surfaceLock unlock];
    if (!surface) {
        id value = TNDGuardedValue(^id { return [self.display framebufferSurface]; })
            ?: TNDGuardedValue(^id { return [self.display ioSurface]; });
        [self setSurface:value];
        [_surfaceLock lock];
        surface = _currentSurface ? (IOSurfaceRef)CFRetain(_currentSurface) : NULL;
        [_surfaceLock unlock];
    }
    return surface;
}

- (BOOL)startFramesOnQueue:(dispatch_queue_t)queue frame:(void (^)(IOSurfaceRef))frame error:(NSError **)error {
    [self stopFrames];
    id display = [self findMainDisplay:error];
    if (!display) return NO;
    self.display = display;
    [self setSurface:nil];
    NSUUID *token = [NSUUID UUID];
    self.callbackToken = token;

    __weak TNDSimulator *weakSelf = self;
    void (^deliver)(void) = ^{
        TNDSimulator *strongSelf = weakSelf;
        if (!strongSelf) return;
        IOSurfaceRef surface = [strongSelf copySurface];
        if (!surface) return;
        frame(surface);
        CFRelease(surface);
    };

    // New-style SimScreen callbacks: a real per-present tick plus surface (re)mount notifications.
    if ([display respondsToSelector:@selector(registerScreenCallbacksWithUUID:callbackQueue:frameCallback:surfacesChangedCallback:propertiesChangedCallback:)]) {
        NSError *screenError = nil;
        BOOL registered = TNDTry(^{
            [display registerScreenCallbacksWithUUID:token
                                       callbackQueue:queue
                                       frameCallback:deliver
                             surfacesChangedCallback:^(id framebuffer, id masked) { if ([weakSelf.callbackToken isEqual:token]) [weakSelf setSurface:framebuffer]; }
                           propertiesChangedCallback:^(id properties) {}];
        }, &screenError);
        if (registered) {
            self.usesScreenCallbacks = YES;
            dispatch_async(queue, deliver);
            return YES;
        }
        TNDTry(^{ [display unregisterScreenCallbacksWithUUID:token]; }, nil);
    }

    // Old-style callbacks.
    void (^surfaceChanged)(id) = ^(id surface) { if ([weakSelf.callbackToken isEqual:token]) [weakSelf setSurface:surface]; };
    BOOL plural = TNDTry(^{ [display registerCallbackWithUUID:token ioSurfacesChangeCallback:surfaceChanged]; }, nil);
    BOOL singular = TNDTry(^{ [display registerCallbackWithUUID:token ioSurfaceChangeCallback:surfaceChanged]; }, nil);
    BOOL damage = (plural || singular) && TNDTry(^{
        [display registerCallbackWithUUID:token damageRectanglesCallback:^(NSArray *rects) { dispatch_async(queue, deliver); }];
    }, nil);
    if (damage) {
        dispatch_async(queue, deliver);
        return YES;
    }

    // Last resort: poll the surface at 30 Hz.
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue);
    dispatch_source_set_timer(timer, DISPATCH_TIME_NOW, NSEC_PER_SEC / 30, NSEC_PER_MSEC * 5);
    dispatch_source_set_event_handler(timer, deliver);
    dispatch_resume(timer);
    self.pollTimer = timer;
    return YES;
}

- (void)stopFrames {
    id display = self.display;
    NSUUID *token = self.callbackToken;
    if (display && token) {
        if (self.usesScreenCallbacks) {
            TNDTry(^{ [display unregisterScreenCallbacksWithUUID:token]; }, nil);
        }
        TNDTry(^{ [display unregisterIOSurfacesChangeCallbackWithUUID:token]; }, nil);
        TNDTry(^{ [display unregisterIOSurfaceChangeCallbackWithUUID:token]; }, nil);
        TNDTry(^{ [display unregisterDamageRectanglesCallbackWithUUID:token]; }, nil);
    }
    if (self.pollTimer) {
        dispatch_source_cancel(self.pollTimer);
        self.pollTimer = nil;
    }
    self.callbackToken = nil;
    self.usesScreenCallbacks = NO;
}

#pragma mark XPC

typedef xpc_object_t (*TNDEndpointFromPort)(mach_port_t, uint64_t, uint64_t);
typedef xpc_connection_t (*TNDConnectionFromEndpoint)(xpc_object_t);
typedef void (*TNDEnableSim2Host)(xpc_connection_t);

- (xpc_connection_t)connectToService:(NSString *)service error:(NSError **)error {
    TNDEndpointFromPort endpointFromPort = (TNDEndpointFromPort)dlsym(RTLD_DEFAULT, "xpc_endpoint_create_mach_port_4sim");
    TNDConnectionFromEndpoint connectionFromEndpoint = (TNDConnectionFromEndpoint)dlsym(RTLD_DEFAULT, "xpc_connection_create_from_endpoint");
    TNDEnableSim2Host enableSim2Host = (TNDEnableSim2Host)dlsym(RTLD_DEFAULT, "xpc_connection_enable_sim2host_4sim");
    if (!endpointFromPort || !connectionFromEndpoint || !enableSim2Host) {
        if (error) *error = TNDError(@"The XPC simulator bridging symbols are not available on this macOS");
        return nil;
    }
    __block unsigned int port = MACH_PORT_NULL;
    __block NSError *lookupError = nil;
    if (!TNDTry(^{ port = [self.device lookup:service error:&lookupError]; }, error)) return nil;
    if (port == MACH_PORT_NULL) {
        if (error) *error = lookupError ?: TNDError([NSString stringWithFormat:@"Service %@ not found in the simulator", service]);
        return nil;
    }
    xpc_object_t endpoint = endpointFromPort(port, 0, 0);
    if (!endpoint) {
        if (error) *error = TNDError(@"Could not create an XPC endpoint for the service");
        return nil;
    }
    xpc_connection_t connection = connectionFromEndpoint(endpoint);
    if (!connection) {
        if (error) *error = TNDError(@"Could not create an XPC connection for the service");
        return nil;
    }
    enableSim2Host(connection);
    return connection;
}

#pragma mark Purple (GraphicsServices) events

static void TNDWriteUInt32(uint8_t *buffer, size_t offset, uint32_t value) {
    memcpy(buffer + offset, &value, sizeof(value)); // little-endian host
}

- (BOOL)setKeyboardLanguage:(NSString *)language error:(NSError **)error {
    __block BOOL ok = NO;
    __block NSError *refused = nil;
    if (!TNDTry(^{ ok = [self.device setKeyboardLanguage:language error:&refused]; }, error)) return NO;
    if (!ok && error) *error = refused ?: TNDError(@"The simulator did not take the keyboard language");
    return ok;
}

- (BOOL)sendPurpleOrientation:(uint32_t)orientation error:(NSError **)error {
    __block unsigned int port = MACH_PORT_NULL;
    __block NSError *lookupError = nil;
    if (!TNDTry(^{ port = [self.device lookup:@"PurpleWorkspacePort" error:&lookupError]; }, error)) return NO;
    if (port == MACH_PORT_NULL) {
        if (error) *error = lookupError ?: TNDError(@"PurpleWorkspacePort is unavailable");
        return NO;
    }
    // A 108-byte mach message carrying a GSEvent (type 50, device orientation changed, host flag).
    uint8_t buffer[112] = {0};
    TNDWriteUInt32(buffer, 0x00, 0x13);          // msgh_bits = MACH_MSG_TYPE_COPY_SEND
    TNDWriteUInt32(buffer, 0x04, 108);           // msgh_size
    TNDWriteUInt32(buffer, 0x08, port);          // msgh_remote_port
    TNDWriteUInt32(buffer, 0x14, 0x7B);          // msgh_id
    TNDWriteUInt32(buffer, 0x18, 50 | 0x20000);  // GSEvent type | host flag
    TNDWriteUInt32(buffer, 0x48, 4);             // record info size
    TNDWriteUInt32(buffer, 0x4C, orientation);
    mach_msg_header_t *header = (mach_msg_header_t *)buffer;
    kern_return_t result = mach_msg(header, MACH_SEND_MSG | MACH_SEND_TIMEOUT, header->msgh_size, 0, MACH_PORT_NULL, 2000, MACH_PORT_NULL);
    if (result != KERN_SUCCESS) {
        if (error) *error = TNDError([NSString stringWithFormat:@"mach_msg to PurpleWorkspacePort failed: %d", result]);
        return NO;
    }
    return YES;
}

@end


// MARK: - Accessibility (derived from idb's FBSimulatorAccessibilityCommands, MIT)

@interface NSObject (TNDAccessibilityPrivate)
- (void)sendAccessibilityRequestAsync:(id)request completionQueue:(dispatch_queue_t)queue completionHandler:(void (^)(id response))handler;
+ (id)emptyResponse;
+ (id)sharedInstance;
- (void)setBridgeTokenDelegate:(id)delegate;
- (void)setSupportsDelegateTokens:(BOOL)supports;
- (id)frontmostApplicationWithDisplayId:(unsigned int)displayId bridgeDelegateToken:(NSString *)token;
- (id)objectAtPoint:(CGPoint)point displayId:(unsigned int)displayId bridgeDelegateToken:(NSString *)token;
- (void)setBridgeDelegateToken:(NSString *)token;
- (id)macPlatformElementFromTranslation:(id)translation;
- (id)translation;
- (CGRect)accessibilityFrame;
- (NSString *)accessibilityRole;
- (NSString *)accessibilityRoleDescription;
- (NSString *)accessibilityLabel;
- (id)accessibilityValue;
- (NSString *)accessibilityHelp;
- (NSString *)accessibilityIdentifier;
- (BOOL)isAccessibilityEnabled;
- (BOOL)isAccessibilitySelected;
- (NSArray *)accessibilityChildren;
- (NSArray *)accessibilityCustomActions;
- (NSString *)name;
@end

/// Answers the translator's requests by forwarding them to the simulator.
@interface TNDAccessibilityDelegate : NSObject
@property (nonatomic, strong) id device;
@end

@implementation TNDAccessibilityDelegate
- (id)accessibilityTranslationDelegateBridgeCallbackWithToken:(NSString *)token {
    id device = self.device;
    return ^id(id request) {
        __block id response = nil;
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        [device sendAccessibilityRequestAsync:request
                              completionQueue:dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0)
                            completionHandler:^(id r) {
                                response = r;
                                dispatch_semaphore_signal(done);
                            }];
        dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
        return response ?: [NSClassFromString(@"AXPTranslatorResponse") emptyResponse];
    };
}
- (CGRect)accessibilityTranslationConvertPlatformFrameToSystem:(CGRect)rect withToken:(NSString *)token { return rect; }
- (id)accessibilityTranslationRootParentWithToken:(NSString *)token { return nil; }
@end

static NSString *TNDString(id value) {
    if (!value || value == [NSNull null]) return @"";
    return [value isKindOfClass:[NSString class]] ? value : [value description];
}

@implementation TNDSimulator (Accessibility)

- (NSArray<NSDictionary *> *)accessibilityElementsWithError:(NSError **)error {
    static void *framework = NULL;
    if (!framework) {
        framework = dlopen("/System/Library/PrivateFrameworks/AccessibilityPlatformTranslation.framework/AccessibilityPlatformTranslation", RTLD_NOW);
    }
    Class translatorClass = NSClassFromString(@"AXPTranslator");
    if (!framework || !translatorClass) {
        if (error) *error = TNDError(@"AccessibilityPlatformTranslation is not available");
        return nil;
    }
    NSMutableArray<NSDictionary *> *elements = [NSMutableArray array];
    __block NSError *inner = nil;
    BOOL landscape = [self foldableInLandscape];
    BOOL ok = TNDTry(^{
        TNDAccessibilityDelegate *delegate = [[TNDAccessibilityDelegate alloc] init];
        delegate.device = self.device;
        id translator = [translatorClass sharedInstance];
        [translator setBridgeTokenDelegate:delegate];
        [translator setSupportsDelegateTokens:YES];
        NSString *token = [[NSUUID UUID] UUIDString];
        id translation = [translator frontmostApplicationWithDisplayId:0 bridgeDelegateToken:token];
        if (!translation) { inner = TNDError(@"No frontmost application"); return; }
        [translation setBridgeDelegateToken:token];
        id root = [translator macPlatformElementFromTranslation:translation];
        NSMutableSet<NSString *> *seen = [NSMutableSet set];

        __block void (^add)(id, NSInteger);
        void (^__block __weak weakAdd)(id, NSInteger);
        add = ^(id element, NSInteger depth) {
            if (!element || depth > 60 || elements.count > 2000) return;
            [[element translation] setBridgeDelegateToken:token];
            CGRect frame = [element accessibilityFrame];
            if (landscape && depth == 0 && frame.size.width < frame.size.height) frame.size = CGSizeMake(frame.size.height, frame.size.width);
            NSString *role = TNDString([element accessibilityRole]);
            NSString *label = TNDString([element accessibilityLabel]);
            NSString *key = [NSString stringWithFormat:@"%@|%@|%.0f,%.0f,%.0f,%.0f", role, label, frame.origin.x, frame.origin.y, frame.size.width, frame.size.height];
            if ([seen containsObject:key]) return;
            [seen addObject:key];
            NSMutableArray *actions = [NSMutableArray array];
            for (id action in [element accessibilityCustomActions] ?: @[]) [actions addObject:TNDString([action name])];
            [elements addObject:@{
                @"role": role,
                @"roleDescription": TNDString([element accessibilityRoleDescription]),
                @"label": label,
                @"value": TNDString([element accessibilityValue]),
                @"help": TNDString([element accessibilityHelp]),
                @"identifier": TNDString([element accessibilityIdentifier]),
                @"enabled": @([element isAccessibilityEnabled]),
                @"selected": @((BOOL)([element respondsToSelector:@selector(isAccessibilitySelected)] && [element isAccessibilitySelected])),
                @"depth": @(depth),
                @"actions": actions,
                @"frame": @{@"x": @(frame.origin.x), @"y": @(frame.origin.y), @"width": @(frame.size.width), @"height": @(frame.size.height)},
            }];
            NSArray *children = [element accessibilityChildren];
            void (^recurse)(id, NSInteger) = weakAdd;
            if (children.count > 0) {
                for (id child in children) recurse(child, depth + 1);
            } else if ([role isEqualToString:@"AXGroup"] && frame.size.width >= 44 && frame.size.height >= 30) {
                // A container that exposes no children: hit-test points across it.
                for (CGFloat y = frame.origin.y + 8; y < CGRectGetMaxY(frame); y += 16) {
                    for (CGFloat x = frame.origin.x + 16; x < CGRectGetMaxX(frame); x += 32) {
                        id hit = [translator objectAtPoint:CGPointMake(x, y) displayId:0 bridgeDelegateToken:token];
                        if (!hit) continue;
                        [hit setBridgeDelegateToken:token];
                        id found = [translator macPlatformElementFromTranslation:hit];
                        [[found translation] setBridgeDelegateToken:token];
                        CGRect f = [found accessibilityFrame];
                        // Only what lies inside this container (not an overlay on top of it).
                        if (CGRectContainsPoint(CGRectInset(frame, -2, -2), CGPointMake(CGRectGetMidX(f), CGRectGetMidY(f))) && !CGRectEqualToRect(f, frame)) {
                            recurse(found, depth + 1);
                        }
                    }
                }
            }
        };
        weakAdd = add;
        add(root, 0);
    }, error);
    if (!ok) return nil;
    if (inner) {
        if (error) *error = inner;
        return nil;
    }
    return elements;
}

@end
