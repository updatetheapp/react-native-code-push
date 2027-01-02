#import "CodePush.h"

NSString *const CodePushFailureNoSignature = @"signature_missing";
NSString *const CodePushFailureWrongSignature = @"signature_wrong";
NSString *const CodePushFailureWrongHash = @"hash_wrong";
NSString *const CodePushFailureNotAPackage = @"not_a_package";
NSString *const CodePushFailureCrashed = @"crashed";
NSString *const CodePushFailureNoStart = @"no_start";

@implementation CodePushErrorUtils

static NSString *const CodePushErrorDomain = @"CodePushError";
static const int CodePushErrorCode = -1;
static NSString *const FailureReasonKey = @"CodePushFailureReason";

+ (NSError *)errorWithMessage:(NSString *)errorMessage
{
    return [self errorWithMessage:errorMessage failureReason:CodePushFailureNotAPackage];
}

+ (NSError *)errorWithMessage:(NSString *)errorMessage
                failureReason:(NSString *)failureReason
{
    return [NSError errorWithDomain:CodePushErrorDomain
                               code:CodePushErrorCode
                           userInfo:@{ NSLocalizedDescriptionKey: NSLocalizedString(errorMessage, nil),
                                       FailureReasonKey: failureReason }];
}

+ (NSString *)failureReasonOfError:(NSError *)error
{
    return error.userInfo[FailureReasonKey];
}

+ (BOOL)isCodePushError:(NSError *)err
{
    return err != nil && [CodePushErrorDomain isEqualToString:err.domain];
}

@end