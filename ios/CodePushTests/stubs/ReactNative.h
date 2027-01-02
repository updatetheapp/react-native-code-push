// The parts of React Native that the library uses, so that it compiles without an app.
#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

typedef void (^RCTPromiseResolveBlock)(id result);
typedef void (^RCTPromiseRejectBlock)(NSString *code, NSString *message, NSError *error);

#define RCT_EXPORT_MODULE()
#define RCT_EXPORT_METHOD(method) - (void)method
#define RCT_ENUM_CONVERTER(...)

@interface RCTBundleManager : NSObject
@property (nonatomic) NSURL *bundleURL;
@end

// React Native will remove the bundleURL of the bridge and RCTRootView.h. Without them here, the library cannot use them.
@interface RCTBridge : NSObject
@end

@protocol RCTBridgeModule <NSObject>
@optional
@property (nonatomic) RCTBundleManager *bundleManager;
@property (nonatomic) dispatch_queue_t methodQueue;
@end

@interface RCTFrameUpdate : NSObject
@end

@protocol RCTFrameUpdateObserver <NSObject>
@property (nonatomic, copy) dispatch_block_t pauseCallback;
@property (nonatomic) BOOL paused;
@end

@interface RCTConvert : NSObject
@end

@interface RCTEventEmitter : NSObject <RCTBridgeModule>
@property (nonatomic) RCTBridge *bridge;
- (void)invalidate;
- (void)sendEventWithName:(NSString *)name body:(id)body;
@end

UIApplication *RCTSharedApplication(void);
void RCTFatal(NSError *error);
extern NSString *const RCTFatalExceptionName;
extern NSString *const RCTJSStackTraceKey;
NSString *RCTFormatError(NSString *message, NSArray<NSDictionary<NSString *, id> *> *stackTrace, NSUInteger maxMessageLength);
typedef void (^RCTFatalHandler)(NSError *error);
void RCTSetFatalHandler(RCTFatalHandler fatalHandler);
RCTFatalHandler RCTGetFatalHandler(void);

typedef NS_ENUM(NSInteger, RCTLogLevel) { RCTLogLevelError = 3, RCTLogLevelFatal = 4 };
typedef NS_ENUM(NSInteger, RCTLogSource) { RCTLogSourceNative = 1 };
typedef void (^RCTLogFunction)(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message);
RCTLogFunction RCTGetLogFunction(void);
void RCTAddLogFunction(RCTLogFunction logFunction);
void RCTTriggerReloadCommandListeners(NSString *reason);
