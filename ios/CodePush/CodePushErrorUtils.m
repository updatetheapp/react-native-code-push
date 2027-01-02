#import "CodePush.h"

NSString *const CodePushRefusalNoSignature = @"signature_missing";
NSString *const CodePushRefusalWrongSignature = @"signature_wrong";
NSString *const CodePushRefusalWrongHash = @"hash_wrong";
NSString *const CodePushRefusalCrashed = @"crashed";

@implementation CodePushErrorUtils

static NSString *const CodePushErrorDomain = @"CodePushError";
static const int CodePushErrorCode = -1;
static NSString *const RefusalReasonKey = @"CodePushRefusalReason";

+ (NSError *)errorWithMessage:(NSString *)errorMessage
{
    return [self errorWithMessage:errorMessage refusalReason:CodePushRefusalWrongHash];
}

+ (NSError *)errorWithMessage:(NSString *)errorMessage
                refusalReason:(NSString *)refusalReason
{
    return [NSError errorWithDomain:CodePushErrorDomain
                               code:CodePushErrorCode
                           userInfo:@{ NSLocalizedDescriptionKey: NSLocalizedString(errorMessage, nil),
                                       RefusalReasonKey: refusalReason }];
}

+ (NSString *)refusalReasonOfError:(NSError *)error
{
    return error.userInfo[RefusalReasonKey];
}

+ (BOOL)isCodePushError:(NSError *)err
{
    return err != nil && [CodePushErrorDomain isEqualToString:err.domain];
}

@end