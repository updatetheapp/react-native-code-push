#if __has_include(<React/RCTAssert.h>)
#import <React/RCTAssert.h>
#import <React/RCTBridgeModule.h>
#import <React/RCTConvert.h>
#import <React/RCTEventDispatcher.h>
#import <React/RCTLog.h>
#import <React/RCTUtils.h>
#import <React/RCTReloadCommand.h>
#else // back compatibility for RN version < 0.40
#import "RCTAssert.h"
#import "RCTBridgeModule.h"
#import "RCTConvert.h"
#import "RCTEventDispatcher.h"
#import "RCTLog.h"
#import "RCTUtils.h"
#endif

#import "CodePush.h"
#import <objc/runtime.h>

@interface CodePush () <RCTBridgeModule>
@end

@implementation CodePush {
    BOOL _hasResumeListener;
    BOOL _isFirstRunAfterUpdate;
    int _minimumBackgroundDuration;
    NSDate *_lastResignedDate;
    CodePushInstallMode _installMode;
    NSTimer *_appSuspendTimer;

    BOOL _allowed;
    BOOL _restartInProgress;
    NSMutableArray *_restartQueue;
    // This bundle restarts the app to start an installed update.
    BOOL _isStartingPendingUpdate;

    // The first content is there, or a restart has waited long enough for it, see isFirstScreenStarting.
    BOOL _isStartOver;
    BOOL _isWaitLimited;
    BOOL _isInvalidated;
}

RCT_EXPORT_MODULE()

#pragma mark - Private constants

// By name, because React Native declares it in RCTRootView.h, and that one goes away with the Old Architecture.
static NSString *const ContentDidAppearNotification = @"RCTContentDidAppearNotification";

// These constants represent emitted events
static NSString *const DownloadProgressEvent = @"CodePushDownloadProgress";

// The network can report progress hundreds of times per second. JS gets at most one event per frame.
static const NSTimeInterval DownloadProgressInterval = 1.0 / 60;

// These constants represent valid deployment statuses
static NSString *const DeploymentFailed = @"DeploymentFailed";
static NSString *const DeploymentSucceeded = @"DeploymentSucceeded";

// These keys represent the names we use to store data in NSUserDefaults
static NSString *const FailedUpdatesKey = @"CODE_PUSH_FAILED_UPDATES";
static NSString *const PendingUpdateKey = @"CODE_PUSH_PENDING_UPDATE";
// The values that the JavaScript of the library saves, all under one key, so that no name can meet one of the keys above.
static NSString *const LibraryValuesKey = @"CODE_PUSH_LIBRARY_VALUES";
static const NSUInteger MaxLibraryKeyLength = 64;
static const NSUInteger MaxLibraryValueLength = 4096;
static const NSUInteger MaxLibraryValues = 50;

// These keys are already "namespaced" by the PendingUpdateKey, so
// their values don't need to be obfuscated to prevent collision with app data
static NSString *const PendingUpdateHashKey = @"hash";
static NSString *const PendingUpdateIsLoadingKey = @"isLoading";
static NSString *const PendingUpdateIsInterruptedKey = @"isInterrupted";
static NSString *const PendingUpdateHasFatalErrorKey = @"hasFatalError";
static NSString *const PendingUpdateHadAnyErrorKey = @"hadAnyError"; // Says only why, and decides nothing.
static NSString *const PendingUpdateHadOnlyErrorKey = @"hadOnlyError";
static NSString *const PendingUpdateHadOnlyErrorBeforeKey = @"hadOnlyErrorBefore";
static NSString *const PendingUpdateStartsKey = @"starts";
static NSString *const PendingUpdateConfirmedBeforeLoadingKey = @"confirmedBeforeLoading";
static NSString *const PendingUpdateReplacesKey = @"replaces";
static NSString *const PendingUpdateStartIdKey = @"startId";

// What happens during a start of the update is not written into its record, because this comes on other threads than the
// report of the update. Each of these has its own key with the id of the start, so no thread changes what another one
// wrote, and no lock is needed. What belongs to another start does not count, so nobody has to remove it. The first two
// have only the id, the third one says with the names from above if the user left.
static NSString *const StartWithHandledErrorKey = @"CODE_PUSH_START_WITH_HANDLED_ERROR";
static NSString *const StartWithFatalErrorKey = @"CODE_PUSH_START_WITH_FATAL_ERROR";
static NSString *const InterruptionOfStartKey = @"CODE_PUSH_INTERRUPTION_OF_START";

// iOS does not say why an app ended. When the app was not on the screen, it is not proven that the update is
// broken, so the update starts again. But an update that hangs looks the same, so there is a limit. It is not
// lower, because iOS can end an app in the background several times before the user opens it.
static const NSInteger MaxStartsWithoutReport = 5;

// For an update that had a fatal error and no first screen when the user left the app, two starts in a row, see
// observeFatalErrors. Starts in the background before them do not lower this.
static const NSInteger MaxStartsWithOnlyAnError = 2;

// These keys are used to inspect/augment the metadata
// that is associated with an update's package.
static NSString *const AppVersionKey = @"appVersion";
static NSString *const BinaryBundleDateKey = @"binaryDate";
static NSString *const PackageHashKey = @"packageHash";
static NSString *const PackageIsPendingKey = @"isPending";
// The library adds these to the metadata of a failed update.
static NSString *const FailureReasonKey = @"failureReason";
static NSString *const FailureTimeKey = @"failureTime";
static NSString *const FailureCountKey = @"failureCount";

#pragma mark - Static variables

static BOOL isRunningBinaryVersion = NO;
static BOOL needToReportRollback = NO;
static BOOL testConfigurationFlag = NO;

// The New Architecture creates this module only when the JavaScript asks for it. An update that
// crashes earlier would never be rolled back, so the start of a pending update is registered when
// its bundle is chosen. The module then only has to know that this is already done.
static BOOL isAppLaunch = YES;
static BOOL pendingUpdateStartIsRegistered = NO;

// The updates that were there at a restart without their files. In this launch they must not restart the app again.
static NSMutableSet *updatesWithoutFilesAfterRestart;

// How many reloads there were when a module took its start, to tell a second host from a reload.
static NSUInteger numberOfReloadsAtStart = NSNotFound;

// Whether React Native has shown content since the bundle was chosen the last time.
static BOOL contentDidAppear = NO;

// Whether the fatal handler of the app got an error since then.
static BOOL appHandledFatalError = NO;

// What React Native writes into the message of a fatal error that ends the screen. It writes the first one when the
// bundle did not run to its end, and the second one when React took the components away.
static NSString *const JavaScriptErrorMark = @"Unhandled JS Exception: ";
static NSString *const LoadErrorMark = @"[runtime not ready]: ";
static NSString *const ComponentErrorMark = @"This error is located at:";

// So long the app can still end, show something or report ready. If the bundle had registered the app before an
// error, newer versions of React Native can still show it, and another root view can show its content later.
static const NSTimeInterval WaitAfterFatalError = 3;

// The hash of the update whose error can have left an empty screen, until something is on the screen. Only used on the
// main thread.
static NSString *updateWithFatalError = nil;
static NSUInteger numberOfScreenChecks = 0;

// A reload by anyone makes an error before it meaningless.
static NSUInteger numberOfReloads = 0;

// So long a restart waits for the first content.
static const NSTimeInterval MaxWaitForFirstScreen = 5;

// After a reload, React Native can keep the old module for some time. It must not restart the new one.
static __weak CodePush *currentModule;

// The module of the bundle before the last reload, see isOldBundleRunning.
static __weak CodePush *moduleOfOldBundle;

// These values are used to save the NS bundle, name, extension and subdirectory
// for the JS bundle in the binary.
static NSBundle *bundleResourceBundle = nil;
static NSString *bundleResourceExtension = @"jsbundle";
static NSString *bundleResourceName = @"main";
static NSString *bundleResourceSubdirectory = nil;

// These keys represent the names we use to store information about the latest rollback
static NSString *const LatestRollbackInfoKey = @"LATEST_ROLLBACK_INFO";
static NSString *const LatestRollbackPackageHashKey = @"packageHash";
static NSString *const LatestRollbackTimeKey = @"time";
static NSString *const LatestRollbackCountKey = @"count";

+ (void)initialize
{
    [super initialize];
    if (self == [CodePush class]) {
        // Use the mainBundle by default.
        bundleResourceBundle = [NSBundle mainBundle];

        // Not in init: JS can ask for the module when the content is already there.
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(contentDidAppear)
                                                     name:ContentDidAppearNotification
                                                   object:nil];

        // By name, and not the reload command itself, because this only has to know that there was one.
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(reactNativeWillReload)
                                                     name:@"RCTTriggerReloadCommandNotification"
                                                   object:nil];

        // Both, because a restart can come between the two. Not in init either: after such a restart the new
        // bundle may not have asked for the module yet.
        for (NSString *name in @[UIApplicationWillResignActiveNotification, UIApplicationDidEnterBackgroundNotification]) {
            [[NSNotificationCenter defaultCenter] addObserver:self
                                                     selector:@selector(loadingUpdateWasInterrupted)
                                                         name:name
                                                       object:nil];
        }

        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(checkScreenAfterFatalError)
                                                     name:UIApplicationDidBecomeActiveNotification
                                                   object:nil];

        // An app with scenes is always in the background when the bundle is chosen, also when the user opens it. Its
        // scene enters the foreground right after that, before the JavaScript of an update runs. "Did become active"
        // comes more than 100 ms later, an update can crash before it. An app without scenes needs it.
        for (NSString *name in @[UISceneWillEnterForegroundNotification, UIApplicationDidBecomeActiveNotification]) {
            [[NSNotificationCenter defaultCenter] addObserver:self
                                                     selector:@selector(loadingUpdateIsOnScreen)
                                                         name:name
                                                       object:nil];
        }
    }
}

