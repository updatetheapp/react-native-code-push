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

void RCTFatal(NSError *error)
{
    NSLog(@"RCTFatal: %@", error);
    abort();
}
