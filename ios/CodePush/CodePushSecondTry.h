#import <React/RCTBridgeModule.h>

/*
 * The second try of an update check, on a connection of its own. A second fetch cannot do this: over HTTP/2 it uses
 * the dead connection of the first one again.
 */
@interface CodePushSecondTry : NSObject

// networking: the module "Networking" of React Native. Resolves to null when nothing was sent, and JavaScript then
// uses fetch. headers: pairs of a name and a value.
- (void)send:(NSInteger)requestId
         url:(NSURL *)url
     headers:(NSArray<NSArray<NSString *> *> *)headers
  networking:(id)networking
    resolver:(RCTPromiseResolveBlock)resolve
    rejecter:(RCTPromiseRejectBlock)reject;

- (void)cancel:(NSInteger)requestId;

- (void)cancelAll;

@end
