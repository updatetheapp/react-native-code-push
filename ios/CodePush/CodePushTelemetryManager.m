#if __has_include(<React/RCTAssert.h>)
#import <React/RCTAssert.h>
#else // back compatibility for RN version < 0.40
#import "RCTAssert.h"
#endif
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

// The packages whose rollback or refusal the server does not know yet, in the order of the reports. A list, because a second
// update can fail before the first report arrives.
static NSString *const UnreportedRollbacksKey = @"CODE_PUSH_UNREPORTED_ROLLBACKS";
static NSString *const PackageHashKey = @"packageHash";
// Why it failed, for JavaScript. It has the same name in the report of Android.
static NSString *const FailedReasonKey = @"failedReason";

// The server can refuse the report of a rollback for ever. After a failed attempt the other reports go first,
// and after one of those failed, the rollback goes first again.
static NSString *const LastRollbackReportFailedKey = @"CODE_PUSH_LAST_ROLLBACK_REPORT_FAILED";

// The hashes of the rollbacks whose report JS sends at the moment. It is not saved: if the app ends
// before the server answers, the next launch sends the report again.
static NSMutableSet<NSString *> *rollbackReportsOnTheWay;

// The first fatal JavaScript error of each update that did not report ready, by package hash. Only with the option
// CodePushReportErrors. The names of the fields are the same on Android, and they go to the server.
static NSString *const UpdateErrorsKey = @"CODE_PUSH_UPDATE_ERRORS";
static NSString *const FailureKey = @"failure";
static NSString *const FailureReasonKey = @"reason";
static NSString *const ErrorNameKey = @"name";
static NSString *const ErrorMessageKey = @"message";
static NSString *const ErrorStackKey = @"stack";
static NSString *const ErrorTimeKey = @"time";
static const NSUInteger MaxErrorMessageLength = 500;
static const NSUInteger MaxSearchedLength = 20000;
static const NSUInteger MaxErrorStackLength = 4000;
static const NSUInteger MaxErrorStackFrames = 20;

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
    NSMutableDictionary *report = [@{
              PackageKey: lastFailedPackage,
              StatusKey: DeploymentFailed
            } mutableCopy];
    if ([CodePushConfig current].reportsErrors) {
        NSString *packageHash = lastFailedPackage[PackageHashKey];
        NSDictionary *error = packageHash ? [self savedErrors][packageHash] : nil;
        // An update that ended without a JavaScript error has only the reason.
        NSMutableDictionary *failure = [NSMutableDictionary dictionary];
        failure[FailureReasonKey] = [CodePush failureReasonOfUpdate:packageHash] ?: (error ? CodePushFailureCrashed : nil);
        for (NSString *key in @[ErrorNameKey, ErrorMessageKey, ErrorStackKey]) {
            failure[key] = error[key];
        }
        report[FailureKey] = failure.count > 0 ? failure : nil;
    }
    return report;
}

