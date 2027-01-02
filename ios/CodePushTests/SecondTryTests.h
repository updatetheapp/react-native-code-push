// The second try of an update check, against a server on this Mac.
// Part of Tests.m. It needs Node, for a server with HTTP/2.

// The certificate check of an app. Most libraries for it add it to the handler of React Native in this way.
static BOOL appTrustsTheServer = YES;

@interface RCTHTTPRequestHandler (CertificateCheckOfTheApp)
@end

@implementation RCTHTTPRequestHandler (CertificateCheckOfTheApp)
- (void)URLSession:(NSURLSession *)session didReceiveChallenge:(NSURLAuthenticationChallenge *)challenge completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential *))completionHandler
{
    if (appTrustsTheServer) {
        completionHandler(NSURLSessionAuthChallengeUseCredential, [NSURLCredential credentialForTrust:challenge.protectionSpace.serverTrust]);
    } else {
        completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, nil);
    }
}
@end

// The module of React Native. Each React instance has its own.
@interface FakeNetworking : NSObject
@property (nonatomic) id handler;
@end

@implementation FakeNetworking
- (id)handlerForRequest:(NSURLRequest *)request { return request.URL ? self.handler : nil; }
@end

@interface HandlerOfAnApp : RCTHTTPRequestHandler
@end

@implementation HandlerOfAnApp
@end

// The first try of the update check uses the handler of React Native.
@interface FirstTry : NSObject <RCTURLRequestDelegate>
@property (atomic) BOOL isOver;
@end

@implementation FirstTry
- (void)URLRequest:(id)requestToken didSendDataWithProgress:(int64_t)bytesSent {}
- (void)URLRequest:(id)requestToken didReceiveResponse:(NSURLResponse *)response {}
- (void)URLRequest:(id)requestToken didReceiveData:(NSData *)data {}
- (void)URLRequest:(id)requestToken didCompleteWithError:(NSError *)error { self.isOver = YES; }
@end

static NSTask *startTask(NSString *command, NSArray<NSString *> *arguments, NSPipe *output)
{
    NSTask *task = [NSTask new];
    task.launchPath = @"/usr/bin/env";
    task.arguments = [@[command] arrayByAddingObjectsFromArray:arguments];
    task.standardInput = [NSPipe pipe];
    task.standardOutput = output;
    if (!output) task.standardError = NSFileHandle.fileHandleWithNullDevice;
    [task launch];
    return task;
}

static NSTask *http2Server;
static NSMutableString *http2Output;

static NSArray<NSDictionary *> *http2Lines(NSString *key)
{
    NSMutableArray *lines = [NSMutableArray new];
    @synchronized (http2Output) {
        for (NSString *line in [http2Output componentsSeparatedByString:@"\n"]) {
            id values = [NSJSONSerialization JSONObjectWithData:[line dataUsingEncoding:NSUTF8StringEncoding] options:NSJSONReadingFragmentsAllowed error:nil];
            if ([values isKindOfClass:NSDictionary.class] && values[key]) [lines addObject:values];
        }
    }
    return lines;
}

static NSString *startHttp2Server(void)
{
    NSString *folder = NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_DIR"];
    [NSFileManager.defaultManager createDirectoryAtPath:folder withIntermediateDirectories:YES attributes:nil error:nil];
    NSString *key = [folder stringByAppendingPathComponent:@"key.pem"], *certificate = [folder stringByAppendingPathComponent:@"certificate.pem"];
    [startTask(@"openssl", @[@"req", @"-x509", @"-newkey", @"rsa:2048", @"-nodes", @"-days", @"2", @"-subj", @"/CN=localhost", @"-keyout", key, @"-out", certificate], nil) waitUntilExit];

    http2Output = [NSMutableString new];
    NSPipe *output = [NSPipe pipe];
    output.fileHandleForReading.readabilityHandler = ^(NSFileHandle *file) {
        NSString *text = [[NSString alloc] initWithData:file.availableData encoding:NSUTF8StringEncoding];
        @synchronized (http2Output) { [http2Output appendString:text]; }
    };
    NSString *script = [[@__FILE__ stringByDeletingLastPathComponent] stringByAppendingPathComponent:@"second-try-server.js"];
    http2Server = startTask(@"node", @[script, key, certificate], output);
    waitUntil(^BOOL { @synchronized (http2Output) { return [http2Output containsString:@"\n"]; } }, 10);
    CHECK(http2Output.intValue > 0, @"The server did not start");
    return [NSString stringWithFormat:@"https://127.0.0.1:%d", http2Output.intValue];
}

static RCTHTTPRequestHandler *useHandler(CodePush *module, RCTHTTPRequestHandler *handler)
{
    FakeNetworking *networking = [FakeNetworking new];
    networking.handler = handler;
    module.moduleRegistry = [RCTModuleRegistry new];
    module.moduleRegistry.networking = networking;
    return handler;
}

static NSArray *const SecondTryHeaders(void) { return @[@[@"accept", @"application/json"], @[@"x-codepush-sdk-version", @"4.2.3"]]; }