#pragma mark - Public Obj-C API

+ (NSURL *)binaryBundleURL
{
    return [bundleResourceBundle URLForResource:bundleResourceName
                                  withExtension:bundleResourceExtension
                                   subdirectory:bundleResourceSubdirectory];
}

+ (NSString *)bundleAssetsPath
{
    NSString *resourcePath = [bundleResourceBundle resourcePath];
    if (bundleResourceSubdirectory) {
        resourcePath = [resourcePath stringByAppendingPathComponent:bundleResourceSubdirectory];
    }

    return [resourcePath stringByAppendingPathComponent:[CodePushUpdateUtils assetsFolderName]];
}

+ (NSURL *)bundleURL
{
    return [self bundleURLForResource:bundleResourceName
                        withExtension:bundleResourceExtension
                         subdirectory:bundleResourceSubdirectory
                               bundle:bundleResourceBundle];
}

+ (NSURL *)bundleURLForResource:(NSString *)resourceName
{
    return [self bundleURLForResource:resourceName
                        withExtension:bundleResourceExtension
                         subdirectory:bundleResourceSubdirectory
                               bundle:bundleResourceBundle];
}

+ (NSURL *)bundleURLForResource:(NSString *)resourceName
                  withExtension:(NSString *)resourceExtension
{
    return [self bundleURLForResource:resourceName
                        withExtension:resourceExtension
                         subdirectory:bundleResourceSubdirectory
                               bundle:bundleResourceBundle];
}

+ (NSURL *)bundleURLForResource:(NSString *)resourceName
                  withExtension:(NSString *)resourceExtension
                   subdirectory:(NSString *)resourceSubdirectory
{
    return [self bundleURLForResource:resourceName
                        withExtension:resourceExtension
                         subdirectory:resourceSubdirectory
                               bundle:bundleResourceBundle];
}

+ (NSURL *)bundleURLForResource:(NSString *)resourceName
                  withExtension:(NSString *)resourceExtension
                   subdirectory:(NSString *)resourceSubdirectory
                         bundle:(NSBundle *)resourceBundle
{
    bundleResourceName = resourceName;
    bundleResourceExtension = resourceExtension;
    bundleResourceSubdirectory = resourceSubdirectory;
    bundleResourceBundle = resourceBundle;

    [self ensureBinaryBundleExists];

    contentDidAppear = NO;
    appHandledFatalError = NO;
    BOOL isFirstBundleOfLaunch = isAppLaunch;
    isAppLaunch = NO;
    if (isFirstBundleOfLaunch) {
        [self repairPendingUpdate];
        [CodePushPackage removeUnfinishedDownloads];
        [self removeFilesOfFailedUpdates];
        [self removeErrorsOfOtherUpdates];
    }

    NSString *logMessageFormat = @"Loading JS bundle from %@";

    NSError *error;
    NSString *packageFile = [CodePushPackage getCurrentPackageBundlePath:&error];
    NSURL *binaryBundleURL = [self binaryBundleURL];

    int openError = [CodePushPackage openErrorOfCurrentPackage];
    if (openError) {
        if ([self leaveUpdateWithoutFiles:openError isFirstBundleOfLaunch:isFirstBundleOfLaunch]) {
            return [self bundleURLForResource:resourceName
                                withExtension:resourceExtension
                                 subdirectory:resourceSubdirectory
                                       bundle:resourceBundle];
        }
        CPLog(@"The files of the installed update cannot be opened now: %s", strerror(openError));
        CPLog(logMessageFormat, binaryBundleURL);
        isRunningBinaryVersion = YES;
        return binaryBundleURL;
    }

    if (error || !packageFile) {
        if ([self isBrokenFileError:error]) {
            // Without this, the install of every later update fails too.
            CPLog(@"The files of the installed update are broken, removing all updates: %@", error);
            [self clearUpdates];
        }
        CPLog(logMessageFormat, binaryBundleURL);
        isRunningBinaryVersion = YES;
        return binaryBundleURL;
    }

    NSString *binaryAppVersion = [[CodePushConfig current] appVersion];
    NSDictionary *currentPackageMetadata = [CodePushPackage getCurrentPackage:&error];
    if (error || !currentPackageMetadata) {
        CPLog(logMessageFormat, binaryBundleURL);
        isRunningBinaryVersion = YES;
        return binaryBundleURL;
    }

    NSString *packageDate = [currentPackageMetadata objectForKey:BinaryBundleDateKey];
    NSString *packageAppVersion = [currentPackageMetadata objectForKey:AppVersionKey];

    if ([[CodePushUpdateUtils modifiedDateStringOfFileAtURL:binaryBundleURL] isEqualToString:packageDate] && ([CodePush isUsingTestConfiguration] ||[binaryAppVersion isEqualToString:packageAppVersion])) {
        if (isFirstBundleOfLaunch && ![self registerStartOfPendingUpdate]) {
            // The update was rolled back, so choose again.
            return [self bundleURLForResource:resourceName
                                withExtension:resourceExtension
                                 subdirectory:resourceSubdirectory
                                       bundle:resourceBundle];
        }

        // Return package file because it is newer than the app store binary's JS bundle
        NSURL *packageUrl = [[NSURL alloc] initFileURLWithPath:packageFile];
        CPLog(logMessageFormat, packageUrl);
        isRunningBinaryVersion = NO;
        return packageUrl;
    } else {
        BOOL isRelease = NO;
#ifndef DEBUG
        isRelease = YES;
#endif

        if (isRelease || ![binaryAppVersion isEqualToString:packageAppVersion]) {
            [CodePush clearUpdates];
        }

        CPLog(logMessageFormat, binaryBundleURL);
        isRunningBinaryVersion = YES;
        return binaryBundleURL;
    }
}

/*
 * Goes back to the version before, when files of the installed update are missing. The update is not broken, so the
 * phone can load it again. This returns NO if the files can come back, or if nothing could be changed.
 */
+ (BOOL)leaveUpdateWithoutFiles:(int)openError
          isFirstBundleOfLaunch:(BOOL)isFirstBundleOfLaunch
{
    // One look at a locked phone proves nothing.
    BOOL isMissing = (openError == ENOENT || openError == ENOTDIR) && RCTSharedApplication().isProtectedDataAvailable;
    NSString *packageHash = [CodePushPackage getCurrentPackageHash:nil];
    if (!isMissing || ![CodePushPackage rollbackPackage]) {
        return NO;
    }

    CPLog(@"Files of the installed update %@ are missing, going back to the version before.", packageHash);
    if (!isFirstBundleOfLaunch) {
        updatesWithoutFilesAfterRestart = updatesWithoutFilesAfterRestart ?: [NSMutableSet set];
        [updatesWithoutFilesAfterRestart addObject:packageHash];
    }
    [self removePendingUpdate];
    pendingUpdateStartIsRegistered = NO;
    return YES;
}

/*
 * This method returns YES if a file was read, but its content is not text or not JSON. A file that cannot
 * be read now, for example before the first unlock of the device, can be good.
 */
+ (BOOL)isBrokenFileError:(NSError *)error
{
    return [error.domain isEqualToString:NSCocoaErrorDomain] &&
        (error.code == NSPropertyListReadCorruptError || // The error of NSJSONSerialization.
         error.code == NSFileReadCorruptFileError ||
         error.code == NSFileReadInapplicableStringEncodingError);
}

+ (NSString *)getApplicationSupportDirectory
{
    NSString *applicationSupportDirectory = [NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, YES) objectAtIndex:0];
    return applicationSupportDirectory;
}

+ (void)overrideAppVersion:(NSString *)appVersion
{
    [CodePushConfig current].appVersion = appVersion;
}

+ (void)setDeploymentKey:(NSString *)deploymentKey
{
    [CodePushConfig current].deploymentKey = deploymentKey;
}

/*
 * WARNING: This cleans up all downloaded and pending updates.
 */
+ (void)clearUpdates
{
    [CodePushPackage clearUpdates];
    [self removePendingUpdate];
    [self removeFailedUpdates];
}

#pragma mark - Test-only methods

/*
 * This returns a boolean value indicating whether CodePush has
 * been set to run under a test configuration.
 */
+ (BOOL)isUsingTestConfiguration
{
    return testConfigurationFlag;
}

/*
 * This is used to enable an environment in which tests can be run.
 * Specifically, it flips a boolean flag that causes bundles to be
 * saved to a test folder and enables the ability to modify
 * installed bundles on the fly from JavaScript.
 */
+ (void)setUsingTestConfiguration:(BOOL)shouldUseTestConfiguration
{
    testConfigurationFlag = shouldUseTestConfiguration;
}

#pragma mark - Private API methods

@synthesize bundleManager = _bundleManager;
@synthesize methodQueue = _methodQueue;

/*
 * This method is used to clear updates that are installed
 * under a different app version and hence don't apply anymore,
 * during a debug run configuration and when the bridge is
 * running the JS bundle from the dev server.
 */
- (void)clearDebugUpdates
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if ([self.bundleManager.bundleURL.scheme hasPrefix:@"http"]) {
            NSError *error;
            NSString *binaryAppVersion = [[CodePushConfig current] appVersion];
            NSDictionary *currentPackageMetadata = [CodePushPackage getCurrentPackage:&error];
            if (currentPackageMetadata) {
                NSString *packageAppVersion = [currentPackageMetadata objectForKey:AppVersionKey];
                if (![binaryAppVersion isEqualToString:packageAppVersion]) {
                    [CodePush clearUpdates];
                }
            }
        }
    });
}

/*
 * This method is used by the React Native bridge to allow
 * our plugin to expose constants to the JS-side. In our case
 * we're simply exporting enum values so that the JS and Native
 * sides of the plugin can be in sync.
 */