+ (void)saveRollbackReport:(NSDictionary *)failedPackage
{
    NSString *packageHash = failedPackage[PackageHashKey];
    if (!packageHash) {
        return;
    }

    NSMutableDictionary *package = [[CodePushPackage removeNullFields:failedPackage] mutableCopy];
    package[FailedReasonKey] = [CodePush failureReasonOfUpdate:packageHash];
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

#pragma mark - Errors of updates

+ (NSDictionary<NSString *, NSDictionary *> *)savedErrors
{
    return [CodePushPreferences objectForKey:UpdateErrorsKey];
}

+ (void)saveError:(NSError *)error ofUpdate:(NSString *)packageHash
{
    if (!packageHash || [self hasSavedError:packageHash]) {
        return;
    }

    // Not in the block, because that runs inside a lock and this can take time.
    NSDictionary *entry = [self entryOfError:error];
    [CodePushPreferences changeObjectForKey:UpdateErrorsKey by:^id(NSDictionary *oldErrors) {
        NSMutableDictionary *errors = [NSMutableDictionary dictionaryWithDictionary:oldErrors];
        errors[packageHash] = errors[packageHash] ?: entry;
        return errors;
    }];
}

+ (BOOL)hasSavedError:(NSString *)packageHash
{
    return packageHash && [CodePushConfig current].reportsErrors && [self savedErrors][packageHash];
}

+ (NSDictionary *)entryOfError:(NSError *)error
{
    // For example "Unhandled JS Exception: [runtime not ready]: TypeError: x is not a function".
    NSString *message = error.localizedDescription;
    for (NSString *prefix in @[@"Unhandled JS Exception: ", @"[runtime not ready]: "]) {
        if ([message hasPrefix:prefix]) {
            message = [message substringFromIndex:prefix.length];
        }
    }
    // The handler of the app waits for this, and a message can be very long.
    message = [self cut:message toLength:MaxSearchedLength];
    NSString *name = @"Error";
    NSRange nameRange = [message rangeOfString:@"^[A-Z][A-Za-z0-9_$]*: " options:NSRegularExpressionSearch];
    if (nameRange.location != NSNotFound) {
        name = [message substringToIndex:nameRange.length - 2];
        message = [message substringFromIndex:nameRange.length];
    }

    NSMutableDictionary *entry = [NSMutableDictionary dictionary];
    entry[ErrorNameKey] = [self cut:name toLength:MaxErrorMessageLength];
    entry[ErrorMessageKey] = [self cut:[self withoutFolders:message] toLength:MaxErrorMessageLength];
    // React Native has no stack for some errors. What is not known is left out.
    NSString *stack = [self cut:[self textOfStack:error.userInfo[RCTJSStackTraceKey]] toLength:MaxErrorStackLength];
    entry[ErrorStackKey] = stack.length > 0 ? stack : nil;
    entry[ErrorTimeKey] = @((long long)([[NSDate date] timeIntervalSince1970] * 1000));
    return entry;
}

/*
 * The error stays until the server has it. This removes those of all other updates, except the given one.
 */
+ (void)removeErrorsOfUpdatesExcept:(NSString *)packageHash
{
    BOOL reportsErrors = [CodePushConfig current].reportsErrors;
    [CodePushPreferences changeObjectForKey:UpdateErrorsKey by:^id(NSDictionary *errors) {
        NSMutableDictionary *errorsToKeep = [NSMutableDictionary dictionary];
        for (NSString *hash in reportsErrors ? errors : nil) {
            if ([hash isEqualToString:packageHash] || [self hasSavedRollbackReport:hash]) {
                errorsToKeep[hash] = errors[hash];
            }
        }
        if (errorsToKeep.count == errors.count) {
            return errors;
        }
        return errorsToKeep.count > 0 ? errorsToKeep : nil;
    }];
}

+ (NSString *)textOfStack:(NSArray<NSDictionary *> *)stack
{
    NSMutableArray<NSString *> *lines = [NSMutableArray array];
    if ([stack isKindOfClass:[NSArray class]]) {
        for (NSDictionary *frame in stack) {
            if (lines.count == MaxErrorStackFrames) {
                break;
            }
            NSString *file = [frame[@"file"] isKindOfClass:[NSString class]] ? [frame[@"file"] lastPathComponent] : @"";
            [lines addObject:[NSString stringWithFormat:@"%@@%@:%@:%@", frame[@"methodName"] ?: @"", file, frame[@"lineNumber"] ?: @"", frame[@"column"] ?: @""]];
        }
    }
    return [lines componentsJoinedByString:@"\n"];
}

// React Native writes the path of the bundle into some messages. It has an id of this installation. This removes the same as
// the pattern (file://)?/[^\n():]*/(?=[^/\n():]*bundle) on Android. But it reads each part of the text only once: with the
// pattern, the time grows with the square of the number of slashes.
+ (NSString *)withoutFolders:(NSString *)text
{
    NSCharacterSet *ends = [NSCharacterSet characterSetWithCharactersInString:@"\n():"];
    NSMutableString *result = [NSMutableString stringWithCapacity:text.length];
    NSUInteger start = 0;
    while (start < text.length) {
        NSRange end = [text rangeOfCharacterFromSet:ends options:0 range:NSMakeRange(start, text.length - start)];
        NSUInteger next = end.location == NSNotFound ? text.length : NSMaxRange(end);
        NSString *part = [text substringWithRange:NSMakeRange(start, next - start)];
        start = next;

        NSRange firstSlash = [part rangeOfString:@"/" options:NSLiteralSearch];
        NSRange bundle = [part rangeOfString:@"bundle" options:NSLiteralSearch | NSBackwardsSearch];
        NSRange lastSlash = bundle.location == NSNotFound ? bundle
            : [part rangeOfString:@"/" options:NSLiteralSearch | NSBackwardsSearch range:NSMakeRange(0, bundle.location)];
        if (lastSlash.location == NSNotFound || lastSlash.location == firstSlash.location) {
            [result appendString:part];
            continue;
        }

        if ([part hasPrefix:@"///"] && lastSlash.location > 2 && [result hasSuffix:@"file:"]) {
            [result deleteCharactersInRange:NSMakeRange(result.length - 5, 5)];
        }
        [result appendString:[part substringToIndex:firstSlash.location]];
        [result appendString:[part substringFromIndex:NSMaxRange(lastSlash)]];
    }
    return result;
}

+ (NSString *)cut:(NSString *)text
         toLength:(NSUInteger)length
{
    // Not in the middle of a character.
    return text.length <= length ? text : [text substringToIndex:[text rangeOfComposedCharacterSequenceAtIndex:length].location];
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
