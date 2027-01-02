#import "ReactNative.h"

NSString *const UIApplicationWillResignActiveNotification = @"UIApplicationWillResignActiveNotification";
NSString *const UIApplicationDidBecomeActiveNotification = @"UIApplicationDidBecomeActiveNotification";
NSString *const UIApplicationDidEnterBackgroundNotification = @"UIApplicationDidEnterBackgroundNotification";
NSString *const UIApplicationWillEnterForegroundNotification = @"UIApplicationWillEnterForegroundNotification";
NSString *const UISceneWillEnterForegroundNotification = @"UISceneWillEnterForegroundNotification";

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

@implementation RCTFrameUpdate
@end

@implementation RCTConvert
@end

UIApplication *RCTSharedApplication(void)
{
    static UIApplication *application;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ application = [UIApplication new]; application.protectedDataAvailable = YES; });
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

NSString *const RCTFatalExceptionName = @"RCTFatalException";
NSString *const RCTJSStackTraceKey = @"RCTJSStackTraceKey";

NSString *RCTFormatError(NSString *message, NSArray<NSDictionary<NSString *, id> *> *stackTrace, NSUInteger maxMessageLength)
{
    if (maxMessageLength > 0 && message.length > maxMessageLength) {
        message = [[message substringToIndex:maxMessageLength] stringByAppendingString:@"..."];
    }
    return [NSString stringWithFormat:@"%@, stack:\n%@", message, [stackTrace valueForKey:@"methodName"]];
}

// Like React Native: first the log, and only then the question for the handler.
void RCTFatal(NSError *error)
{
    currentLogFunction(RCTLogLevelFatal, RCTLogSourceNative, nil, nil, error.localizedDescription);
    RCTFatalHandler handler = currentFatalHandler;
    if (handler) {
        handler(error);
        return;
    }
    NSMutableDictionary *userInfo = [error.userInfo mutableCopy];
    userInfo[@"RCTUntruncatedMessageKey"] = RCTFormatError(error.localizedDescription, error.userInfo[RCTJSStackTraceKey], -1);
    @throw [[NSException alloc] initWithName:[NSString stringWithFormat:@"%@: %@", RCTFatalExceptionName, error.localizedDescription]
                                      reason:RCTFormatError(error.localizedDescription, error.userInfo[RCTJSStackTraceKey], 175)
                                    userInfo:userInfo];
}
