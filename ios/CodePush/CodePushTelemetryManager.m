#import "CodePush.h"

static NSString *const AppVersionKey = @"appVersion";
static NSString *const DeploymentFailed = @"DeploymentFailed";
static NSString *const DeploymentKeyKey = @"deploymentKey";
static NSString *const DeploymentSucceeded = @"DeploymentSucceeded";
static NSString *const LabelKey = @"label";
static NSString *const LastDeploymentReportKey = @"CODE_PUSH_LAST_DEPLOYMENT_REPORT";
static NSString *const PackageKey = @"package";
static NSString *const PreviousDeploymentKeyKey = @"previousDeploymentKey";
static NSString *const PreviousLabelOrAppVersionKey = @"previousLabelOrAppVersion";
static NSString *const RetryDeploymentReportKey = @"CODE_PUSH_RETRY_DEPLOYMENT_REPORT";
static NSString *const StatusKey = @"status";

// The packages whose rollback the server does not know yet, in the order of the reports. A list, because a second update can
// be rolled back before the first report arrives.
static NSString *const UnreportedRollbacksKey = @"CODE_PUSH_UNREPORTED_ROLLBACKS";
static NSString *const PackageHashKey = @"packageHash";

// The server can refuse the report of a rollback for ever. After a failed attempt the other reports go first,
// and after one of those failed, the rollback goes first again.
static NSString *const LastRollbackReportFailedKey = @"CODE_PUSH_LAST_ROLLBACK_REPORT_FAILED";

// The hashes of the rollbacks whose report JS sends at the moment. It is not saved: if the app ends
// before the server answers, the next launch sends the report again.
static NSMutableSet<NSString *> *rollbackReportsOnTheWay;

@implementation CodePushTelemetryManager

+ (NSDictionary *)getBinaryUpdateReport:(NSString *)appVersion
{
    NSString *previousStatusReportIdentifier = [self getPreviousStatusReportIdentifier];
    if (previousStatusReportIdentifier == nil) {
        [self clearRetryStatusReport];
        return @{ AppVersionKey: appVersion };
    } else if (![previousStatusReportIdentifier isEqualToString:appVersion]) {
        if ([self isStatusReportIdentifierCodePushLabel:previousStatusReportIdentifier]) {
            NSString *previousDeploymentKey = [self getDeploymentKeyFromStatusReportIdentifier:previousStatusReportIdentifier];
            NSString *previousLabel = [self getVersionLabelFromStatusReportIdentifier:previousStatusReportIdentifier];
            [self clearRetryStatusReport];
            return @{
                      AppVersionKey: appVersion,
                      PreviousDeploymentKeyKey: previousDeploymentKey,
                      PreviousLabelOrAppVersionKey: previousLabel
                    };
        } else {
            [self clearRetryStatusReport];
            // Previous status report was with a binary app version.
            return @{
                      AppVersionKey: appVersion,
                      PreviousLabelOrAppVersionKey: previousStatusReportIdentifier
                    };
        }
    }

    return nil;
}

+ (NSDictionary *)getRetryStatusReport
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSDictionary *retryStatusReport = [preferences objectForKey:RetryDeploymentReportKey];
    if (retryStatusReport) {
        [self clearRetryStatusReport];
        return retryStatusReport;
    } else {
        return nil;
    }
}

+ (NSDictionary *)getRollbackReport:(NSDictionary *)lastFailedPackage
{
    return @{
              PackageKey: lastFailedPackage,
              StatusKey: DeploymentFailed
            };
}

+ (void)saveRollbackReport:(NSDictionary *)failedPackage
{
    NSString *packageHash = failedPackage[PackageHashKey];
    if (!packageHash) {
        return;
    }

    NSDictionary *package = [CodePushPackage removeNullFields:failedPackage];
    [CodePushPreferences changeObjectForKey:UnreportedRollbacksKey by:^id(NSArray *packages) {
        return [[self packages:packages without:packageHash] arrayByAddingObject:package];
    }];
    [self setLastRollbackReportFailed:NO];
    [self reportIsNotOnTheWay:packageHash];
}