- (NSDictionary *)constantsToExport
{
    // Export the values of the CodePushInstallMode and CodePushUpdateState
    // enums so that the script-side can easily stay in sync
    return @{
             @"codePushInstallModeOnNextRestart":@(CodePushInstallModeOnNextRestart),
             @"codePushInstallModeImmediate": @(CodePushInstallModeImmediate),
             @"codePushInstallModeOnNextResume": @(CodePushInstallModeOnNextResume),
             @"codePushInstallModeOnNextSuspend": @(CodePushInstallModeOnNextSuspend),

             @"codePushUpdateStateRunning": @(CodePushUpdateStateRunning),
             @"codePushUpdateStatePending": @(CodePushUpdateStatePending),
             @"codePushUpdateStateLatest": @(CodePushUpdateStateLatest)
            };
};

+ (BOOL)requiresMainQueueSetup
{
    return YES;
}

- (void)dealloc
{
    // Ensure the global resume handler is cleared, so that
    // this object isn't kept alive unnecessarily
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (void)dispatchDownloadProgressEvent:(long long)expectedContentLength
                        receivedBytes:(long long)receivedContentLength {
  // Notify the script-side about the progress
  [self sendEventWithName:DownloadProgressEvent
                     body:@{
                       @"totalBytes" : [NSNumber
                           numberWithLongLong:expectedContentLength],
                       @"receivedBytes" : [NSNumber
                           numberWithLongLong:receivedContentLength]
                     }];
}

/*
 * This method ensures that the app was packaged with a JS bundle
 * file, and if not, it throws the appropriate exception.
 */
+ (void)ensureBinaryBundleExists
{
    if (![self binaryBundleURL]) {
        NSString *errorMessage;

    #ifdef DEBUG
        #if TARGET_IPHONE_SIMULATOR
            errorMessage = @"React Native doesn't generate your app's JS bundle by default when deploying to the simulator. "
            "If you'd like to test CodePush using the simulator, you can do one of the following depending on your "
            "React Native version and/or preferred workflow:\n\n"

            "1. Update your AppDelegate.m file to load the JS bundle from the packager instead of from CodePush. "
            "You can still test your CodePush update experience using this workflow (Debug builds only).\n\n"

            "2. Force the JS bundle to be generated in simulator builds by adding 'export FORCE_BUNDLING=true' to the script under "
            "\"Build Phases\" > \"Bundle React Native code and images\" (React Native >=0.48 only).\n\n"

            "3. Force the JS bundle to be generated in simulator builds by removing the if block that echoes "
            "\"Skipping bundling for Simulator platform\" in the \"node_modules/react-native/packager/react-native-xcode.sh\" file (React Native <=0.47 only)\n\n"

            "4. Deploy a Release build to the simulator, which unlike Debug builds, will generate the JS bundle (React Native >=0.22.0 only).";
        #else
            errorMessage = [NSString stringWithFormat:@"The specified JS bundle file wasn't found within the app's binary. Is \"%@\" the correct file name?", [bundleResourceName stringByAppendingPathExtension:bundleResourceExtension]];
        #endif
    #else
        errorMessage = @"Something went wrong. Please verify if generated JS bundle is correct. ";
    #endif

        RCTFatal([CodePushErrorUtils errorWithMessage:errorMessage]);
    }
}

- (instancetype)init
{
    _allowed = YES;
    _restartInProgress = NO;
    _restartQueue = [NSMutableArray arrayWithCapacity:1];
    
    self = [super init];
    if (self) {
        currentModule = self;
        [self initializeUpdateAfterRestart];

        NSNotificationCenter *notificationCenter = [NSNotificationCenter defaultCenter];
        [notificationCenter addObserver:self
                               selector:@selector(firstScreenDidStart)
                                   name:ContentDidAppearNotification
                                 object:nil];

        // An update can be installed when the app is already in the background, so the time is needed before.
        [notificationCenter addObserver:self
                               selector:@selector(rememberResignTime)
                                   name:UIApplicationWillResignActiveNotification
                                 object:nil];
        if (RCTSharedApplication().applicationState == UIApplicationStateBackground) {
            [self rememberResignTime];
        }
    }

    return self;
}

- (void)invalidate
{
    _isInvalidated = YES;
    // Another reload came first. The new module must not get a restart that waited in this one.
    [_restartQueue removeAllObjects];
    // The timer keeps this module alive and would restart the app while the update starts.
    dispatch_async(dispatch_get_main_queue(), ^{
        [self->_appSuspendTimer invalidate];
        self->_appSuspendTimer = nil;
    });
    [super invalidate];
}

+ (void)contentDidAppear
{
    contentDidAppear = YES;
    dispatch_async(dispatch_get_main_queue(), ^{
        updateWithFatalError = nil;
    });
}

+ (void)reactNativeWillReload
{
    numberOfReloads++;
    moduleOfOldBundle = currentModule;
    numberOfScreenChecks++; // Ends a check that waits.
    dispatch_async(dispatch_get_main_queue(), ^{
        updateWithFatalError = nil;
    });
}

/*
 * After a reload, React Native lets the old bundle finish its queued work, and only then it invalidates the module.
 * So until then an error can be one of the old bundle.
 */
+ (BOOL)isOldBundleRunning
{
    CodePush *oldModule = moduleOfOldBundle;
    return oldModule && !oldModule->_isInvalidated;
}

/*
 * In the New Architecture, React Native starts the first screen on other queues after the JS bundle ran.
 * A reload at this moment takes away the instance that the start still uses, and the app crashes. React Native
 * does not tell when the start is over. The first content comes after it, but an app can also show nothing
 * for a long time, so there is a limit.
 */
- (BOOL)isFirstScreenStarting
{
    if (contentDidAppear || _isStartOver) {
        return NO;
    }

    // By name, because newer versions of React Native do not have the bridge of the Old Architecture. The object
    // that takes its place in the New Architecture is of another class.
    Class bridgeClass = NSClassFromString(@"RCTBridge");
    return !bridgeClass || ![object_getClass(super.bridge) isSubclassOfClass:bridgeClass];
}

// Counts from the restart, because the bundle can still run for a long time after it made this module.
- (void)limitWaitForFirstScreen
{
    if (_isWaitLimited) {
        return;
    }
    _isWaitLimited = YES;

    __weak CodePush *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(MaxWaitForFirstScreen * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [weakSelf firstScreenDidStart];
    });
}

- (void)firstScreenDidStart
{
    dispatch_async(_methodQueue ?: dispatch_get_main_queue(), ^{
        if (self != currentModule) {
            return;
        }
        self->_isStartOver = YES;
        if (self->_allowed && !self->_restartInProgress) {
            [self runNextQueuedRestart];
        }
    });
}

/*
 * The record of the pending update, together with what happened during its last start.
 */
+ (NSDictionary *)pendingUpdate
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *record = [preferences dictionaryForKey:PendingUpdateKey];
    NSString *startId = record[PendingUpdateStartIdKey];
    if (!startId) {
        return record;
    }

    NSMutableDictionary *pendingUpdate = [record mutableCopy];
    if ([startId isEqual:[preferences objectForKey:StartWithHandledErrorKey]]) {
        pendingUpdate[PendingUpdateHadAnyErrorKey] = @YES;
    }
    if ([startId isEqual:[preferences objectForKey:StartWithFatalErrorKey]]) {
        pendingUpdate[PendingUpdateHasFatalErrorKey] = @YES;
    }
    NSDictionary *interruption = [preferences dictionaryForKey:InterruptionOfStartKey];
    if ([startId isEqual:interruption[PendingUpdateStartIdKey]]) {
        [pendingUpdate addEntriesFromDictionary:interruption];
    }
    return pendingUpdate;
}

/*
 * This method is used when the app is started to either
 * initialize a pending update or rollback a faulty update
 * to the previous version.
 */
- (void)initializeUpdateAfterRestart
{
#ifdef DEBUG
    [self clearDebugUpdates];
#endif
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    // The bundle of the store also runs when the files of the update cannot be read now. Then the update does not start.
    if (pendingUpdate && !isRunningBinaryVersion) {
        _isFirstRunAfterUpdate = YES;
        // Without a reload since the last module, this one belongs to a second React Native host. The update did not
        // start again and did not crash.
        BOOL isSecondHost = [pendingUpdate[PendingUpdateIsLoadingKey] boolValue] && numberOfReloadsAtStart == numberOfReloads;
        if (isSecondHost) {
            CPLog(@"A second React Native instance started before the update called notifyAppReady. If the app should have only one, remove the RCTBridge that is left in its AppDelegate.");
        }
        if (!pendingUpdateStartIsRegistered && !isSecondHost) {
            if ([CodePush registerStartOfPendingUpdate]) {
                [self undoStartIfAnotherUpdateRuns:pendingUpdate];
            } else {
                [self loadBundle];
            }
        }
        pendingUpdateStartIsRegistered = NO;
        numberOfReloadsAtStart = numberOfReloads;
    }
}

/*
 * An app can give React Native a URL that it read once. Then a reload by someone else runs the old bundle again.
 * The bundle manager is not there in init, and an update can crash before it is, so the start is registered first.
 */
- (void)undoStartIfAnotherUpdateRuns:(NSDictionary *)recordBeforeStart
{
    dispatch_async(dispatch_get_main_queue(), ^{
        NSDictionary *pendingUpdate = [CodePush pendingUpdate];
        BOOL isStillTheSameUpdate = [pendingUpdate[PendingUpdateHashKey] isEqual:recordBeforeStart[PendingUpdateHashKey]];
        if (self == currentModule && isStillTheSameUpdate && [self isRunningAnotherUpdate]) {
            self->_isFirstRunAfterUpdate = NO;
            pendingUpdateStartIsRegistered = NO;
            [CodePush restorePendingUpdate:recordBeforeStart];
        }
    });
}

