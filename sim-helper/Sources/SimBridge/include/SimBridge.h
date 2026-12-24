// Portions of this file are derived from facebook/idb (FBSimulatorControl), MIT License,
// Copyright (c) Meta Platforms, Inc. and affiliates. See sim-helper/THIRD_PARTY_NOTICES.

#import <Foundation/Foundation.h>
#import <IOSurface/IOSurface.h>
#import <CoreGraphics/CoreGraphics.h>
#import <xpc/xpc.h>

NS_ASSUME_NONNULL_BEGIN

/// Runs `block`, converting a raised Objective-C exception into an NSError.
BOOL TNDTry(NS_NOESCAPE void (^block)(void), NSError *_Nullable *_Nullable error);

/// One booted simulator, reached through CoreSimulator's private API.
@interface TNDSimulator : NSObject

/// Loads CoreSimulator from the given developer directory (e.g. `xcode-select -p`) and finds the device.
+ (nullable instancetype)simulatorWithUDID:(NSString *)udid
                              developerDir:(NSString *)developerDir
                                     error:(NSError *_Nullable *_Nullable)error;

@property (nonatomic, readonly) NSString *name;
@property (nonatomic, readonly) NSString *stateString;
@property (nonatomic, readonly) CGSize mainScreenSize;   // pixels
@property (nonatomic, readonly) float mainScreenScale;
@property (nonatomic, readonly) NSString *coreSimulatorVersion;

/// The screen IDs of the panels built into the device: two for a foldable, else one, or none when they are not known.
@property (nonatomic, readonly) NSArray<NSNumber *> *panelIDs;
/// The panel whose frames are delivered from the next start on; 0 for the main display.
@property (atomic) uint32_t screenID;

/// Calls `changed` when a panel other than `screenID` presents a frame.
- (BOOL)watchScreensOnQueue:(dispatch_queue_t)queue
                    changed:(void (^)(void))changed
                      error:(NSError *_Nullable *_Nullable)error;
- (void)stopWatchingScreens;

/// Starts delivering frames of the main display. `frame` is called once per presented frame with the
/// current framebuffer surface (which may change identity, e.g. after a display remount).
/// Returns NO if no display could be found.
- (BOOL)startFramesOnQueue:(dispatch_queue_t)queue
                     frame:(void (^)(IOSurfaceRef surface))frame
                     error:(NSError *_Nullable *_Nullable)error;
- (void)stopFrames;

/// Connects to a service in the simulator's bootstrap namespace as a host-to-guest XPC connection.
/// The connection is returned unresumed.
- (nullable xpc_connection_t)connectToService:(NSString *)service error:(NSError *_Nullable *_Nullable)error;

/// Sends a GraphicsServices device-orientation event to SpringBoard's PurpleWorkspacePort.
/// `orientation` uses the Purple encoding: 1 portrait, 2 upside down, 3 landscape right, 4 landscape left.
- (BOOL)sendPurpleOrientation:(uint32_t)orientation error:(NSError *_Nullable *_Nullable)error;

/// Sets the language whose layout the simulator reads hardware keys with, such as "fr". An app takes it when it
/// starts and keeps it until it ends.
- (BOOL)setKeyboardLanguage:(NSString *)language error:(NSError *_Nullable *_Nullable)error;

/// The frontmost app's accessibility elements as VoiceOver sees them, in tree order (through
/// AccessibilityPlatformTranslation, as idb does). Each dictionary has `role`, `roleDescription`,
/// `label`, `value`, `help`, `identifier`, `enabled`, `depth`, `actions` and `frame` (`x`, `y`,
/// `width`, `height` in screen points). Containers that expose no children (the iOS 26 tab bar)
/// are hit-tested to find what is inside them.
- (nullable NSArray<NSDictionary *> *)accessibilityElementsWithError:(NSError *_Nullable *_Nullable)error;

@end

NS_ASSUME_NONNULL_END