+ (BOOL)didLastRollbackReportFail
{
    return [[NSUserDefaults standardUserDefaults] boolForKey:LastRollbackReportFailedKey];
}

+ (void)setLastRollbackReportFailed:(BOOL)didFail
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setObject:didFail ? @YES : nil forKey:LastRollbackReportFailedKey];
    [preferences synchronize];
}

/*
 * This method returns the report of a rollback that the server does not know yet. It returns
 * the same report again only after JS could not send it, or at the next launch.
 */
+ (NSDictionary *)getSavedRollbackReport
{
    NSDictionary *nextPackage;
    @synchronized (self) {
        for (NSDictionary *package in [CodePushPreferences objectForKey:UnreportedRollbacksKey]) {
            NSString *packageHash = package[PackageHashKey];
            if (![rollbackReportsOnTheWay containsObject:packageHash]) {
                rollbackReportsOnTheWay = rollbackReportsOnTheWay ?: [NSMutableSet set];
                [rollbackReportsOnTheWay addObject:packageHash];
                nextPackage = package;
                break;
            }
        }
    }
    return nextPackage ? [self getRollbackReport:nextPackage] : nil;
}

+ (BOOL)hasSavedRollbackReport:(NSString *)packageHash
{
    for (NSDictionary *package in [CodePushPreferences objectForKey:UnreportedRollbacksKey]) {
        if ([package[PackageHashKey] isEqualToString:packageHash]) {
            return YES;
        }
    }
    return NO;
}

+ (NSDictionary *)getUpdateReport:(NSDictionary *)currentPackage
{
    NSString *currentPackageIdentifier = [self getPackageStatusReportIdentifier:currentPackage];
    NSString *previousStatusReportIdentifier = [self getPreviousStatusReportIdentifier];
    if (currentPackageIdentifier) {
        if (previousStatusReportIdentifier == nil) {
            [self clearRetryStatusReport];
            return @{
                      PackageKey: currentPackage,
                      StatusKey: DeploymentSucceeded
                    };
        } else if (![previousStatusReportIdentifier isEqualToString:currentPackageIdentifier]) {
            [self clearRetryStatusReport];
            if ([self isStatusReportIdentifierCodePushLabel:previousStatusReportIdentifier]) {
                NSString *previousDeploymentKey = [self getDeploymentKeyFromStatusReportIdentifier:previousStatusReportIdentifier];
                NSString *previousLabel = [self getVersionLabelFromStatusReportIdentifier:previousStatusReportIdentifier];
                return @{
                          PackageKey: currentPackage,
                          StatusKey: DeploymentSucceeded,
                          PreviousDeploymentKeyKey: previousDeploymentKey,
                          PreviousLabelOrAppVersionKey: previousLabel
                        };
            } else {
                // Previous status report was with a binary app version.
                return @{
                          PackageKey: currentPackage,
                          StatusKey: DeploymentSucceeded,
                          PreviousLabelOrAppVersionKey: previousStatusReportIdentifier
                        };
            }
        }
    }

    return nil;
}

+ (void)recordStatusReported:(NSDictionary *)statusReport
{
    // The server knows the rollback now.
    if ([DeploymentFailed isEqualToString:statusReport[StatusKey]]) {
        NSString *packageHash = statusReport[PackageKey][PackageHashKey];
        if (packageHash) {
            [CodePushPreferences changeObjectForKey:UnreportedRollbacksKey by:^id(NSArray *packages) {
                NSArray *otherPackages = [self packages:packages without:packageHash];
                return otherPackages.count > 0 ? otherPackages : nil;
            }];
            [self reportIsNotOnTheWay:packageHash];
        }
        return;
    }
    
    if (statusReport[AppVersionKey]) {
        [self saveStatusReportedForIdentifier:statusReport[AppVersionKey]];
    } else if (statusReport[PackageKey]) {
        NSString *packageIdentifier = [self getPackageStatusReportIdentifier:statusReport[PackageKey]];
        [self saveStatusReportedForIdentifier:packageIdentifier];
    }
}

