// The parts of UIKit that the library uses, so that it compiles for the Mac.
#import <Foundation/Foundation.h>

typedef NS_ENUM(NSInteger, UIApplicationState) { UIApplicationStateActive, UIApplicationStateInactive, UIApplicationStateBackground };

@interface UIApplication : NSObject
@property (nonatomic) UIApplicationState applicationState;
@property (nonatomic, getter=isProtectedDataAvailable) BOOL protectedDataAvailable;
@end

@interface UIDevice : NSObject
@property (class, readonly) UIDevice *currentDevice;
@property (readonly) NSUUID *identifierForVendor;
@end

extern NSString *const UIApplicationWillResignActiveNotification;
extern NSString *const UIApplicationDidBecomeActiveNotification;
extern NSString *const UIApplicationDidEnterBackgroundNotification;
extern NSString *const UIApplicationWillEnterForegroundNotification;
extern NSString *const UISceneWillEnterForegroundNotification;