// NO when it is not known.
- (BOOL)isRunningAnotherUpdate
{
    NSURL *runningBundleURL = self.bundleManager.bundleURL;
    NSString *currentFolder = [CodePushPackage getCurrentPackageFolderPath:nil].stringByStandardizingPath;
    if (!runningBundleURL.isFileURL || !currentFolder) {
        return NO;
    }
    NSString *runningBundle = runningBundleURL.path.stringByStandardizingPath;
    NSString *folderOfUpdates = currentFolder.stringByDeletingLastPathComponent;
    return [runningBundle hasPrefix:[folderOfUpdates stringByAppendingString:@"/"]] &&
           ![runningBundle hasPrefix:[currentFolder stringByAppendingString:@"/"]];
}

/*
 * The record of a pending update is written before the update becomes the current package. If the app
 * ended between the two steps, the record belongs to a package that is not installed. Then the record
 * from before the install is right.
 */
+ (void)repairPendingUpdate
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    if (!pendingUpdate) {
        return;
    }

    NSError *error;
    NSString *currentHash = [CodePushPackage getCurrentPackageHash:&error];
    if (error || [currentHash isEqualToString:pendingUpdate[PendingUpdateHashKey]]) {
        return;
    }

    CPLog(@"The app was closed during the install of an update, the update is not installed.");
    NSDictionary *replacedUpdate = pendingUpdate[PendingUpdateReplacesKey];
    [self restorePendingUpdate:[currentHash isEqualToString:replacedUpdate[PendingUpdateHashKey]] ? replacedUpdate : nil];
}

/*
 * This method returns NO if there is no pending update, or if it must be rolled back. An update that ended on
 * the screen or had a fatal error is broken. Every other end only counts.
 */
+ (BOOL)canStartPendingUpdate
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    BOOL hadOnlyErrors = [pendingUpdate[PendingUpdateHadOnlyErrorKey] boolValue] && [pendingUpdate[PendingUpdateHadOnlyErrorBeforeKey] boolValue];
    NSInteger maxStarts = hadOnlyErrors ? MaxStartsWithOnlyAnError : MaxStartsWithoutReport;
    return pendingUpdate &&
        (![pendingUpdate[PendingUpdateIsLoadingKey] boolValue] ||
         ([pendingUpdate[PendingUpdateIsInterruptedKey] boolValue] &&
          ![pendingUpdate[PendingUpdateHasFatalErrorKey] boolValue] &&
          [pendingUpdate[PendingUpdateStartsKey] integerValue] < maxStarts));
}

/*
 * This method registers that the pending update, if there is one, starts now.
 * It returns NO if the update was broken at its last start and is rolled back.
 */
+ (BOOL)registerStartOfPendingUpdate
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSMutableDictionary *pendingUpdate = [[CodePush pendingUpdate] mutableCopy];
    if (!pendingUpdate) {
        return YES;
    }

    if ([pendingUpdate[PendingUpdateIsLoadingKey] boolValue]) {
        if (![self canStartPendingUpdate]) {
            // Pending update was initialized, but notifyApplicationReady was not called.
            // Therefore, deduce that it is a broken update and rollback.
            CPLog(@"Update did not finish loading the last time, rolling back to a previous version.");
            needToReportRollback = YES;
            [self rollbackPackage];
            return NO;
        }
        CPLog(@"The app was closed while the update was loading, trying the update again.");
    }

    [self observeFatalErrors];
    pendingUpdate[PendingUpdateHadOnlyErrorBeforeKey] = pendingUpdate[PendingUpdateHadOnlyErrorKey];
    [pendingUpdate removeObjectForKey:PendingUpdateHadOnlyErrorKey];
    [pendingUpdate removeObjectForKey:PendingUpdateHadAnyErrorKey];
    pendingUpdate[PendingUpdateStartIdKey] = [NSUUID UUID].UUIDString;
    pendingUpdate[PendingUpdateStartsKey] = @([pendingUpdate[PendingUpdateStartsKey] integerValue] + 1);
    // In the background iOS can end the app at any time, and no notification comes before it. So this start counts
    // as interrupted until the app is on the screen.
    pendingUpdate[PendingUpdateIsInterruptedKey] = @(RCTSharedApplication().applicationState == UIApplicationStateBackground);

    // Mark that we tried to initialize the new update, so that if it crashes,
    // we will know that we need to rollback when the app next starts.
    pendingUpdate[PendingUpdateIsLoadingKey] = @YES;
    [preferences setObject:pendingUpdate forKey:PendingUpdateKey];
    [preferences synchronize];
    pendingUpdateStartIsRegistered = YES;
    return YES;
}

/*
 * React Native logs a fatal error before it calls the error handler. So the handler of the app or of a crash
 * reporter is not touched. In the New Architecture the app can stay open after the error, with an empty screen.
 * Then the user closes it, and without this that would look like an end without a reason.
 *
 * An app with its own fatal handler can go on after the error, so there the error does not prove that the update
 * is broken. It only lowers the limit of starts, and only if the user left the app before the first screen.
 */
+ (void)observeFatalErrors
{
    // Someone can have set another log function since the last start.
    static RCTLogFunction functionWithObserver;
    if (functionWithObserver && RCTGetLogFunction() == functionWithObserver) {
        return;
    }

    RCTAddLogFunction(^(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message) {
        if (level != RCTLogLevelFatal) {
            return;
        }
        // The old bundle has run to its end, so an error while a bundle loads is always one of the new one.
        if ([self isOldBundleRunning] && ![message containsString:LoadErrorMark]) {
            CPLog(@"This error can be one of the bundle before the restart, so it does not count for the new update.");
            return;
        }
        BOOL isHandled = RCTGetFatalHandler() != nil;
        appHandledFatalError = appHandledFatalError || isHandled;
        [self loadingUpdateHadFatalError:isHandled];
        [self leaveUpdateIfErrorEndsTheScreen:message];
        if ([message hasPrefix:JavaScriptErrorMark]) {
            [self saveErrorOfLoadingUpdate];
        }
    });
    functionWithObserver = RCTGetLogFunction();
}

/*
 * For the option CodePushReportErrors. The log has no stack, only the error object has it. React Native gives that to
 * the fatal handler right after it logged the error, and it asks for the handler only then. So for this one call there
 * is a handler of our own. It puts the handler from before back, and then that one gets the error. Without one it does
 * what React Native does. So it does not matter when the app or a crash reporter sets its handler.
 */
+ (void)saveErrorOfLoadingUpdate
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    if (![CodePushConfig current].reportsErrors || isRunningBinaryVersion || ![pendingUpdate[PendingUpdateIsLoadingKey] boolValue]) {
        return;
    }

    RCTFatalHandler handlerBefore = RCTGetFatalHandler();
    RCTSetFatalHandler(^(NSError *error) {
        RCTSetFatalHandler(handlerBefore);
        @try {
            [CodePushTelemetryManager saveError:error ofUpdate:pendingUpdate[PendingUpdateHashKey]];
        } @catch (NSException *exception) {
            CPLog(@"The error of the update could not be saved: %@", exception);
        }

        if (handlerBefore) {
            handlerBefore(error);
            return;
        }
#ifndef DEBUG
        // The same as in RCTFatal.
        NSMutableDictionary *userInfo = [error.userInfo mutableCopy];
        userInfo[@"RCTUntruncatedMessageKey"] = RCTFormatError(error.localizedDescription, [self stackOfError:error], -1);
        @throw [[NSException alloc] initWithName:[NSString stringWithFormat:@"%@: %@", RCTFatalExceptionName, error.localizedDescription]
                                          reason:RCTFormatError(error.localizedDescription, [self stackOfError:error], 175)
                                        userInfo:userInfo];
#endif
    });
}

+ (NSArray *)stackOfError:(NSError *)error
{
    NSArray *stack = error.userInfo[RCTJSStackTraceKey];
    return [stack isKindOfClass:[NSArray class]] ? stack : nil;
}

+ (void)loadingUpdateHadFatalError:(BOOL)isHandled
{
    NSString *startId = [CodePush pendingUpdate][PendingUpdateStartIdKey];
    if (!startId) {
        return;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setObject:startId forKey:isHandled ? StartWithHandledErrorKey : StartWithFatalErrorKey];
    [preferences synchronize];
}

/*
 * In the New Architecture the app can stay open after a fatal error, and only the user could end the empty screen.
 * An error of another kind, for example in a timer, does not end the screen, so there the next start decides.
 */
+ (void)leaveUpdateIfErrorEndsTheScreen:(NSString *)message
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    if (![pendingUpdate[PendingUpdateIsLoadingKey] boolValue] ||
        (![message containsString:LoadErrorMark] && ![message containsString:ComponentErrorMark])) {
        return;
    }

    NSUInteger reloadsBefore = numberOfReloads;
    dispatch_async(dispatch_get_main_queue(), ^{
        // Only the first error starts the wait, otherwise one that comes again and again would never let it end.
        if (!contentDidAppear && !updateWithFatalError && numberOfReloads == reloadsBefore) {
            updateWithFatalError = pendingUpdate[PendingUpdateHashKey];
            [self checkScreenAfterFatalError];
        }
    });
}

/*
 * This also runs when the app becomes active, because there is no screen in the background. Then the whole wait starts
 * again, so that the content has the time to appear.
 */
+ (void)checkScreenAfterFatalError
{
    if (!updateWithFatalError) {
        return;
    }

    // Not at once: an app that ends in the middle of a rollback could lose the version before, and a crash
    // reporter needs time.
    NSUInteger number = ++numberOfScreenChecks;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(WaitAfterFatalError * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        if (number == numberOfScreenChecks) {
            [self leaveUpdateWithEmptyScreen];
        }
    });
}