+ (void)saveStatusReportForRetry:(NSDictionary *)statusReport
{
    NSString *packageHash = statusReport[PackageKey][PackageHashKey];
    if (packageHash && [DeploymentFailed isEqualToString:statusReport[StatusKey]]) {
        BOOL isOnTheWay;
        @synchronized (self) {
            isOnTheWay = [rollbackReportsOnTheWay containsObject:packageHash];
        }
        if (isOnTheWay) {
            // It is still saved, so it only has to be sent again, after the other rollbacks.
            [self moveUnreportedRollbackToTheEnd:packageHash];
            [self setLastRollbackReportFailed:YES];
            [self reportIsNotOnTheWay:packageHash];
            return;
        }
    }
    [self setLastRollbackReportFailed:NO];

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setValue:statusReport forKey:RetryDeploymentReportKey];
    [preferences synchronize];
}

#pragma mark - private methods

+ (void)reportIsNotOnTheWay:(NSString *)packageHash
{
    @synchronized (self) {
        [rollbackReportsOnTheWay removeObject:packageHash];
    }
}

+ (NSArray<NSDictionary *> *)packages:(NSArray<NSDictionary *> *)packages
                              without:(NSString *)packageHash
{
    NSMutableArray *otherPackages = [NSMutableArray array];
    for (NSDictionary *package in packages) {
        if (![package[PackageHashKey] isEqualToString:packageHash]) {
            [otherPackages addObject:package];
        }
    }
    return otherPackages;
}

+ (void)moveUnreportedRollbackToTheEnd:(NSString *)packageHash
{
    [CodePushPreferences changeObjectForKey:UnreportedRollbacksKey by:^id(NSArray *packages) {
        NSArray *otherPackages = [self packages:packages without:packageHash];
        NSMutableArray *movedPackages = [NSMutableArray arrayWithArray:packages];
        [movedPackages removeObjectsInArray:otherPackages];
        return packages ? [otherPackages arrayByAddingObjectsFromArray:movedPackages] : nil;
    }];
}

+ (void)clearRetryStatusReport
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setValue:nil forKey:RetryDeploymentReportKey];
    [preferences synchronize];
}

+ (NSString *)getDeploymentKeyFromStatusReportIdentifier:(NSString *)statusReportIdentifier
{
    return [[statusReportIdentifier componentsSeparatedByString:@":"] firstObject];
}

+ (NSString *)getPackageStatusReportIdentifier:(NSDictionary *)package
{
    // Because deploymentKeys can be dynamically switched, we use a
    // combination of the deploymentKey and label as the packageIdentifier.
    NSString *deploymentKey = [package objectForKey:DeploymentKeyKey];
    NSString *label = [package objectForKey:LabelKey];
    if (deploymentKey && label) {
        return [[deploymentKey stringByAppendingString:@":"] stringByAppendingString:label];
    } else {
        return nil;
    }
}

+ (NSString *)getPreviousStatusReportIdentifier
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSString *sentStatusReportIdentifier = [preferences objectForKey:LastDeploymentReportKey];
    return sentStatusReportIdentifier;
}

+ (NSString *)getVersionLabelFromStatusReportIdentifier:(NSString *)statusReportIdentifier
{
    return [[statusReportIdentifier componentsSeparatedByString:@":"] lastObject];
}

+ (BOOL)isStatusReportIdentifierCodePushLabel:(NSString *)statusReportIdentifier
{
    return statusReportIdentifier != nil && [statusReportIdentifier rangeOfString:@":"].location != NSNotFound;
}

+ (void)saveStatusReportedForIdentifier:(NSString *)appVersionOrPackageIdentifier
{
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    [preferences setValue:appVersionOrPackageIdentifier forKey:LastDeploymentReportKey];
    [preferences synchronize];
}

@end
