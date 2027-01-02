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

@interface RCTBridge : NSObject
@property (nonatomic) NSURL *bundleURL;
@end

@interface RCTModuleRegistry : NSObject
@property (nonatomic) id networking;
- (id)moduleForName:(const char *)name;
@end

@protocol RCTBridgeModule <NSObject>
@optional
@property (nonatomic) RCTModuleRegistry *moduleRegistry;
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

extern NSString *const RCTContentDidAppearNotification;
UIApplication *RCTSharedApplication(void);
void RCTFatal(NSError *error);
typedef void (^RCTFatalHandler)(NSError *error);
void RCTSetFatalHandler(RCTFatalHandler fatalHandler);
RCTFatalHandler RCTGetFatalHandler(void);

typedef NS_ENUM(NSInteger, RCTLogLevel) { RCTLogLevelError = 3, RCTLogLevelFatal = 4 };
typedef NS_ENUM(NSInteger, RCTLogSource) { RCTLogSourceNative = 1 };
typedef void (^RCTLogFunction)(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message);
RCTLogFunction RCTGetLogFunction(void);
void RCTAddLogFunction(RCTLogFunction logFunction);
void RCTTriggerReloadCommandListeners(NSString *reason);

@protocol RCTURLRequestDelegate <NSObject>
- (void)URLRequest:(id)requestToken didSendDataWithProgress:(int64_t)bytesSent;
- (void)URLRequest:(id)requestToken didReceiveResponse:(NSURLResponse *)response;
- (void)URLRequest:(id)requestToken didReceiveData:(NSData *)data;
- (void)URLRequest:(id)requestToken didCompleteWithError:(NSError *)error;
@end

@protocol RCTURLRequestHandler <NSObject>
- (id)sendRequest:(NSURLRequest *)request withDelegate:(id<RCTURLRequestDelegate>)delegate;
@end

@interface RCTHTTPRequestHandler : NSObject <RCTURLRequestHandler, NSURLSessionDataDelegate>
- (void)invalidate;
@end