/*
 * This does what the next start of the app would do, at most once in a launch.
 */
+ (void)leaveUpdateWithEmptyScreen
{
    static BOOL didLeaveUpdate = NO;
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    // In the background an app with scenes never has a screen.
    BOOL isScreenEmpty = !contentDidAppear && RCTSharedApplication().applicationState != UIApplicationStateBackground;
    BOOL isSameUpdate = updateWithFatalError && [updateWithFatalError isEqual:pendingUpdate[PendingUpdateHashKey]];
    if (didLeaveUpdate || !isScreenEmpty || !isSameUpdate || isRunningBinaryVersion || ![pendingUpdate[PendingUpdateIsLoadingKey] boolValue]) {
        return;
    }
    didLeaveUpdate = YES;

    CPLog(@"The update had a fatal error and shows nothing, loading the version before.");
    needToReportRollback = YES;
    [self rollbackPackage];
    // Without a module, React Native asks the app for the URL.
    currentModule.bundleManager.bundleURL = [self bundleURL];
    RCTTriggerReloadCommandListeners(@"react-native-code-push: The update had a fatal error");
}

/*
 * These methods remember if the user left the app while a new update
 * was loading, to tell an interrupted start from a crash of the update.
 */
+ (void)loadingUpdateWasInterrupted
{
    [self setLoadingUpdateInterrupted:YES];
}

+ (void)loadingUpdateIsOnScreen
{
    [self setLoadingUpdateInterrupted:NO];
}

// Only on the main thread.
+ (void)setLoadingUpdateInterrupted:(BOOL)isInterrupted
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    // The bundle of the store can run instead of it, when the files cannot be opened.
    if (isRunningBinaryVersion || !pendingUpdate[PendingUpdateStartIdKey] ||
        [pendingUpdate[PendingUpdateIsInterruptedKey] boolValue] == isInterrupted) {
        return;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setObject:@{
        PendingUpdateStartIdKey: pendingUpdate[PendingUpdateStartIdKey],
        PendingUpdateIsInterruptedKey: @(isInterrupted),
        PendingUpdateHadOnlyErrorKey: @(isInterrupted && appHandledFatalError && !contentDidAppear)
    } forKey:InterruptionOfStartKey];
    [preferences synchronize];
}

/*
 * This method is used to get information about the latest rollback.
 * This information will be used to decide whether the application
 * should ignore the update or not.
 */
+ (NSDictionary *)getLatestRollbackInfo
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *latestRollbackInfo = [preferences objectForKey:LatestRollbackInfoKey];
    return latestRollbackInfo;
}

/*
 * This method is used to save information about the latest rollback.
 * This information will be used to decide whether the application
 * should ignore the update or not.
 */
+ (void)setLatestRollbackInfo:(NSString*)packageHash
{
    if (packageHash == nil) {
        return;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSMutableDictionary *latestRollbackInfo = [preferences objectForKey:LatestRollbackInfoKey];
    if (latestRollbackInfo == nil) {
        latestRollbackInfo = [[NSMutableDictionary alloc] init];
    } else {
        latestRollbackInfo = [latestRollbackInfo mutableCopy];
    }

    int initialRollbackCount = [self getRollbackCountForPackage: packageHash fromLatestRollbackInfo: latestRollbackInfo];
    NSNumber *count = [NSNumber numberWithInt: initialRollbackCount + 1];
    NSNumber *currentTimeMillis = [NSNumber numberWithDouble: [[NSDate date] timeIntervalSince1970] * 1000];

    [latestRollbackInfo setValue:count forKey:LatestRollbackCountKey];
    [latestRollbackInfo setValue:currentTimeMillis forKey:LatestRollbackTimeKey];
    [latestRollbackInfo setValue:packageHash forKey:LatestRollbackPackageHashKey];

    [preferences setObject:latestRollbackInfo forKey:LatestRollbackInfoKey];
    [preferences synchronize];
}

/*
 * This method is used to get the count of rollback for the package
 * using the latest rollback information.
 */
+ (int)getRollbackCountForPackage:(NSString*) packageHash fromLatestRollbackInfo:(NSMutableDictionary*) latestRollbackInfo
{
    NSString *oldPackageHash = [latestRollbackInfo objectForKey:LatestRollbackPackageHashKey];
    if ([packageHash isEqualToString: oldPackageHash]) {
        NSNumber *oldCount = [latestRollbackInfo objectForKey:LatestRollbackCountKey];
        return [oldCount intValue];
    } else {
        return 0;
    }
}

/*
 * Versions of the library before 9.1.0 left the files of a refused update on the disk. Nobody else knows their names.
 */
+ (void)removeFilesOfFailedUpdates
{
    NSMutableArray *packageHashes = [NSMutableArray array];
    for (NSDictionary *failedPackage in [[NSUserDefaults standardUserDefaults] arrayForKey:FailedUpdatesKey]) {
        if ([failedPackage isKindOfClass:[NSDictionary class]] && failedPackage[PackageHashKey]) {
            [packageHashes addObject:failedPackage[PackageHashKey]];
        }
    }
    [CodePushPackage removeUnusedPackages:packageHashes];
}

/*
 * This method checks to see whether a specific package hash
 * has previously failed installation.
 */
+ (BOOL)isFailedHash:(NSString*)packageHash
{
    return [self failedUpdateWithHash:packageHash] != nil;
}

+ (NSDictionary *)failedUpdateWithHash:(NSString *)packageHash
{
    for (NSDictionary *failedPackage in [[NSUserDefaults standardUserDefaults] arrayForKey:FailedUpdatesKey]) {
        // Type check is needed for backwards compatibility, where we used to just store
        // the failed package hash instead of the metadata. This only impacts "dev"
        // scenarios, since in production we clear out old information whenever a new
        // binary is applied.
        if ([failedPackage isKindOfClass:[NSDictionary class]] && packageHash && [packageHash isEqualToString:failedPackage[PackageHashKey]]) {
            return failedPackage;
        }
    }
    return nil;
}

+ (NSString *)failureReasonOfUpdate:(NSString *)packageHash
{
    return [self failedUpdateWithHash:packageHash][FailureReasonKey];
}

/*
 * This method checks to see whether a specific package hash
 * represents a downloaded and installed update, that hasn't
 * been applied yet via an app restart.
 */
+ (BOOL)isPendingUpdate:(NSString*)packageHash
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];

    // If there is a pending update whose "state" isn't loading, then we consider it "pending".
    // Additionally, if a specific hash was provided, we ensure it matches that of the pending update.
    BOOL updateIsPending = pendingUpdate &&
                           [pendingUpdate[PendingUpdateIsLoadingKey] boolValue] == NO &&
                           (!packageHash || [pendingUpdate[PendingUpdateHashKey] isEqualToString:packageHash]);

    return updateIsPending;
}

/*
 * This method updates the React Native bridge's bundle URL
 * to point at the latest CodePush update, and then restarts
 * the bridge. This isn't meant to be called directly.
 */
- (void)loadBundle
{
    // This needs to be async dispatched because the bridge is not set on init
    // when the app first starts, therefore rollbacks will not take effect.
    dispatch_async(dispatch_get_main_queue(), ^{
        // If the current bundle URL is using http(s), then assume the dev
        // is debugging and therefore, shouldn't be redirected to a local
        // file (since Chrome wouldn't support it). Otherwise, update
        // the current bundle URL to point at the latest update
        if ([CodePush isUsingTestConfiguration] || ![self.bundleManager.bundleURL.scheme hasPrefix:@"http"]) {
            isAppLaunch = NO;
            // From here on the record belongs to the new bundle, and the old one still runs.
            moduleOfOldBundle = self;
            [CodePush registerStartOfPendingUpdate];

            // The bundle manager passes the URL to the bridge or, without a bridge, to the React host.
            self.bundleManager.bundleURL = [CodePush bundleURL];
        }

        RCTTriggerReloadCommandListeners(@"react-native-code-push: Restart");
    });
}

/*
 * This method is used when an update has failed installation
 * and the app needs to be rolled back to the previous bundle.
 * This method is automatically called when the rollback timer
 * expires without the app indicating whether the update succeeded,
 * and therefore, it shouldn't be called directly.
 */
+ (void)rollbackPackage
{
    NSError *error;
    NSDictionary *failedPackage = [CodePushPackage getCurrentPackage:&error];
    if (!failedPackage) {
        if (error) {
            CPLog(@"Error getting current update metadata during rollback: %@", error);
        } else {
            CPLog(@"Attempted to perform a rollback when there is no current update");
        }
    } else {
        // Write the current package's metadata to the "failed list"
        NSDictionary *pendingUpdate = [CodePush pendingUpdate];
        // The record knows only the last start, a saved error can be from one before. The report has that error in it.
        BOOL hadError = [pendingUpdate[PendingUpdateHadAnyErrorKey] boolValue] || [pendingUpdate[PendingUpdateHasFatalErrorKey] boolValue] ||
                        [CodePushTelemetryManager hasSavedError:failedPackage[PackageHashKey]];
        [self saveFailedUpdate:failedPackage failureReason:hadError ? CodePushFailureCrashed : CodePushFailureNoStart];
        [self setLatestRollbackInfo:failedPackage[PackageHashKey]];
        [CodePushTelemetryManager saveRollbackReport:failedPackage];
    }

    // Rollback to the previous version and de-register the new update
    [CodePushPackage rollbackPackage];
    [CodePush removePendingUpdate];
}

/*
 * When an update failed to apply, this method can be called
 * to store its hash so that it can be ignored on future
 * attempts to check the server for an update. The reason is that of the last
 * time. An entry of an earlier version has none, and counts as one failure.
 * It returns NO if the update is on the list already, or has no hash to remember it by.
 */