// The results of a request: the answer, null or an error.
static NSMutableArray *sendSecondTry(CodePush *module, NSInteger requestId, NSString *url)
{
    NSMutableArray *results = [NSMutableArray new];
    call(^{
        [module sendSecondTry:requestId url:[NSURL URLWithString:url] headers:SecondTryHeaders() resolver:^(id result) {
            @synchronized (results) { [results addObject:result ?: NSNull.null]; }
        } rejecter:^(NSString *code, NSString *message, NSError *error) {
            @synchronized (results) { [results addObject:error]; }
        }];
    });
    return results;
}

static id resultOf(NSMutableArray *results)
{
    waitUntil(^BOOL { @synchronized (results) { return results.count > 0; } }, 10);
    @synchronized (results) { return results.firstObject; }
}

static void checkNoConnection(void)
{
    waitUntil(^BOOL { return [http2Lines(@"open").lastObject[@"open"] isEqual:@0]; }, 5);
    CHECK([http2Lines(@"open").lastObject[@"open"] isEqual:@0], @"A connection stayed: %@", http2Output);
}

TEST(secondTryAnswersWhenTheHttp2ConnectionIsDead)
{
    NSString *url = [startHttp2Server() stringByAppendingString:@"/check"];
    RCTHTTPRequestHandler *handler = useHandler(module, [RCTHTTPRequestHandler new]);
    NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:url]];
    for (NSArray<NSString *> *header in SecondTryHeaders()) [request addValue:header[1] forHTTPHeaderField:header[0]];
    FirstTry *first = [FirstTry new], *dead = [FirstTry new];
    [handler sendRequest:request withDelegate:first];
    waitUntil(^BOOL { return first.isOver; }, 10);
    CHECK(first.isOver, @"The server does not answer");

    // The fault: a second fetch takes the dead connection again.
    [handler sendRequest:request withDelegate:dead];
    id answer = resultOf(sendSecondTry(module, 1, url));
    CHECK([answer isEqual:(@{ @"statusCode": @200, @"body": @"answer \u1ea1" })], @"Got %@", answer);
    CHECK(!dead.isOver, @"The connection was not dead");

    NSArray<NSDictionary *> *requests = http2Lines(@"path");
    CHECK([[requests valueForKey:@"connection"] isEqual:(@[@1, @1, @2])], @"Got %@", requests);
    CHECK([requests.firstObject[@"headers"] isEqual:requests.lastObject[@"headers"]], @"Another request: %@", requests);
}

TEST(secondTryIsRefusedWhenTheAppRefusesTheCertificate)
{
    NSString *url = [startHttp2Server() stringByAppendingString:@"/check"];
    useHandler(module, [RCTHTTPRequestHandler new]);
    appTrustsTheServer = NO;
    id answer = resultOf(sendSecondTry(module, 1, url));
    CHECK([answer isKindOfClass:NSError.class], @"Got %@", answer);
    CHECK(http2Lines(@"path").count == 0, @"The server got %@", http2Lines(@"path"));
}

TEST(secondTryGivesEachAnswerAndClosesItsConnection)
{
    NSString *server = startHttp2Server();
    useHandler(module, [RCTHTTPRequestHandler new]);
    id busy = resultOf(sendSecondTry(module, 1, [server stringByAppendingString:@"/busy"]));
    CHECK([busy[@"statusCode"] isEqual:@503], @"Got %@", busy);
    id binary = resultOf(sendSecondTry(module, 2, [server stringByAppendingString:@"/binary"]));
    CHECK([binary isEqual:(@{ @"statusCode": @200, @"body": @"" })], @"Got %@", binary);
    checkNoConnection();
}

TEST(secondTryStopsWhenItIsCancelled)
{
    NSString *url = [startHttp2Server() stringByAppendingString:@"/silent"];
    useHandler(module, [RCTHTTPRequestHandler new]);
    NSMutableArray *first = sendSecondTry(module, 1, url), *second = sendSecondTry(module, 2, url);
    waitUntil(^BOOL { return http2Lines(@"path").count == 2; }, 10);
    call(^{ [module cancelSecondTry:1]; });
    CHECK([resultOf(first) isKindOfClass:NSError.class], @"The cancelled request goes on");
    CHECK(second.count == 0, @"The other request ended too");

    // The React instance ends, for example with a restart for an update.
    call(^{ [module invalidate]; });
    CHECK([resultOf(second) isKindOfClass:NSError.class], @"The request goes on after the React instance");
    checkNoConnection();
}

// Then JavaScript uses fetch. Nothing is sent without the settings of the app.
TEST(secondTrySendsNothingWithoutTheHandlerOfReactNative)
{
    useHandler(module, [HandlerOfAnApp new]);
    CHECK(resultOf(sendSecondTry(module, 1, @"https://127.0.0.1:1/")) == NSNull.null, @"Used the handler of an app");
    useHandler(module, nil);
    CHECK(resultOf(sendSecondTry(module, 2, @"https://127.0.0.1:1/")) == NSNull.null, @"Sent without a handler");
    useHandler(module, [RCTHTTPRequestHandler new]);
    CHECK(resultOf(sendSecondTry(module, 3, nil)) == NSNull.null, @"Sent without an address");
    module.moduleRegistry.networking = [NSObject new];
    CHECK(resultOf(sendSecondTry(module, 4, @"https://127.0.0.1:1/")) == NSNull.null, @"A module without handlerForRequest:");
    module.moduleRegistry = nil;
    CHECK(resultOf(sendSecondTry(module, 5, @"https://127.0.0.1:1/")) == NSNull.null, @"Sent without the module");
}
