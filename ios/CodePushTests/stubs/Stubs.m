#import "ReactNative.h"

NSString *const UIApplicationWillResignActiveNotification = @"UIApplicationWillResignActiveNotification";
NSString *const UIApplicationDidBecomeActiveNotification = @"UIApplicationDidBecomeActiveNotification";
NSString *const UIApplicationDidEnterBackgroundNotification = @"UIApplicationDidEnterBackgroundNotification";
NSString *const UIApplicationWillEnterForegroundNotification = @"UIApplicationWillEnterForegroundNotification";
NSString *const UISceneWillEnterForegroundNotification = @"UISceneWillEnterForegroundNotification";

NSString *const RCTContentDidAppearNotification = @"RCTContentDidAppearNotification";

@implementation UIApplication
@end

@implementation UIDevice
+ (UIDevice *)currentDevice { return [self new]; }
- (NSUUID *)identifierForVendor { return [NSUUID UUID]; }
@end

@implementation RCTBundleManager
@end

@implementation RCTBridge
@end

@implementation RCTModuleRegistry
- (id)moduleForName:(const char *)name { return strcmp(name, "Networking") ? nil : self.networking; }
@end

// One session for all requests of a handler, as in React Native.
@implementation RCTHTTPRequestHandler {
    NSURLSession *_session;
    NSMapTable *_delegates;
}
- (id)sendRequest:(NSURLRequest *)request withDelegate:(id<RCTURLRequestDelegate>)delegate
{
    @synchronized (self) {
        if (!_session && !_delegates) {
            NSURLSessionConfiguration *configuration = NSURLSessionConfiguration.defaultSessionConfiguration;
            configuration.protocolClasses = @[]; // Not the FakeServer.
            NSOperationQueue *queue = [NSOperationQueue new];
            queue.maxConcurrentOperationCount = 1;
            _session = [NSURLSession sessionWithConfiguration:configuration delegate:self delegateQueue:queue];
            _delegates = [NSMapTable strongToStrongObjectsMapTable];
        }
        NSURLSessionDataTask *task = [_session dataTaskWithRequest:request];
        [_delegates setObject:delegate forKey:task];
        [task resume];
        return task;
    }
}
- (void)invalidate
{
    @synchronized (self) {
        [_session invalidateAndCancel];
        _session = nil;
    }
}
- (id<RCTURLRequestDelegate>)delegateOf:(NSURLSessionTask *)task
{
    @synchronized (self) { return [_delegates objectForKey:task]; }
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveResponse:(NSURLResponse *)response completionHandler:(void (^)(NSURLSessionResponseDisposition))completionHandler
{
    [[self delegateOf:task] URLRequest:task didReceiveResponse:response];
    completionHandler(NSURLSessionResponseAllow);
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveData:(NSData *)data
{
    [[self delegateOf:task] URLRequest:task didReceiveData:data];
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error
{
    id<RCTURLRequestDelegate> delegate = [self delegateOf:task];
    @synchronized (self) { [_delegates removeObjectForKey:task]; }
    [delegate URLRequest:task didCompleteWithError:error];
}
@end

@implementation RCTFrameUpdate
@end

@implementation RCTConvert
@end

UIApplication *RCTSharedApplication(void)
{
    static UIApplication *application;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ application = [UIApplication new]; });
    return application;
}

static RCTLogFunction currentLogFunction = ^(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message) {};

RCTLogFunction RCTGetLogFunction(void)
{
    return currentLogFunction;
}

void RCTAddLogFunction(RCTLogFunction logFunction)
{
    RCTLogFunction existing = currentLogFunction;
    currentLogFunction = ^(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message) {
        existing(level, source, fileName, lineNumber, message);
        logFunction(level, source, fileName, lineNumber, message);
    };
}

static RCTFatalHandler currentFatalHandler;

void RCTSetFatalHandler(RCTFatalHandler fatalHandler)
{
    currentFatalHandler = fatalHandler;
}

RCTFatalHandler RCTGetFatalHandler(void)
{
    return currentFatalHandler;
}

void RCTFatal(NSError *error)
{
    NSLog(@"RCTFatal: %@", error);
    abort();
}