+ (BOOL)saveFailedUpdate:(NSDictionary *)failedPackage
           failureReason:(NSString *)failureReason
{
    NSString *packageHash = failedPackage[PackageHashKey];
    if (![packageHash isKindOfClass:[NSString class]]) {
        // The list is searched by hash, so there is nothing to remember. NSNull would stop the app here.
        return NO;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSMutableArray *failedUpdates = [NSMutableArray arrayWithArray:[preferences arrayForKey:FailedUpdatesKey]];
    NSDictionary *oldEntry = [self failedUpdateWithHash:packageHash];
    if (oldEntry) {
        [failedUpdates removeObject:oldEntry];
    }

    NSMutableDictionary *entry = [[CodePushPackage removeNullFields:failedPackage] mutableCopy];
    entry[FailureReasonKey] = failureReason;
    entry[FailureTimeKey] = @((long long)([[NSDate date] timeIntervalSince1970] * 1000));
    entry[FailureCountKey] = @((oldEntry ? MAX([oldEntry[FailureCountKey] integerValue], 1) : 0) + 1);
    [failedUpdates addObject:entry];
    [preferences setObject:failedUpdates forKey:FailedUpdatesKey];
    [preferences synchronize];
    return oldEntry == nil;
}

/*
 * This method is used to clear away failed updates in the event that
 * a new app store binary is installed.
 */
+ (void)removeFailedUpdates
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences removeObjectForKey:FailedUpdatesKey];
    [preferences synchronize];
}

/*
 * After notifyAppReady, JS does not see the waiting update as pending any more. Otherwise the next sync would
 * return UPDATE_INSTALLED again, and an app can reload on that. A restart and the rollback still use the record.
 */
+ (void)hidePendingUpdate
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSMutableDictionary *pendingUpdate = [[CodePush pendingUpdate] mutableCopy];
    pendingUpdate[PendingUpdateConfirmedBeforeLoadingKey] = @YES;
    [preferences setObject:pendingUpdate forKey:PendingUpdateKey];
    [preferences synchronize];
}

+ (BOOL)isPendingUpdateHidden
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    return [pendingUpdate[PendingUpdateConfirmedBeforeLoadingKey] boolValue];
}

/*
 * This method is used to register the fact that a pending
 * update succeeded and therefore can be removed.
 */
+ (void)removePendingUpdate
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences removeObjectForKey:PendingUpdateKey];
    [preferences synchronize];
    [CodePushTelemetryManager removeErrorsOfUpdatesExcept:nil];
}

// An error belongs to the update that is installed, or to a report that is not sent yet.
+ (void)removeErrorsOfOtherUpdates
{
    NSDictionary *pendingUpdate = [CodePush pendingUpdate];
    [CodePushTelemetryManager removeErrorsOfUpdatesExcept:pendingUpdate[PendingUpdateHashKey]];
}

+ (void)restorePendingUpdate:(NSDictionary *)pendingUpdate
{
    if (!pendingUpdate) {
        [self removePendingUpdate];
        return;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setObject:pendingUpdate forKey:PendingUpdateKey];
    [preferences synchronize];
}

/*
 * When an update is installed whose mode isn't IMMEDIATE, this method
 * can be called to store the pending update's metadata (e.g. packageHash)
 * so that it can be used when the actual update application occurs at a later point.
 */
- (void)savePendingUpdate:(NSString *)packageHash
                isLoading:(BOOL)isLoading
                 replaces:(NSDictionary *)replacedUpdate
{
    // Since we're not restarting, we need to store the fact that the update
    // was installed, but hasn't yet become "active".
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *pendingUpdate = [[NSDictionary alloc] initWithObjectsAndKeys:
                                   packageHash,PendingUpdateHashKey,
                                   [NSNumber numberWithBool:isLoading],PendingUpdateIsLoadingKey,
                                   replacedUpdate,PendingUpdateReplacesKey, nil];

    [preferences setObject:pendingUpdate forKey:PendingUpdateKey];
    [preferences synchronize];
}

- (NSArray<NSString *> *)supportedEvents {
    return @[DownloadProgressEvent];
}

// Determine how long the app was in the background
- (NSTimeInterval)getDurationInBackground
{
    NSTimeInterval duration = 0;
    if (_lastResignedDate) {
        duration = [[NSDate date] timeIntervalSinceDate:_lastResignedDate];
    }

    return duration;
}

#pragma mark - Application lifecycle event handlers

- (void)rememberResignTime
{
    // Save the current time so that when the app is later
    // resumed, we can detect how long it was in the background.
    _lastResignedDate = [NSDate date];
}

// These three handlers will only be registered when there is
// a resume-based update still pending installation.
- (void)applicationDidBecomeActive
{
    if (_installMode == CodePushInstallModeOnNextSuspend) {
        NSTimeInterval durationInBackground = [self getDurationInBackground];
        // We shouldn't use loadBundle in this case, because _appSuspendTimer will call loadBundleOnTick.
        // We should cancel timer for _appSuspendTimer because otherwise, we would call loadBundle two times.
        if (durationInBackground < _minimumBackgroundDuration) {
            [_appSuspendTimer invalidate];
            _appSuspendTimer = nil;
        }
    }
}

- (void)applicationWillEnterForeground
{
    if (_installMode == CodePushInstallModeOnNextResume) {
        NSTimeInterval durationInBackground = [self getDurationInBackground];
        if (durationInBackground >= _minimumBackgroundDuration) {
            [self restartAppInternal:NO];
        }
    }
}

- (void)applicationWillResignActive
{
    [self startSuspendTimerWithDelay:_minimumBackgroundDuration];
}

- (void)startSuspendTimerWithDelay:(NSTimeInterval)delay
{
    if (_installMode == CodePushInstallModeOnNextSuspend && [[self class] isPendingUpdate:nil]) {
        [_appSuspendTimer invalidate];
        _appSuspendTimer = [NSTimer scheduledTimerWithTimeInterval:delay
                                                         target:self
                                                       selector:@selector(loadBundleOnTick:)
                                                       userInfo:nil
                                                        repeats:NO];
    }
}

/*
 * The app can already be in the background when the update is installed. Then only the rest of the time is left.
 */
- (void)startSuspendTimerInBackground
{
    if (RCTSharedApplication().applicationState == UIApplicationStateBackground) {
        [self startSuspendTimerWithDelay:MAX(0, _minimumBackgroundDuration - [self getDurationInBackground])];
    }
}

-(void)loadBundleOnTick:(NSTimer *)timer {
    // Something else can reload the app before the timer fires. Then the update is already loading, and a
    // second restart would roll it back.
    [self restartAppInternal:YES];
}

#pragma mark - JavaScript-exported module methods (Public)

/*
 * This is native-side of the RemotePackage.download method
 */
RCT_EXPORT_METHOD(downloadUpdate:(NSDictionary*)updatePackage
                  notifyProgress:(BOOL)notifyProgress
                        resolver:(RCTPromiseResolveBlock)resolve
                        rejecter:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *mutableUpdatePackage = [updatePackage mutableCopy];
    NSURL *binaryBundleURL = [CodePush binaryBundleURL];
    if (binaryBundleURL != nil) {
        [mutableUpdatePackage setValue:[CodePushUpdateUtils modifiedDateStringOfFileAtURL:binaryBundleURL]
                                forKey:BinaryBundleDateKey];
    }

    // The time is measured here, because in the New Architecture React Native does not call a frame observer.
    // All callbacks run on the method queue.
    __block CFAbsoluteTime lastProgressTime = 0;
    __block dispatch_block_t waitingProgressEvent = nil;

    NSString * publicKey = [[CodePushConfig current] publicKey];

    [CodePushPackage
        downloadPackage:mutableUpdatePackage
        expectedBundleFileName:[bundleResourceName stringByAppendingPathExtension:bundleResourceExtension]
        publicKey:publicKey
        operationQueue:_methodQueue
        // The download is progressing forward
        progressCallback:^(long long expectedContentLength, long long receivedContentLength) {
            dispatch_block_t progressEvent = ^{
                [self dispatchDownloadProgressEvent:expectedContentLength receivedBytes:receivedContentLength];
            };
            CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
            BOOL isCompleted = expectedContentLength == receivedContentLength;
            // The clock of the device can be set back during a download.
            BOOL isNextFrame = fabs(now - lastProgressTime) >= DownloadProgressInterval;
            if (isCompleted || (notifyProgress && isNextFrame)) {
                lastProgressTime = now;
                waitingProgressEvent = nil;
                progressEvent();
            } else if (notifyProgress) {
                waitingProgressEvent = progressEvent;
            }
        }
        // The download completed
        doneCallback:^{
            // Without a known length no event is the completed one, so the last one can still wait.
            if (waitingProgressEvent) {
                waitingProgressEvent();
            }

            NSError *err;
            NSDictionary *newPackage = [CodePushPackage getPackage:mutableUpdatePackage[PackageHashKey] error:&err];

            if (err) {
                return reject([NSString stringWithFormat: @"%lu", (long)err.code], err.localizedDescription, err);
            }
            resolve(newPackage);
        }
        // The download failed
        failCallback:^(NSError *err) {
            if ([CodePushErrorUtils isCodePushError:err]) {
                if ([CodePush saveFailedUpdate:mutableUpdatePackage failureReason:[CodePushErrorUtils failureReasonOfError:err]]) {
                    // The next start reports it like a rollback, the only failure that the servers know.
                    [CodePushTelemetryManager saveRollbackReport:mutableUpdatePackage];
                }
            }
            reject([NSString stringWithFormat: @"%lu", (long)err.code], err.localizedDescription, err);
        }];
}

