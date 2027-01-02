#import "CodePush.h"

// The newest value of a key whose write is on the way.
@interface CodePushUnwrittenValue : NSObject
@property (nonatomic) id value;
@property (nonatomic) NSUInteger version;
@property (nonatomic) NSUInteger writers;
@end

@implementation CodePushUnwrittenValue
@end

@implementation CodePushPreferences

static NSMutableDictionary<NSString *, CodePushUnwrittenValue *> *unwrittenValues;

+ (id)objectForKey:(NSString *)key
{
    @synchronized (self) {
        CodePushUnwrittenValue *unwritten = unwrittenValues[key];
        return unwritten ? unwritten.value : [[NSUserDefaults standardUserDefaults] objectForKey:key];
    }
}

+ (void)changeObjectForKey:(NSString *)key
                        by:(id (^)(id value))change
{
    CodePushUnwrittenValue *unwritten;
    @synchronized (self) {
        id oldValue = [self objectForKey:key];
        id newValue = change(oldValue);
        if (newValue == oldValue) {
            return;
        }
        unwrittenValues = unwrittenValues ?: [NSMutableDictionary dictionary];
        unwritten = unwrittenValues[key] ?: [CodePushUnwrittenValue new];
        unwrittenValues[key] = unwritten;
        unwritten.value = newValue;
        unwritten.version++;
        unwritten.writers++;
    }

    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    while (YES) {
        id value;
        NSUInteger version;
        @synchronized (self) {
            value = unwritten.value;
            version = unwritten.version;
        }
        [preferences setObject:value forKey:key];
        [preferences synchronize];
        @synchronized (self) {
            // With a newer value, this write can have come after that of the other thread. So it is repeated.
            if (version == unwritten.version) {
                if (--unwritten.writers == 0) {
                    [unwrittenValues removeObjectForKey:key];
                }
                return;
            }
        }
    }
}

@end
