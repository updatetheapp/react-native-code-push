#import "CodePushSecondTry.h"
#import "CodePush.h"
#import <React/RCTURLRequestDelegate.h>
#import <React/RCTURLRequestHandler.h>

// JavaScript gives the second try 15 seconds.
static const NSTimeInterval LimitInSeconds = 14;

// Methods of React Native that are not in the headers of React-Core.
@protocol CodePushNetworking
- (id<RCTURLRequestHandler>)handlerForRequest:(NSURLRequest *)request;
@end

@protocol CodePushClosable
- (void)invalidate;
@end

// Collects the answer of one request.
@interface CodePushSecondTryAnswer : NSObject <RCTURLRequestDelegate>
@property (nonatomic, copy) void (^completion)(NSInteger statusCode, NSData *body, NSError *error);
@end

@implementation CodePushSecondTryAnswer {
    NSInteger _statusCode;
    NSMutableData *_body;
}

- (void)URLRequest:(id)requestToken didSendDataWithProgress:(int64_t)bytesSent {}

- (void)URLRequest:(id)requestToken didReceiveResponse:(NSURLResponse *)response
{
    _statusCode = ((NSHTTPURLResponse *)response).statusCode;
    _body = [NSMutableData new];
}

- (void)URLRequest:(id)requestToken didReceiveData:(NSData *)data
{
    [_body appendData:data];
}

- (void)URLRequest:(id)requestToken didCompleteWithError:(NSError *)error
{
    self.completion(_statusCode, _body, error);
}

@end

@implementation CodePushSecondTry {
    NSMutableDictionary<NSNumber *, id> *_handlers;
}

- (instancetype)init
{
    if (self = [super init]) {
        _handlers = [NSMutableDictionary new];
    }
    return self;
}

- (void)send:(NSInteger)requestId
         url:(NSURL *)url
     headers:(NSArray<NSArray<NSString *> *> *)headers
  networking:(id)networking
    resolver:(RCTPromiseResolveBlock)resolve
    rejecter:(RCTPromiseRejectBlock)reject
{
    id<RCTURLRequestHandler> handler;
    NSURLRequest *request;
    @try {
        request = [self requestWithUrl:url headers:headers];
        handler = [self newHandlerForRequest:request networking:networking];
    } @catch (NSException *exception) {
        CPLog(@"%@", exception);
    }
    if (!handler) {
        CPLog(@"The second try of the update check uses fetch: React Native did not give its own request handler.");
        resolve(nil);
        return;
    }

    @synchronized (self) { _handlers[@(requestId)] = handler; }
    CodePushSecondTryAnswer *answer = [CodePushSecondTryAnswer new];
    answer.completion = ^(NSInteger statusCode, NSData *body, NSError *error) {
        if (error) {
            reject([NSString stringWithFormat:@"%ld", (long)error.code], error.localizedDescription, error);
        } else {
            // Always UTF-8, and no text when it is something else, as the first try reads it.
            resolve(@{ @"statusCode": @(statusCode), @"body": [[NSString alloc] initWithData:body encoding:NSUTF8StringEncoding] ?: @"" });
        }
        [self cancel:requestId];
    };
    [handler sendRequest:request withDelegate:answer];
}

// Closes the session too. A request that still runs then ends with an error.
- (void)cancel:(NSInteger)requestId
{
    id handler;
    @synchronized (self) {
        handler = _handlers[@(requestId)];
        [_handlers removeObjectForKey:@(requestId)];
    }
    [handler invalidate];
}

- (void)cancelAll
{
    NSArray<NSNumber *> *requestIds;
    @synchronized (self) { requestIds = _handlers.allKeys; }
    for (NSNumber *requestId in requestIds) {
        [self cancel:requestId.integerValue];
    }
}

// As RCTNetworking makes it.
- (NSURLRequest *)requestWithUrl:(NSURL *)url headers:(NSArray<NSArray<NSString *> *> *)headers
{
    NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
    NSArray<NSHTTPCookie *> *cookies = [NSHTTPCookieStorage.sharedHTTPCookieStorage cookiesForURL:url];
    request.allHTTPHeaderFields = [NSHTTPCookie requestHeaderFieldsWithCookies:cookies];
    for (NSArray<NSString *> *header in headers) {
        [request addValue:header[1] forHTTPHeaderField:header[0]];
    }
    request.timeoutInterval = LimitInSeconds;
    return request;
}

// A new one of the same class has a session of its own, with the configuration and the certificate checks of the app.
// An app can also have its own handler. It can hold settings that a new one would not have, so then there is none.
- (id<RCTURLRequestHandler>)newHandlerForRequest:(NSURLRequest *)request networking:(id)networking
{
    if (![networking respondsToSelector:@selector(handlerForRequest:)]) return nil;

    Class handlerClass = [[(id<CodePushNetworking>)networking handlerForRequest:request] class];
    if (!handlerClass || handlerClass != NSClassFromString(@"RCTHTTPRequestHandler")) return nil;
    if (![handlerClass instancesRespondToSelector:@selector(invalidate)]) return nil;
    return [handlerClass new];
}

@end