- (void)restartAppInternal:(BOOL)onlyIfUpdateIsPending
{
    if (_restartInProgress) {
        CPLog(@"Restart request queued until the current restart is completed.");
        [_restartQueue addObject:@(onlyIfUpdateIsPending)];
        return;
    } else if (!_allowed) {
        CPLog(@"Restart request queued until restarts are re-allowed.");
        [_restartQueue addObject:@(onlyIfUpdateIsPending)];
        return;
    } else if ([self isFirstScreenStarting]) {
        CPLog(@"Restart request queued until the first screen has started.");
        [_restartQueue addObject:@(onlyIfUpdateIsPending)];
        [self limitWaitForFirstScreen];
        return;
    }

    _restartInProgress = YES;
    BOOL isUpdatePending = [[self class] isPendingUpdate:nil];
    if (!onlyIfUpdateIsPending || isUpdatePending) {
        _isStartingPendingUpdate = isUpdatePending;
        [self loadBundle];
        CPLog(@"Restarting app.");
        return;
    }

    _restartInProgress = NO;
    [self runNextQueuedRestart];
}

- (void)runNextQueuedRestart
{
    if ([_restartQueue count] > 0) {
        BOOL buf = [_restartQueue.firstObject boolValue];
        [_restartQueue removeObjectAtIndex:0];
        [self restartAppInternal:buf];
    }
}

/*
 * This is the native side of the CodePush.getConfiguration method. It isn't
 * currently exposed via the "react-native-code-push" module, and is used
 * internally only by the CodePush.checkForUpdate method in order to get the
 * app version, as well as the deployment key that was configured in the Info.plist file.
 */
RCT_EXPORT_METHOD(getConfiguration:(RCTPromiseResolveBlock)resolve
                          rejecter:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *configuration = [[CodePushConfig current] configuration];
    NSError *error;
    if (isRunningBinaryVersion) {
        // isRunningBinaryVersion will not get set to "YES" if running against the packager.
        NSString *binaryHash = [CodePushUpdateUtils getHashForBinaryContents:[CodePush binaryBundleURL] error:&error];
        if (error) {
            CPLog(@"Error obtaining hash for binary contents: %@", error);
            resolve(configuration);
            return;
        }

        if (binaryHash == nil) {
            // The hash was not generated either due to a previous unknown error or the fact that
            // the React Native assets were not bundled in the binary (e.g. during dev/simulator)
            // builds.
            resolve(configuration);
            return;
        }

        NSMutableDictionary *mutableConfiguration = [configuration mutableCopy];
        [mutableConfiguration setObject:binaryHash forKey:PackageHashKey];
        resolve(mutableConfiguration);
        return;
    }

    resolve(configuration);
}

/*
 * This method is the native side of the CodePush.getUpdateMetadata method.
 */
RCT_EXPORT_METHOD(getUpdateMetadata:(CodePushUpdateState)updateState
                           resolver:(RCTPromiseResolveBlock)resolve
                           rejecter:(RCTPromiseRejectBlock)reject)
{
    NSError *error;
    NSMutableDictionary *package = [[CodePushPackage getCurrentPackage:&error] mutableCopy];

    if (error) {
        return reject([NSString stringWithFormat: @"%lu", (long)error.code], error.localizedDescription, error);
    } else if (package == nil) {
        // The app hasn't downloaded any CodePush updates yet,
        // so we simply return nil regardless if the user
        // wanted to retrieve the pending or running update.
        return resolve(nil);
    }

    // We have a CodePush update, so let's see if it's currently in a pending state.
    BOOL currentUpdateIsPending = [[self class] isPendingUpdate:[package objectForKey:PackageHashKey]] &&
                                  ![[self class] isPendingUpdateHidden];

    if (updateState == CodePushUpdateStatePending && !currentUpdateIsPending) {
        // The caller wanted a pending update
        // but there isn't currently one.
        resolve(nil);
    } else if (updateState == CodePushUpdateStateRunning && currentUpdateIsPending) {
        // The caller wants the running update, but the current
        // one is pending, so we need to grab the previous.
        resolve([CodePushPackage getPreviousPackage:&error]);
    } else {
        // The current package satisfies the request:
        // 1) Caller wanted a pending, and there is a pending update
        // 2) Caller wanted the running update, and there isn't a pending
        // 3) Caller wants the latest update, regardless if it's pending or not
        if (isRunningBinaryVersion) {
            // This only matters in Debug builds. Since we do not clear "outdated" updates,
            // we need to indicate to the JS side that somehow we have a current update on
            // disk that is not actually running.
            [package setObject:@(YES) forKey:@"_isDebugOnly"];
        }

        // Enable differentiating pending vs. non-pending updates
        [package setObject:@(currentUpdateIsPending) forKey:PackageIsPendingKey];
        resolve(package);
    }
}

/*
 * This method is the native side of the LocalPackage.install method.
 */
RCT_EXPORT_METHOD(installUpdate:(NSDictionary*)updatePackage
                    installMode:(CodePushInstallMode)installMode
      minimumBackgroundDuration:(int)minimumBackgroundDuration
                       resolver:(RCTPromiseResolveBlock)resolve
                       rejecter:(RCTPromiseRejectBlock)reject)
{
    if ([updatesWithoutFilesAfterRestart containsObject:updatePackage[PackageHashKey]]) {
        // Not a CodePush error, because the next launch can try it again.
        NSError *error = [NSError errorWithDomain:NSCocoaErrorDomain
                                             code:NSFileNoSuchFileError
                                         userInfo:@{ NSLocalizedDescriptionKey: @"The files of this update were missing after a restart, so it is not installed again before the next launch." }];
        [CodePushPackage removeUnusedPackages:@[updatePackage[PackageHashKey]]];
        reject([NSString stringWithFormat:@"%ld", (long)error.code], error.localizedDescription, error);
        return;
    }

    BOOL removePendingUpdate = [[self class] isPendingUpdate:nil];
    NSDictionary *replacedUpdate = [CodePush pendingUpdate];

    // The record comes first. Without it, an update that is broken would never be rolled back
    // if the app ends right after the update became the current package.
    [self savePendingUpdate:updatePackage[PackageHashKey]
                  isLoading:NO
                   replaces:replacedUpdate];

    NSError *error;
    [CodePushPackage installPackage:updatePackage
                removePendingUpdate:removePendingUpdate
                              error:&error];

    if (error) {
        [CodePush restorePendingUpdate:replacedUpdate];
        reject([NSString stringWithFormat: @"%lu", (long)error.code], error.localizedDescription, error);
    } else {
        [self savePendingUpdate:updatePackage[PackageHashKey]
                      isLoading:NO
                       replaces:nil];
        [[self class] removeErrorsOfOtherUpdates];

        _installMode = installMode;
        if (_installMode == CodePushInstallModeOnNextResume || _installMode == CodePushInstallModeOnNextSuspend) {
            _minimumBackgroundDuration = minimumBackgroundDuration;

            if (!_hasResumeListener) {
                // Ensure we do not add the listener twice.
                // Register for app resume notifications so that we
                // can check for pending updates which support "restart on resume"
                [[NSNotificationCenter defaultCenter] addObserver:self
                                                         selector:@selector(applicationDidBecomeActive)
                                                             name:UIApplicationDidBecomeActiveNotification
                                                           object:RCTSharedApplication()];
                                                           
                [[NSNotificationCenter defaultCenter] addObserver:self
                                                         selector:@selector(applicationWillEnterForeground)
                                                             name:UIApplicationWillEnterForegroundNotification
                                                           object:RCTSharedApplication()];

                [[NSNotificationCenter defaultCenter] addObserver:self
                                                         selector:@selector(applicationWillResignActive)
                                                             name:UIApplicationWillResignActiveNotification
                                                           object:RCTSharedApplication()];

                _hasResumeListener = YES;
            }
        }

        dispatch_async(dispatch_get_main_queue(), ^{
            // A timer of an earlier install must not restart the app, only the mode of the last install counts.
            [self->_appSuspendTimer invalidate];
            self->_appSuspendTimer = nil;
            [self startSuspendTimerInBackground];
        });

        // Signal to JS that the update has been applied.
        resolve(nil);
    }
}

/*
 * This method isn't publicly exposed via the "react-native-code-push"
 * module, and is only used internally to populate the RemotePackage.failedInstall property.
 */
RCT_EXPORT_METHOD(isFailedUpdate:(NSString *)packageHash
                         resolve:(RCTPromiseResolveBlock)resolve
                          reject:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *failedUpdate = [[self class] failedUpdateWithHash:packageHash];
    if (failedUpdate) {
        // JavaScript only says that the update was rolled back before, and that is not true for a refused one.
        NSDictionary *explanations = @{
            CodePushFailureNoSignature: @"it was refused, because it has no signature and this app has a public key",
            CodePushFailureWrongSignature: @"it was refused, because its signature does not fit the public key of this app",
            CodePushFailureWrongHash: @"it was refused, because its content is not the one that the server named",
            CodePushFailureNotAPackage: @"it was refused, because its content cannot be used",
            CodePushFailureCrashed: @"it was rolled back after a fatal JavaScript error",
            CodePushFailureNoStart: @"it was rolled back, because it ended before it reported ready" };
        NSString *explanation = explanations[failedUpdate[FailureReasonKey] ?: @""];
        CPLog(@"The update %@ failed before: %@.", failedUpdate[@"label"] ?: packageHash, explanation ?: @"an earlier version of the library did not save why");
    }
    resolve(@(failedUpdate != nil));
}

/*
 * Why and when an update failed the last time, and how often. It is null for an update that is not on the list of
 * failed updates. The reason and the time are null if an earlier version of the library wrote the entry. JavaScript must
 * check that this method and the next one exist, because it can run on an older native part.
 */
RCT_EXPORT_METHOD(getFailedUpdate:(NSString *)packageHash
                          resolve:(RCTPromiseResolveBlock)resolve
                           reject:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *failedUpdate = [[self class] failedUpdateWithHash:packageHash];
    resolve(!failedUpdate ? nil : @{
        @"reason": failedUpdate[FailureReasonKey] ?: [NSNull null],
        @"time": failedUpdate[FailureTimeKey] ?: [NSNull null],
        @"count": failedUpdate[FailureCountKey] ?: @1 });
}

/*
 * Takes an update off the list of failed updates, so that it can be installed again. The answer is NO if it is not on
 * the list, and for an update that was refused because of its signature: that one stays on the list.
 */
RCT_EXPORT_METHOD(clearFailedUpdate:(NSString *)packageHash
                            resolve:(RCTPromiseResolveBlock)resolve
                             reject:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *failedUpdate = [[self class] failedUpdateWithHash:packageHash];
    NSArray *reasonsThatStay = @[CodePushFailureNoSignature, CodePushFailureWrongSignature];
    if (!failedUpdate || [reasonsThatStay containsObject:failedUpdate[FailureReasonKey] ?: @""]) {
        resolve(@NO);
        return;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    while (failedUpdate) {
        // An update can be on the list more than once.
        NSMutableArray *failedUpdates = [[preferences arrayForKey:FailedUpdatesKey] mutableCopy];
        [failedUpdates removeObject:failedUpdate];
        [preferences setObject:failedUpdates forKey:FailedUpdatesKey];
        failedUpdate = [[self class] failedUpdateWithHash:packageHash];
    }
    [preferences synchronize];
    resolve(@YES);
}

/*
 * A small store for the JavaScript of the library, which a later version can use without new native code. A value of
 * null removes the key. The answer is NO, and nothing changes, if the key or the value is too long or if there are too
 * many keys. Native code never reads these values. JavaScript must check that this method and the next one exist.
 */
RCT_EXPORT_METHOD(setLibraryValue:(NSString *)key
                            value:(NSString *)value
                          resolve:(RCTPromiseResolveBlock)resolve
                           reject:(RCTPromiseRejectBlock)reject)
{
    if (key.length == 0 || key.length > MaxLibraryKeyLength || value.length > MaxLibraryValueLength) {
        resolve(@NO);
        return;
    }

    // During a restart there can be two modules.
    __block BOOL isSaved = YES;
    [CodePushPreferences changeObjectForKey:LibraryValuesKey by:^id(NSDictionary *oldValues) {
        NSMutableDictionary *values = [NSMutableDictionary dictionaryWithDictionary:oldValues];
        values[key] = value;
        isSaved = values.count <= MaxLibraryValues;
        return isSaved ? values : oldValues;
    }];
    resolve(@(isSaved));
}

RCT_EXPORT_METHOD(getLibraryValue:(NSString *)key
                          resolve:(RCTPromiseResolveBlock)resolve
                           reject:(RCTPromiseRejectBlock)reject)
{
    resolve(key ? [CodePushPreferences objectForKey:LibraryValuesKey][key] : nil);
}

RCT_EXPORT_METHOD(setLatestRollbackInfo:(NSString *)packageHash
                  resolve:(RCTPromiseResolveBlock)resolve
                  reject:(RCTPromiseRejectBlock)reject)
{
    // JS calls this for every attempt to send the report. A saved rollback was counted when it happened.
    if (![CodePushTelemetryManager hasSavedRollbackReport:packageHash]) {
        [[self class] setLatestRollbackInfo:packageHash];
    }
    resolve(nil);
}


RCT_EXPORT_METHOD(getLatestRollbackInfo:(RCTPromiseResolveBlock)resolve
                  rejecter:(RCTPromiseRejectBlock)reject)
{
    NSDictionary *latestRollbackInfo = [[self class] getLatestRollbackInfo];
    resolve(latestRollbackInfo);
}

/*
 * This method isn't publicly exposed via the "react-native-code-push"
 * module, and is only used internally to populate the LocalPackage.isFirstRun property.
 */
RCT_EXPORT_METHOD(isFirstRun:(NSString *)packageHash
                     resolve:(RCTPromiseResolveBlock)resolve
                    rejecter:(RCTPromiseRejectBlock)reject)
{
    NSError *error;
    BOOL isFirstRun = _isFirstRunAfterUpdate
                        && nil != packageHash
                        && [packageHash length] > 0
                        && [packageHash isEqualToString:[CodePushPackage getCurrentPackageHash:&error]];

    resolve(@(isFirstRun));
}

/*
 * This method is the native side of the CodePush.notifyApplicationReady() method.
 */
RCT_EXPORT_METHOD(notifyApplicationReady:(RCTPromiseResolveBlock)resolve
                                rejecter:(RCTPromiseRejectBlock)reject)
{
    // The restart runs on the main queue. Until this bundle is gone, it can still call this method, also when the
    // record already says that the update is loading.
    if (_isStartingPendingUpdate) {
        resolve(nil);
        return;
    }

    // If the installed update waits for the next restart, the bundle before it calls this. It cannot
    // confirm an update that did not run yet, because that would switch off the rollback for it. The bundle of the
    // store can never confirm an update.
    if (isRunningBinaryVersion || [CodePush isPendingUpdate:nil]) {
        [CodePush hidePendingUpdate];
    } else {
        [CodePush removePendingUpdate];
    }
    resolve(nil);
}

RCT_EXPORT_METHOD(allow:(RCTPromiseResolveBlock)resolve
                    rejecter:(RCTPromiseRejectBlock)reject)
{
    CPLog(@"Re-allowing restarts.");
    _allowed = YES;

    if ([_restartQueue count] > 0) {
        CPLog(@"Executing pending restart.");
        [self runNextQueuedRestart];
    }

    resolve(nil);
}

RCT_EXPORT_METHOD(clearPendingRestart:(RCTPromiseResolveBlock)resolve
                    rejecter:(RCTPromiseRejectBlock)reject)
{
    [_restartQueue removeAllObjects];
    resolve(nil);
}

RCT_EXPORT_METHOD(disallow:(RCTPromiseResolveBlock)resolve
                    rejecter:(RCTPromiseRejectBlock)reject)
{
    CPLog(@"Disallowing restarts.");
    _allowed = NO;
    resolve(nil);
}

/*
 * This method is the native side of the CodePush.restartApp() method.
 */
RCT_EXPORT_METHOD(restartApp:(BOOL)onlyIfUpdateIsPending
                     resolve:(RCTPromiseResolveBlock)resolve
                    rejecter:(RCTPromiseRejectBlock)reject)
{
    [self restartAppInternal:onlyIfUpdateIsPending];
    resolve(nil);
}

/*
 * This method clears CodePush's downloaded updates.
 * It is needed to switch to a different deployment if the current deployment is more recent.
 * Note: we don’t recommend to use this method in scenarios other than that (CodePush will call this method
 * automatically when needed in other cases) as it could lead to unpredictable behavior.
 */
RCT_EXPORT_METHOD(clearUpdates) {
    CPLog(@"Clearing updates.");
    [CodePush clearUpdates];
}

#pragma mark - JavaScript-exported module methods (Private)

/*
 * This method is the native side of the CodePush.downloadAndReplaceCurrentBundle()
 * method, which replaces the current bundle with the one downloaded from
 * removeBundleUrl. It is only to be used during tests and no-ops if the test
 * configuration flag is not set.
 */
RCT_EXPORT_METHOD(downloadAndReplaceCurrentBundle:(NSString *)remoteBundleUrl)
{
    if ([CodePush isUsingTestConfiguration]) {
        [CodePushPackage downloadAndReplaceCurrentBundle:remoteBundleUrl];
    }
}

/*
 * This method is checks if a new status update exists (new version was installed,
 * or an update failed) and return its details (version label, status).
 */
RCT_EXPORT_METHOD(getNewStatusReport:(RCTPromiseResolveBlock)resolve
                            rejecter:(RCTPromiseRejectBlock)reject)
{
    // The first run of an update is known only in this launch, so it comes before a rollback of an earlier launch.
    BOOL isRollbackFirst = needToReportRollback ||
                           (!_isFirstRunAfterUpdate && ![CodePushTelemetryManager didLastRollbackReportFail]);
    needToReportRollback = NO;

    NSDictionary *report = isRollbackFirst ? [CodePushTelemetryManager getSavedRollbackReport] : nil;
    report = report ?: [self getReportOfRunningVersion];
    resolve(report ?: [CodePushTelemetryManager getSavedRollbackReport]);
}

- (NSDictionary *)getReportOfRunningVersion
{
    if (_isFirstRunAfterUpdate) {
        NSError *error;
        // The installed package can be one that still waits for the restart. Then the one before it runs.
        NSDictionary *currentPackage = [CodePush isPendingUpdate:nil] ? [CodePushPackage getPreviousPackage:&error]
                                                                      : [CodePushPackage getCurrentPackage:&error];
        return !error && currentPackage ? [CodePushTelemetryManager getUpdateReport:currentPackage] : nil;
    }
    if (isRunningBinaryVersion) {
        return [CodePushTelemetryManager getBinaryUpdateReport:[[CodePushConfig current] appVersion]];
    }
    return [CodePushTelemetryManager getRetryStatusReport];
}

RCT_EXPORT_METHOD(recordStatusReported:(NSDictionary *)statusReport)
{
    [CodePushTelemetryManager recordStatusReported:statusReport];
    [self.class removeErrorsOfOtherUpdates];
}

RCT_EXPORT_METHOD(saveStatusReportForRetry:(NSDictionary *)statusReport)
{
    [CodePushTelemetryManager saveStatusReportForRetry:statusReport];
}

@end
