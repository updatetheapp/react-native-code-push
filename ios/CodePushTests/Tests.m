#import "CodePush.h"
#import <CommonCrypto/CommonCrypto.h>
#import <crt_externs.h>
#import <objc/message.h>
#import <objc/runtime.h>
#import <stdatomic.h>
#import <sys/stat.h>
#import "SSZipArchive.h"

#define CHECK(condition, ...) do { if (!(condition)) { printf("%s:%d: %s\n", __FILE_NAME__, __LINE__, [NSString stringWithFormat:__VA_ARGS__].UTF8String); failures++; } } while (0)

@interface CodePush (Tests) <RCTBridgeModule>
- (void)getNewStatusReport:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)recordStatusReported:(NSDictionary *)statusReport;
- (void)saveStatusReportForRetry:(NSDictionary *)statusReport;
- (void)setLatestRollbackInfo:(NSString *)packageHash resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)isFailedUpdate:(NSString *)packageHash resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)getFailedUpdate:(NSString *)packageHash resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)clearFailedUpdate:(NSString *)packageHash resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)setLibraryValue:(NSString *)key value:(NSString *)value resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)getLibraryValue:(NSString *)key resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)allow:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)disallow:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)clearPendingRestart:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)restartApp:(BOOL)onlyIfUpdateIsPending resolve:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)notifyApplicationReady:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)getUpdateMetadata:(CodePushUpdateState)state resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)downloadUpdate:(NSDictionary *)package notifyProgress:(BOOL)notifyProgress resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)installUpdate:(NSDictionary *)package installMode:(CodePushInstallMode)mode minimumBackgroundDuration:(int)duration resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
@end

@interface CodePush (TestsOfPrivateClassMethods)
+ (BOOL)registerStartOfPendingUpdate;
+ (void)rollbackPackage;
+ (BOOL)saveFailedUpdate:(NSDictionary *)failedPackage failureReason:(NSString *)failureReason;
+ (NSDictionary *)pendingUpdate;
+ (void)restorePendingUpdate:(NSDictionary *)pendingUpdate;
@end

@interface CodePushPackage (Tests)
+ (BOOL)createDownloadFolder:(NSString *)path error:(NSError **)error;
@end

@interface CodePushDownloadHandler (Tests) <NSURLConnectionDataDelegate>
@end

static int failures = 0;
static int reloads = 0;
static CodePush *module;
static CodePush *moduleInvalidatedLate;
static BOOL invalidateIsLate = NO;
static dispatch_queue_t methodQueue;
static NSMutableArray<NSDictionary *> *progressEvents;

static const RCTPromiseResolveBlock ignoreResult = ^(id result) {};
static const RCTPromiseRejectBlock ignoreError = ^(NSString *code, NSString *message, NSError *error) {};

@interface CodePushTelemetryManager (Tests)
+ (NSString *)withoutFolders:(NSString *)text;
+ (NSDictionary *)entryOfError:(NSError *)error;
@end

#pragma mark - React Native

static NSString *const RCTContentDidAppearNotification = @"RCTContentDidAppearNotification";

@implementation RCTEventEmitter
@synthesize bundleManager = _bundleManager;
- (void)invalidate {}
- (void)sendEventWithName:(NSString *)name body:(id)body
{
    @synchronized (progressEvents) { [progressEvents addObject:body]; }
}
@end

static void startModule(void)
{
    module = [CodePush new];
    module.bundleManager = [RCTBundleManager new];
    module.methodQueue = methodQueue;
}

// Like React Native: a reload makes a new module.
void RCTTriggerReloadCommandListeners(NSString *reason)
{
    reloads++;
    [NSNotificationCenter.defaultCenter postNotificationName:@"RCTTriggerReloadCommandNotification" object:nil];
    CodePush *oldModule = module;
    if (invalidateIsLate) {
        moduleInvalidatedLate = oldModule;
    } else {
        dispatch_async(methodQueue, ^{ [oldModule invalidate]; });
    }
    startModule();
}

static void showContent(void)
{
    [NSNotificationCenter.defaultCenter postNotificationName:RCTContentDidAppearNotification object:nil];
}

#pragma mark - Network

// Answers the requests of the library. Every item of "chunks" arrives on its own.
@interface FakeServer : NSURLProtocol
@end

static NSInteger serverStatus = 200;
static NSArray<NSData *> *serverChunks;
static NSTimeInterval serverDelay = 0;
static NSDictionary *serverHeaders;
static int serverRequests = 0;

// A request for "/held..." stops after the first half of its data, until the test lets it go on or break.
static NSMutableDictionary<NSString *, NSURLProtocol *> *heldRequests;
static NSThread *serverThread;

@implementation FakeServer
+ (BOOL)canInitWithRequest:(NSURLRequest *)request { return YES; }
+ (NSURLRequest *)canonicalRequestForRequest:(NSURLRequest *)request { return request; }
- (void)startLoading
{
    serverRequests++;
    NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:self.request.URL statusCode:serverStatus HTTPVersion:@"HTTP/1.1" headerFields:serverHeaders];
    [self.client URLProtocol:self didReceiveResponse:response cacheStoragePolicy:NSURLCacheStorageNotAllowed];
    if ([self.request.URL.path hasPrefix:@"/held"]) {
        NSData *data = serverChunks[0];
        [self.client URLProtocol:self didLoadData:[data subdataWithRange:NSMakeRange(0, data.length / 2)]];
        serverThread = NSThread.currentThread;
        @synchronized (FakeServer.class) {
            heldRequests = heldRequests ?: [NSMutableDictionary new];
            heldRequests[self.request.URL.path] = self;
        }
        return;
    }
    for (NSData *chunk in serverChunks) {
        [NSThread sleepForTimeInterval:serverDelay];
        [self.client URLProtocol:self didLoadData:chunk];
    }
    [self.client URLProtocolDidFinishLoading:self];
}
- (void)stopLoading {}
- (void)finish
{
    NSData *data = serverChunks[0];
    [self.client URLProtocol:self didLoadData:[data subdataWithRange:NSMakeRange(data.length / 2, data.length - data.length / 2)]];
    [self.client URLProtocolDidFinishLoading:self];
}
- (void)breakOff
{
    [self.client URLProtocol:self didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorTimedOut userInfo:nil]];
}
@end

// A disk that takes a few bytes at a time, or nothing at all.
@interface SlowStream : NSOutputStream
@property (nonatomic) NSInteger bytesPerWrite;
@property (nonatomic) NSMutableData *written;
@end

@implementation SlowStream
- (void)open { self.written = [NSMutableData data]; }
- (void)close {}
- (NSError *)streamError { return nil; }
- (NSInteger)write:(const uint8_t *)buffer maxLength:(NSUInteger)length
{
    NSInteger count = MIN((NSInteger)length, self.bytesPerWrite);
    if (count > 0) {
        [self.written appendBytes:buffer length:count];
    }
    return count;
}
@end

#pragma mark - Helpers

static void waitUntil(BOOL (^condition)(void), NSTimeInterval timeout)
{
    NSDate *end = [NSDate dateWithTimeIntervalSinceNow:timeout];
    while (!condition() && end.timeIntervalSinceNow > 0) {
        [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
    }
}

// JavaScript calls the module on its method queue.
static void call(dispatch_block_t block)
{
    dispatch_sync(methodQueue, block);
}

static void settle(void)
{
    call(^{});
    waitUntil(^{ return NO; }, 0.1);
}

static void restart(BOOL onlyIfUpdateIsPending)
{
    call(^{ [module restartApp:onlyIfUpdateIsPending resolve:ignoreResult rejecter:ignoreError]; });
    settle();
}

static NSDictionary *package(NSString *hash)
{
    return @{ @"packageHash": hash, @"label": @"v1", @"appVersion": @"1.0.0", @"deploymentKey": @"key",
              @"downloadUrl": @"https://updates.test/package",
              @"binaryDate": [CodePushUpdateUtils modifiedDateStringOfFileAtURL:[CodePush binaryBundleURL]] };
}

static NSString *file(NSString *path)
{
    return [[[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:@"CodePush"] stringByAppendingPathComponent:path];
}

// Puts a downloaded update on the disk and installs it.
static void install(NSString *hash, CodePushInstallMode mode)
{
    [NSFileManager.defaultManager createDirectoryAtPath:file(hash) withIntermediateDirectories:YES attributes:nil error:nil];
    [hash writeToFile:file([hash stringByAppendingPathComponent:@"app.jsbundle"]) atomically:YES encoding:NSUTF8StringEncoding error:nil];
    [[NSJSONSerialization dataWithJSONObject:package(hash) options:0 error:nil] writeToFile:file([hash stringByAppendingPathComponent:@"app.json"]) atomically:YES];
    call(^{ [module installUpdate:package(hash) installMode:mode minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError]; });
}

// Returns nil if the download succeeds.
static NSError *downloadUpdate(NSDictionary *update, BOOL notifyProgress)
{
    __block BOOL isDone = NO;
    __block NSError *result;
    call(^{
        [module downloadUpdate:update notifyProgress:notifyProgress resolver:^(id package) { isDone = YES; }
                      rejecter:^(NSString *code, NSString *message, NSError *error) { result = error; isDone = YES; }];
    });
    waitUntil(^{ return isDone; }, 10);
    CHECK(isDone, @"The download did not end");
    return result;
}

static NSError *download(NSString *hash, BOOL notifyProgress)
{
    return downloadUpdate(package(hash), notifyProgress);
}

static void confirm(void)
{
    call(^{ [module notifyApplicationReady:ignoreResult rejecter:ignoreError]; });
}

static NSDictionary *pendingUpdate(void)
{
    if ([CodePush respondsToSelector:@selector(pendingUpdate)]) {
        return [CodePush pendingUpdate]; // With what happened during the start.
    }
    return [NSUserDefaults.standardUserDefaults dictionaryForKey:@"CODE_PUSH_PENDING_UPDATE"];
}

static NSString *runningBundle(void)
{
    return [NSString stringWithContentsOfURL:[CodePush bundleURL] encoding:NSUTF8StringEncoding error:nil];
}

static int launchNumber(void)
{
    return [NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_LAUNCH"] intValue];
}

// Ends the app and starts it again. The test runs from its beginning, with the next launch number.
static void launchAgain(UIApplicationState state)
{
    if (failures > 0) {
        exit(1);
    }
    setenv("CODEPUSH_TEST_LAUNCH", @(launchNumber() + 1).stringValue.UTF8String, 1);
    setenv("CODEPUSH_TEST_STATE", @(state).stringValue.UTF8String, 1);
    execv(NSBundle.mainBundle.executablePath.UTF8String, *_NSGetArgv());
    abort();
}

static NSData *bytes(NSUInteger length)
{
    return [NSMutableData dataWithLength:length];
}

static NSString *supportDirectory(id self, SEL command)
{
    return NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_DIR"];
}

static NSMutableDictionary<NSString *, dispatch_block_t> *tests;

#define TEST(name) \
    static void name(void); \
    __attribute__((constructor)) static void register_##name(void) { if (!tests) tests = [NSMutableDictionary new]; tests[@#name] = ^{ name(); }; } \
    static void name(void)

#pragma mark - Download

TEST(httpErrorDoesNotBlockTheUpdate)
{
    for (NSNumber *status in @[@404, @503]) {
        serverStatus = status.integerValue;
        serverChunks = @[[@"error page" dataUsingEncoding:NSUTF8StringEncoding]];
        NSError *error = download(@"hash", NO);
        CHECK([error.localizedDescription containsString:status.stringValue], @"No useful error: %@", error);
        CHECK(![CodePush isFailedHash:@"hash"], @"HTTP %@ put the update on the failed list", status);
    }

    serverStatus = 200;
    serverChunks = @[[@"bundle" dataUsingEncoding:NSUTF8StringEncoding]];
    CHECK(!download(@"hash", NO), @"The second download failed");
}

TEST(emptyResponseDoesNotBlockTheUpdate)
{
    serverChunks = @[];
    CHECK(download(@"hash", NO), @"An empty response was accepted");
    CHECK(![CodePush isFailedHash:@"hash"], @"An empty response put the update on the failed list");
}

static BOOL exists(NSString *path)
{
    return [NSFileManager.defaultManager fileExistsAtPath:file(path)];
}

// The address of a download can have a key in it, and apps send errors to their crash reporter.
static void checkErrorWithoutKeys(NSError *error)
{
    NSString *text = [NSString stringWithFormat:@"%@ %@", error.localizedDescription, error.userInfo];
    CHECK(error && ![text containsString:@"SECRET"], @"The key is in the error: %@", text);
    CHECK([text containsString:@"https://updates.test/a/package"], @"The address is not in the error: %@", text);
    CHECK([error.domain isEqualToString:NSURLErrorDomain], @"Domain %@", error.domain);
}

TEST(errorsOfADownloadHaveNoQuery)
{
    NSMutableDictionary *update = [package(@"hash") mutableCopy];
    update[@"downloadUrl"] = @"https://user:SECRET@updates.test/a/package?token=SECRET#SECRET";
    for (NSArray *answer in @[@[@403, @"text"], @[@200, @""], @[@200, @"<html>"]]) {
        serverStatus = [answer[0] integerValue];
        serverChunks = [answer[1] length] ? @[[answer[1] dataUsingEncoding:NSUTF8StringEncoding]] : @[];
        checkErrorWithoutKeys(downloadUpdate(update, NO));
    }
}

static CodePushDownloadHandler *handler(NSInteger bytesPerWrite, void (^done)(void), void (^fail)(NSError *error));

TEST(errorsOfTheSystemHaveNoQuery)
{
    NSString *address = @"https://updates.test/a/package?token=SECRET";
    NSDictionary *userInfo = @{ NSLocalizedDescriptionKey: @"The request timed out.", NSURLErrorFailingURLStringErrorKey: address, NSURLErrorFailingURLErrorKey: [NSURL URLWithString:address],
        NSUnderlyingErrorKey: [NSError errorWithDomain:@"kCFErrorDomainCFNetwork" code:-1001 userInfo:@{ NSURLErrorFailingURLStringErrorKey: address }] };
    __block NSError *result;
    CodePushDownloadHandler *download = handler(100, ^{}, ^(NSError *error) { result = error; });
    [download connection:nil didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorTimedOut userInfo:userInfo]];
    checkErrorWithoutKeys(result);
    CHECK(result.code == NSURLErrorTimedOut && [result.localizedDescription isEqualToString:@"The request timed out."], @"%@", result);
}

static CodePushDownloadHandler *handler(NSInteger bytesPerWrite, void (^done)(void), void (^fail)(NSError *error))
{
    CodePushDownloadHandler *handler = [[CodePushDownloadHandler alloc] init:file(@"download.zip") operationQueue:methodQueue
        progressCallback:^(long long expected, long long received) {} doneCallback:^(BOOL isZip) { done(); } failCallback:fail];
    SlowStream *stream = [[SlowStream alloc] initToMemory];
    stream.bytesPerWrite = bytesPerWrite;
    [stream open];
    handler.outputFileStream = stream;
    return handler;
}

TEST(partialWritesKeepTheFileRight)
{
    NSData *data = [@"0123456789" dataUsingEncoding:NSUTF8StringEncoding];
    CodePushDownloadHandler *download = handler(4, ^{}, ^(NSError *error) { CHECK(NO, @"Failed: %@", error); });
    [download connection:nil didReceiveData:data];
    NSData *written = ((SlowStream *)download.outputFileStream).written;
    CHECK([written isEqualToData:data], @"Wrote %@", [[NSString alloc] initWithData:written encoding:NSUTF8StringEncoding]);
}

TEST(diskThatTakesNothingEndsWithAnError)
{
    __block BOOL isDone = NO;
    __block NSError *result;
    CodePushDownloadHandler *download = handler(0, ^{}, ^(NSError *error) { result = error; isDone = YES; });
    dispatch_async(methodQueue, ^{ [download connection:nil didReceiveData:bytes(10)]; });
    waitUntil(^{ return isDone; }, 2);
    CHECK(isDone, @"The download never ended");
    CHECK(result, @"There is no error object");
}

// The system reports a download that was cut off. Another length is only possible after decompression.
TEST(otherLengthDoesNotStopTheApp)
{
    __block BOOL isDone = NO;
    CodePushDownloadHandler *download = handler(100, ^{ isDone = YES; }, ^(NSError *error) {});
    download.expectedContentLength = 5;
    [download connection:nil didReceiveData:bytes(10)];
    [download connectionDidFinishLoading:nil];
    CHECK(isDone, @"The download was not accepted");
}

#pragma mark - Hash of a full update

static NSString *sha256(NSData *data)
{
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(data.bytes, (CC_LONG)data.length, digest);
    NSMutableString *hash = [NSMutableString new];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        [hash appendFormat:@"%02x", digest[i]];
    }
    return hash;
}

// Lets the server send a zip with one bundle, and returns the hash that the CLI computes for it.
static NSString *serveZip(void)
{
    NSString *folder = [[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:@"release"];
    NSString *zip = [folder stringByAppendingPathExtension:@"zip"];
    NSData *bundle = [@"zipped" dataUsingEncoding:NSUTF8StringEncoding];
    [NSFileManager.defaultManager createDirectoryAtPath:[folder stringByAppendingPathComponent:@"CodePush"] withIntermediateDirectories:YES attributes:nil error:nil];
    [bundle writeToFile:[folder stringByAppendingPathComponent:@"CodePush/main.jsbundle"] atomically:YES];
    [SSZipArchive createZipFileAtPath:zip withContentsOfDirectory:folder];
    serverChunks = @[[NSData dataWithContentsOfFile:zip]];
    NSString *manifest = [NSString stringWithFormat:@"[\"CodePush/main.jsbundle:%@\"]", sha256(bundle)];
    return sha256([manifest dataUsingEncoding:NSUTF8StringEncoding]);
}

static void setOption(id value)
{
    Method method = class_getInstanceMethod(NSBundle.class, @selector(objectForInfoDictionaryKey:));
    id (*original)(id, SEL, NSString *) = (void *)method_getImplementation(method);
    method_setImplementation(method, imp_implementationWithBlock(^id(id self, NSString *key) {
        return [key isEqualToString:@"CodePushVerifyUpdateHash"] ? value : original(self, @selector(objectForInfoDictionaryKey:), key);
    }));
}

static NSString *logOf(dispatch_block_t block)
{
    NSString *path = [[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:@"log"];
    freopen(path.UTF8String, "w", stderr);
    block();
    fflush(stderr);
    return [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:nil];
}

static NSString *const hashWarning = @"does not match its content";

static NSUInteger numberOfLinesWithHashes(NSString *log)
{
    NSPredicate *isAboutHash = [NSPredicate predicateWithFormat:@"SELF CONTAINS 'hash' OR SELF CONTAINS 'main.jsbundle:'"];
    return [[log componentsSeparatedByString:@"\n"] filteredArrayUsingPredicate:isAboutHash].count;
}

TEST(otherHashIsOnlyLoggedByDefault)
{
    serveZip();
    NSString *log = logOf(^{ CHECK(!download(@"other", NO), @"The update was refused"); });
    CHECK([log containsString:hashWarning], @"Nothing in the log: %@", log);
    CHECK(numberOfLinesWithHashes(log) == 1, @"More than one line: %@", log);
    CHECK(![CodePush isFailedHash:@"other"], @"The update is on the failed list");
}

TEST(rightHashIsNotInTheLogByDefault)
{
    NSString *hash = serveZip();
    NSString *log = logOf(^{ NSError *error = download(hash, NO); CHECK(!error, @"%@", error); });
    CHECK(numberOfLinesWithHashes(log) == 0, @"The log has %@", log);
}

TEST(otherHashIsRefusedWithTheOption)
{
    serveZip();
    for (id value in @[@YES, @"true"]) {
        setOption(value);
        CHECK(download(@"other", NO), @"The update was accepted");
    }
}

TEST(rightHashIsAcceptedWithTheOption)
{
    NSString *hash = serveZip();
    setOption(@YES);
    NSString *log = logOf(^{ NSError *error = download(hash, NO); CHECK(!error, @"%@", error); });
    CHECK(![log containsString:hashWarning], @"Warning for a right hash: %@", log);
}

// The server uses the hash of the file for a release that is one file.
TEST(singleFileIsComparedWithItsOwnHash)
{
    NSData *bundle = [@"bundle" dataUsingEncoding:NSUTF8StringEncoding];
    serverChunks = @[bundle];
    CHECK(!download(@"other", NO), @"The update was refused without the option");
    setOption(@YES);
    CHECK(!download(sha256(bundle), NO), @"The right file was refused");
    CHECK(download(@"other", NO), @"Another file was accepted");
}

#pragma mark - Download progress

static void serve(int count, NSTimeInterval delay, BOOL hasLength)
{
    NSMutableArray *chunks = [NSMutableArray new];
    for (int i = 0; i < count; i++) {
        [chunks addObject:bytes(100)];
    }
    serverChunks = chunks;
    serverDelay = delay;
    serverHeaders = hasLength ? @{ @"Content-Length": @(count * 100).stringValue } : nil;
}

// In the New Architecture React Native does not call didUpdateFrame. Nothing calls it here either.
TEST(progressArrivesDuringTheDownload)
{
    serve(10, 0.03, YES);
    download(@"hash", YES);
    CHECK(progressEvents.count >= 5, @"%lu events", progressEvents.count);
    long long last = 0;
    for (NSDictionary *event in progressEvents) {
        CHECK([event[@"totalBytes"] longLongValue] == 1000, @"%@", event);
        CHECK([event[@"receivedBytes"] longLongValue] > last, @"%@ after %lld", event, last);
        last = [event[@"receivedBytes"] longLongValue];
    }
    CHECK(last == 1000, @"The last event has %lld bytes", last);
}

TEST(manyChunksDoNotMakeManyEvents)
{
    // With a pause, because the system joins chunks that come at the same time.
    serve(300, 0.001, YES);
    NSDate *start = [NSDate date];
    download(@"hash", YES);
    NSUInteger frames = -start.timeIntervalSinceNow * 60;
    CHECK(progressEvents.count <= frames + 2, @"%lu events in %lu frames", progressEvents.count, frames);
    CHECK([progressEvents.lastObject[@"receivedBytes"] longLongValue] == 30000, @"%@", progressEvents.lastObject);
}

TEST(lastProgressArrivesWithoutAKnownLength)
{
    serve(1000, 0, NO);
    download(@"hash", YES);
    CHECK([progressEvents.lastObject[@"receivedBytes"] longLongValue] == 100000, @"%@", progressEvents.lastObject);
}

TEST(noProgressWhenNobodyAsksForIt)
{
    serve(5, 0.03, YES);
    download(@"hash", NO);
    CHECK(progressEvents.count <= 1, @"%lu events", progressEvents.count);
}

#pragma mark - Time in the background

static void leaveApp(void)
{
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()];
    RCTSharedApplication().applicationState = UIApplicationStateBackground;
}

// The app is inactive for a moment before it is in the background.
static void leaveScreen(void)
{
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()];
    RCTSharedApplication().applicationState = UIApplicationStateInactive;
}

static void enterBackground(void)
{
    RCTSharedApplication().applicationState = UIApplicationStateBackground;
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationDidEnterBackgroundNotification object:RCTSharedApplication()];
}

static void openApp(void)
{
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillEnterForegroundNotification object:RCTSharedApplication()];
    RCTSharedApplication().applicationState = UIApplicationStateActive;
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationDidBecomeActiveNotification object:RCTSharedApplication()];
    settle();
}

static void installAfter(NSString *hash, CodePushInstallMode mode, int seconds)
{
    install(hash, CodePushInstallModeOnNextRestart); // Puts the files on the disk.
    call(^{ [module installUpdate:package(hash) installMode:mode minimumBackgroundDuration:seconds resolver:ignoreResult rejecter:ignoreError]; });
    settle();
}

static void pass(NSTimeInterval seconds)
{
    waitUntil(^{ return NO; }, seconds);
}

TEST(timeBeforeTheInstallCountsOnResume)
{
    leaveApp();
    pass(1.1);
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    CHECK(reloads == 0, @"Restarted in the background");
    openApp();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(shortTimeInTheBackgroundDoesNotRestart)
{
    leaveApp();
    installAfter(@"new", CodePushInstallModeOnNextResume, 5);
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(earlierTimeInTheBackgroundDoesNotCount)
{
    leaveApp();
    pass(1.1);
    openApp();
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(installInTheBackgroundRestartsThereAfterTheRestOfTheTime)
{
    leaveApp();
    pass(0.7);
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 1);
    CHECK(reloads == 0, @"Restarted too early");
    pass(0.5);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(openingTheAppStopsTheRestartInTheBackground)
{
    leaveApp();
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 1);
    openApp();
    pass(1.2);
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(installInTheForegroundDoesNotRestart)
{
    leaveApp();
    openApp();
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 0);
    pass(0.3);
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(startInTheBackgroundCountsAsTimeInTheBackground)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateBackground);
    }
    pass(1.1);
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    openApp();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(nextRestartAfterNextResumeDoesNotRestartOnResume)
{
    installAfter(@"first", CodePushInstallModeOnNextResume, 0);
    installAfter(@"second", CodePushInstallModeOnNextRestart, 0);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(durationOfTheLastInstallCounts)
{
    installAfter(@"first", CodePushInstallModeOnNextResume, 0);
    installAfter(@"second", CodePushInstallModeOnNextResume, 5);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(nextRestartAfterNextSuspendStopsTheRestartInTheBackground)
{
    installAfter(@"first", CodePushInstallModeOnNextSuspend, 1);
    leaveApp();
    installAfter(@"second", CodePushInstallModeOnNextRestart, 0);
    pass(1.2);
    CHECK(reloads == 0, @"%d restarts", reloads);
}

// iOS often ends an app in the background soon after its restart. That is not a crash of the update.
static void restartInTheBackgroundAndEnd(NSString *hash)
{
    installAfter(hash, CodePushInstallModeOnNextSuspend, 0);
    pass(0.2);
    CHECK(reloads == 1, @"%d restarts", reloads);
    launchAgain(UIApplicationStateActive);
}

TEST(updateStaysWhenTheAppEndsAfterItsStartAndRestartInTheBackground)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() == 1) {
        restartInTheBackgroundAndEnd(@"good");
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
}

TEST(updateStaysWhenTheAppEndsAfterTheUserLeftIt)
{
    if (launchNumber() == 0) {
        leaveApp();
        restartInTheBackgroundAndEnd(@"good");
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
}

TEST(updateThatCrashesAfterARestartInTheBackgroundIsRolledBack)
{
    if (launchNumber() == 0) {
        leaveApp();
        restartInTheBackgroundAndEnd(@"broken");
    }
    if (launchNumber() == 1) {
        launchAgain(UIApplicationStateActive); // It crashes again, now on the screen.
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

TEST(updateThatCrashesWhenTheUserOpensTheAppIsRolledBack)
{
    if (launchNumber() == 0) {
        leaveApp();
        installAfter(@"broken", CodePushInstallModeOnNextSuspend, 0);
        pass(0.2);
        openApp();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

// Without the user, for example when push messages start the app.
static void crashAtEveryStartInTheBackground(void)
{
    if (launchNumber() == 1) {
        leaveApp();
        installAfter(@"broken", CodePushInstallModeOnNextSuspend, 0);
        pass(0.2);
        CHECK(reloads == 1, @"%d restarts", reloads);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() < 8 && [runningBundle() isEqualToString:@"broken"]) {
        launchAgain(UIApplicationStateBackground);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Launch %d still runs %@", launchNumber(), runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

TEST(updateThatCrashesOnlyInTheBackgroundIsRolledBack)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateActive);
    }
    crashAtEveryStartInTheBackground();
}

static void endThreeTimesInTheBackground(void)
{
    if (launchNumber() == 1) {
        leaveApp();
        installAfter(@"good", CodePushInstallModeOnNextSuspend, 0);
        pass(0.2);
        CHECK(reloads == 1, @"%d restarts", reloads);
    }
    if (launchNumber() < 4) {
        launchAgain(launchNumber() == 3 ? UIApplicationStateActive : UIApplicationStateBackground);
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
}

TEST(updateStaysWhenTheAppEndsThreeTimesInTheBackground)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateActive);
    }
    endThreeTimesInTheBackground();
}

// The update waits for the next start, and push messages start the app before the user does.
TEST(waitingUpdateThatCrashesOnlyInTheBackgroundIsRolledBack)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() < 8 && [runningBundle() isEqualToString:@"broken"]) {
        launchAgain(UIApplicationStateBackground);
    }
    CHECK(launchNumber() == 6, @"The update ran in %d launches", launchNumber() - 1);
    CHECK([runningBundle() hasPrefix:@"binary"], @"Launch %d still runs %@", launchNumber(), runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

TEST(waitingUpdateStaysWhenTheAppEndsFourTimesInTheBackground)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() < 5) {
        launchAgain(launchNumber() == 4 ? UIApplicationStateInactive : UIApplicationStateBackground);
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    openApp();
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

// The app runs in the background, then the user opens it. The notifications come in this order.
static void crashAfter(NSArray<NSString *> *notifications)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() == 1) {
        for (NSString *name in notifications) {
            [NSNotificationCenter.defaultCenter postNotificationName:name object:nil];
        }
        launchAgain(UIApplicationStateInactive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
}

TEST(updateThatCrashesWhenItsSceneComesToTheScreenIsRolledBackAtOnce)
{
    crashAfter(@[UISceneWillEnterForegroundNotification]);
}

TEST(updateThatCrashesAfterItsBackgroundStartCameToTheScreenIsRolledBackAtOnce)
{
    crashAfter(@[UIApplicationDidBecomeActiveNotification]);
}

// Without a delay the restart comes before the app is in the background.
TEST(updateStaysWhenTheAppEndsAfterARestartWithoutADelay)
{
    if (launchNumber() == 0) {
        installAfter(@"good", CodePushInstallModeOnNextSuspend, 0);
        leaveScreen();
        pass(0.2);
        CHECK(reloads == 1, @"%d restarts", reloads);
        enterBackground();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
}

// This restart comes before the app is active, but nobody left the app.
TEST(immediateUpdateThatCrashesAtTheStartOfTheAppIsRolledBackAtOnce)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateInactive);
    }
    if (launchNumber() == 1) {
        install(@"broken", CodePushInstallModeImmediate);
        call(^{ [module restartApp:NO resolve:ignoreResult rejecter:ignoreError]; });
        settle();
        CHECK(reloads == 1, @"%d restarts", reloads);
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

// Only a restart in the background counts as interrupted.
TEST(updateThatCrashesAfterARestartOnTheScreenIsRolledBackAtOnce)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        call(^{ [module restartApp:NO resolve:ignoreResult rejecter:ignoreError]; });
        settle();
        CHECK(reloads == 1, @"%d restarts", reloads);
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

#pragma mark - Starts without a report

// Launch 0 installs the update. The user leaves the app and closes it in launch 1 and in those after it.
static void closeTheAppInLaunches1To(int lastLaunch, NSString *hash)
{
    if (launchNumber() == 0) {
        install(hash, CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateInactive);
    }
    if (launchNumber() <= lastLaunch) {
        CHECK([runningBundle() isEqualToString:hash], @"Launch %d runs %@", launchNumber(), runningBundle());
        openApp();
        leaveScreen();
        enterBackground();
        launchAgain(UIApplicationStateInactive);
    }
}

TEST(updateStaysWhenTheUserClosesTheAppFourTimes)
{
    closeTheAppInLaunches1To(4, @"good");
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

TEST(updateThatHangsIsRolledBackAfterFiveStarts)
{
    closeTheAppInLaunches1To(5, @"hangs");
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"hangs"], @"The update is not on the failed list");
}

TEST(updateThatCrashesAfterTheUserClosedTheAppIsRolledBackAtOnce)
{
    closeTheAppInLaunches1To(1, @"broken");
    if (launchNumber() == 2) {
        openApp();
        launchAgain(UIApplicationStateInactive); // It crashes on the screen.
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
}

// RCTFatal writes this line before it calls the error handler. In the New Architecture the app can stay open after it.
static void failWithMessage(RCTLogLevel level, NSString *message)
{
    RCTGetLogFunction()(level, RCTLogSourceNative, nil, nil, [@"Unhandled JS Exception: " stringByAppendingString:message]);
}

static void failInJavaScript(RCTLogLevel level)
{
    failWithMessage(level, @"Error: a timer");
}

static void closeTheAppAfterAnError(RCTLogLevel level)
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateInactive);
    }
    if (launchNumber() == 1) {
        failInJavaScript(level);
        openApp();
        leaveScreen();
        enterBackground();
        launchAgain(UIApplicationStateInactive);
    }
}

TEST(updateWithAFatalErrorIsRolledBackAlthoughTheUserClosedTheApp)
{
    closeTheAppAfterAnError(RCTLogLevelFatal);
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"update"], @"The broken update is not on the failed list");
}

TEST(updateWithAnotherErrorStays)
{
    closeTheAppAfterAnError(RCTLogLevelError);
    CHECK([runningBundle() isEqualToString:@"update"], @"Runs %@", runningBundle());
}

TEST(fatalErrorOfTheVersionBeforeDoesNotCount)
{
    if (launchNumber() == 0) {
        install(@"running", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"waiting", CodePushInstallModeOnNextRestart);
        failInJavaScript(RCTLogLevelFatal);
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"waiting"], @"Runs %@", runningBundle());
    CHECK(pendingUpdate() && !pendingUpdate()[@"hasFatalError"], @"Pending: %@", pendingUpdate());
}

#pragma mark - Fatal error in an app with its own fatal handler

// Some crash reporters only send the error, and the app goes on.
static void failInAnAppThatGoesOn(void)
{
    RCTSetFatalHandler(^(NSError *error) {});
    failInJavaScript(RCTLogLevelFatal);
}

static void closeTheApp(void)
{
    leaveScreen();
    enterBackground();
    launchAgain(UIApplicationStateInactive);
}

static void checkThatItStays(NSString *hash)
{
    CHECK([runningBundle() isEqualToString:hash], @"Launch %d runs %@", launchNumber(), runningBundle());
    CHECK(![CodePush isFailedHash:hash], @"The good update is on the failed list");
}

TEST(handledErrorBeforeALateFirstScreenDoesNotBlockTheUpdate)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateInactive);
    }
    openApp();
    [CodePush bundleURL]; // The content that every test starts with is gone.
    failInAnAppThatGoesOn();
    pass(1.3);
    CHECK(reloads == 0, @"%d restarts", reloads);
    checkThatItStays(@"good");
    showContent();
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

// The error comes before the first screen or after it.
TEST(handledErrorsDoNotBlockAnUpdateWithAFirstScreen)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateInactive);
    }
    checkThatItStays(@"good");
    if (launchNumber() < 5) {
        openApp();
        if (launchNumber() % 2) {
            showContent();
        }
        failInAnAppThatGoesOn();
        showContent();
        closeTheApp();
    }
}

TEST(handledErrorOfTheVersionBeforeDoesNotBlockTheNewUpdate)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeImmediate);
        restart(NO);
        CHECK(reloads == 1, @"%d restarts", reloads);
        failInAnAppThatGoesOn(); // The old bundle, while it is taken down.
        pass(1.3);
        CHECK(reloads == 1, @"%d restarts", reloads);
        showContent();
        closeTheApp();
    }
    checkThatItStays(@"second");
}

// As often as in 9.1.0-beta.2. Starts in the background come first, for example for push messages.
static void checkTwoStartsOnTheScreenAfter(int backgroundStarts)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() <= backgroundStarts) {
        launchAgain(launchNumber() < backgroundStarts ? UIApplicationStateBackground : UIApplicationStateInactive);
    }
    if (launchNumber() < 8 && [runningBundle() isEqualToString:@"broken"]) {
        openApp();
        failInAnAppThatGoesOn();
        closeTheApp();
    }
    int starts = launchNumber() - 1 - backgroundStarts;
    CHECK(starts == 2, @"The update ran in %d launches on the screen", starts);
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

TEST(updateWithOnlyAHandledErrorIsRolledBackAfterTwoStarts) { checkTwoStartsOnTheScreenAfter(0); }
TEST(updateWithOnlyAHandledErrorHasTwoStartsAfterOneInTheBackground) { checkTwoStartsOnTheScreenAfter(1); }
TEST(updateWithOnlyAHandledErrorHasTwoStartsAfterTwoInTheBackground) { checkTwoStartsOnTheScreenAfter(2); }

// A start in the background never has a first screen.
TEST(handledErrorsInTheBackgroundDoNotLowerTheLimit)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    checkThatItStays(@"good");
    if (launchNumber() < 5) {
        failInAnAppThatGoesOn();
        launchAgain(UIApplicationStateBackground);
    }
}

TEST(fatalErrorIsLoggedOnceAfterManyRestarts)
{
    __block int lines = 0;
    RCTAddLogFunction(^(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message) { lines++; });
    install(@"new", CodePushInstallModeOnNextRestart);
    restart(NO);
    RCTLogFunction function = RCTGetLogFunction();
    confirm();
    showContent(); // The second restart waits for it.
    settle();
    install(@"newer", CodePushInstallModeOnNextRestart);
    restart(NO);
    CHECK(reloads == 2, @"%d restarts", reloads);
    CHECK(function == RCTGetLogFunction(), @"One more log function at each restart");
    failInJavaScript(RCTLogLevelFatal);
    CHECK(lines == 1, @"%d lines", lines);
}

#pragma mark - Fatal error that leaves an empty screen

// The messages of React Native 0.77 to 0.89 for an error while the bundle loads, and for one in a component.
static NSString *const LoadError = @"[runtime not ready]: Error: thrown at the top";
static NSString *const RenderError = @"Error: thrown in a component\n\nThis error is located at:\n    at App";

static const NSTimeInterval MoreThanTheWaitAfterAnError = 3.3;

static NSDictionary *nextReport(void);

// Launch 1 runs "first", which reported ready. Launch 2 is the first start of "second".
static void startSecondUpdateInLaunch2(UIApplicationState state)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeOnNextRestart);
        launchAgain(state);
    }
    [CodePush bundleURL]; // The content that every test starts with is gone.
}

static void checkThatItStaysInThisStart(void)
{
    CHECK(reloads == 0, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"second"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"second"], @"The update is on the failed list");
}

static void checkThatTheVersionBeforeComes(NSString *message, NSTimeInterval wait, BOOL hasHandler)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (hasHandler) {
        RCTSetFatalHandler(^(NSError *error) {});
    }
    failWithMessage(RCTLogLevelFatal, message);
    failWithMessage(RCTLogLevelFatal, message); // React Native can log the same error twice.
    CHECK(reloads == 0, @"Did not wait for the end of the app");
    pass(wait);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"second"], @"The broken update is not on the failed list");
    NSDictionary *report = nextReport();
    CHECK([report[@"status"] isEqualToString:@"DeploymentFailed"], @"Report: %@", report);
    CHECK(!nextReport(), @"There is a second report");
}

TEST(errorWhileTheBundleLoadsShowsTheVersionBefore) { checkThatTheVersionBeforeComes(LoadError, MoreThanTheWaitAfterAnError, NO); }
TEST(errorInAComponentShowsTheVersionBefore) { checkThatTheVersionBeforeComes(RenderError, MoreThanTheWaitAfterAnError, NO); }
TEST(handledErrorWhileTheBundleLoadsShowsTheVersionBefore) { checkThatTheVersionBeforeComes(LoadError, MoreThanTheWaitAfterAnError, YES); }
TEST(handledErrorInAComponentShowsTheVersionBefore) { checkThatTheVersionBeforeComes(RenderError, MoreThanTheWaitAfterAnError, YES); }

// For example in a timer. The app can go on, and its first screen can come later.
TEST(errorThatDoesNotEmptyTheScreenDoesNotReload)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failInJavaScript(RCTLogLevelFatal);
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

// In versions after React Native 0.77 the JavaScript runs on, so a bundle that registered its app first can show it.
TEST(contentAfterAnErrorWhileTheBundleLoadsKeepsTheUpdate)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(2);
    showContent();
    pass(1.3);
    checkThatItStaysInThisStart();
}

TEST(reportAfterAFatalErrorKeepsTheUpdate)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, RenderError);
    confirm();
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
}

TEST(errorInAComponentAfterTheFirstScreenDoesNotReload)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    showContent();
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
}

// An app with scenes has no screen there, so an empty one proves nothing.
TEST(errorWhileTheBundleLoadsInTheBackgroundDoesNotReload)
{
    startSecondUpdateInLaunch2(UIApplicationStateBackground);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
}

TEST(errorOfTheVersionOfTheStoreDoesNotReload)
{
    [CodePush bundleURL];
    install(@"waiting", CodePushInstallModeOnNextRestart);
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 0, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"waiting"], @"Runs %@", runningBundle());
}

// The reload of someone else starts over, for example that of the fatal handler of the app.
TEST(waitAfterAFatalErrorEndsWithAReload)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(0.5);
    install(@"third", CodePushInstallModeImmediate);
    restart(NO); // Waits for the first screen.
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
    [CodePush bundleURL];
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"third"], @"Runs %@", runningBundle());
}

TEST(appReloadsOnlyOnceAfterFatalErrors)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);
    failWithMessage(RCTLogLevelFatal, RenderError); // The version before is broken too.
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);

    showContent();
    install(@"third", CodePushInstallModeImmediate);
    restart(NO);
    CHECK(reloads == 2, @"%d restarts", reloads);
    [CodePush bundleURL];
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 2, @"%d restarts", reloads);
}

// After a restart, React Native lets the old bundle finish its work, and only then it invalidates the old module.
static void restartIntoASlowUpdate(BOOL hasHandler)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    confirm();
    install(@"second", CodePushInstallModeImmediate);
    if (hasHandler) {
        RCTSetFatalHandler(^(NSError *error) {});
    }
    invalidateIsLate = YES;
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

static void checkErrorOfTheOldBundle(BOOL hasHandler)
{
    restartIntoASlowUpdate(hasHandler);
    failWithMessage(RCTLogLevelFatal, RenderError);
    call(^{ [moduleInvalidatedLate invalidate]; });
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);
    checkThatItStays(@"second");
    CHECK(!pendingUpdate()[@"hadAnyError"], @"The record of the new update has the error: %@", pendingUpdate());
}

TEST(errorOfTheOldBundleDoesNotTakeTheNewUpdateAway) { checkErrorOfTheOldBundle(YES); }
TEST(unhandledErrorOfTheOldBundleDoesNotTakeTheNewUpdateAway) { checkErrorOfTheOldBundle(NO); }

TEST(errorOfTheNewUpdateAfterARestartShowsTheVersionBefore)
{
    restartIntoASlowUpdate(YES);
    call(^{ [moduleInvalidatedLate invalidate]; });
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 2, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

// The old bundle has run to its end, so this error is always one of the new bundle.
TEST(loadErrorOfTheNewUpdateCountsWhileTheOldModuleIsThere)
{
    restartIntoASlowUpdate(YES);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 2, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

static void (*saveValue)(id self, SEL command, id value, NSString *key);

static void saveRecordSlowly(id self, SEL command, id value, NSString *key)
{
    if (value && [key hasPrefix:@"CODE_PUSH_"]) {
        [NSThread sleepForTimeInterval:0.3];
    }
    saveValue(self, command, value, key);
}

TEST(errorDuringTheReportDoesNotBringTheRecordBack)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 3) {
        checkThatItStays(@"second");
        CHECK(!pendingUpdate(), @"The record is back: %@", pendingUpdate());
        return;
    }
    RCTSetFatalHandler(^(NSError *error) {});
    saveValue = (void *)method_setImplementation(class_getInstanceMethod(NSUserDefaults.class, @selector(setObject:forKey:)), (IMP)saveRecordSlowly);
    dispatch_group_t group = dispatch_group_create();
    dispatch_group_async(group, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ failInJavaScript(RCTLogLevelFatal); });
    [NSThread sleepForTimeInterval:0.1];
    confirm();
    dispatch_group_wait(group, DISPATCH_TIME_FOREVER);
    CHECK(!pendingUpdate(), @"The record is back: %@", pendingUpdate());
    launchAgain(UIApplicationStateActive);
}

// The user comes back before the first check ends. Only the check of this moment may decide.
TEST(oldCheckDoesNotEndTheWaitAfterTheUserComesBack)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(0.5);
    leaveScreen();
    enterBackground();
    pass(1.5);
    openApp();
    pass(2); // The old check was after the first of them.
    showContent();
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
}

TEST(moreErrorsDoNotMakeTheWaitLonger)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    for (int i = 0; i < 2; i++) {
        pass(1.2);
        failWithMessage(RCTLogLevelFatal, RenderError);
    }
    pass(MoreThanTheWaitAfterAnError - 2.4);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

// The main thread is busy until the time of the check is over, and then something reloads the app.
TEST(reloadEndsACheckThatIsDueInThisMoment)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(0.5);
    [NSThread sleepForTimeInterval:MoreThanTheWaitAfterAnError];
    [NSNotificationCenter.defaultCenter postNotificationName:@"RCTTriggerReloadCommandNotification" object:nil];
    [CodePush bundleURL];
    pass(0.5);
    checkThatItStaysInThisStart();
}

TEST(checkDoesNotRunAfterTheContentWasThere)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(1);
    showContent();
    pass(0.5);
    [CodePush bundleURL]; // A second host asks for its bundle, so there is no content again.
    pass(MoreThanTheWaitAfterAnError - 1.5);
    checkThatItStaysInThisStart();
}

// The app makes a new React Native host itself, without the reload command.
TEST(checkOfAnEarlierUpdateDoesNotTakeTheNextOneAway)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(0.5);
    install(@"third", CodePushInstallModeOnNextRestart);
    [CodePush bundleURL];
    startModule();
    CHECK([pendingUpdate()[@"isLoading"] boolValue], @"Pending: %@", pendingUpdate());
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 0, @"%d restarts", reloads);
    checkThatItStays(@"third");
}

// The record belongs to the new update as soon as its bundle is chosen. The reload command comes after that.
TEST(errorOfTheOldBundleJustBeforeTheReloadDoesNotCount)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    confirm();
    install(@"second", CodePushInstallModeImmediate);
    RCTSetFatalHandler(^(NSError *error) {});
    Method method = class_getInstanceMethod(RCTBundleManager.class, @selector(setBundleURL:));
    void (*original)(id, SEL, NSURL *) = (void *)method_getImplementation(method);
    __block int errors = 0;
    method_setImplementation(method, imp_implementationWithBlock(^(id self, NSURL *url) {
        errors++;
        failWithMessage(RCTLogLevelFatal, RenderError);
        original(self, @selector(setBundleURL:), url);
    }));
    restart(NO);
    CHECK(reloads == 1 && errors == 1, @"%d restarts, %d errors", reloads, errors);
    CHECK(pendingUpdate() && !pendingUpdate()[@"hadAnyError"], @"The record of the new update has the error: %@", pendingUpdate());
}

#pragma mark - An app that listens to the user defaults on the main queue

static id observerOnTheMainQueue, observerOnTheSameThread;
static dispatch_block_t duringTheFirstWriteOnMain;
static dispatch_semaphore_t otherThreadWrites;

// A write on another thread now waits until the main thread has run the block.
static void listenToTheUserDefaults(void)
{
    otherThreadWrites = dispatch_semaphore_create(0);
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    observerOnTheSameThread = [center addObserverForName:NSUserDefaultsDidChangeNotification object:nil queue:nil usingBlock:^(NSNotification *note) {
        if (!NSThread.isMainThread) {
            dispatch_semaphore_signal(otherThreadWrites);
        } else if (duringTheFirstWriteOnMain) {
            dispatch_block_t block = duringTheFirstWriteOnMain;
            duringTheFirstWriteOnMain = nil;
            block();
        }
    }];
    observerOnTheMainQueue = [center addObserverForName:NSUserDefaultsDidChangeNotification object:nil queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {}];
}

static void stopListening(void)
{
    [NSNotificationCenter.defaultCenter removeObserver:observerOnTheSameThread];
    [NSNotificationCenter.defaultCenter removeObserver:observerOnTheMainQueue];
}

static dispatch_block_t endIfFrozen(NSString *name)
{
    dispatch_block_t end = dispatch_block_create(0, ^{
        printf("The app is frozen: %s\n", name.UTF8String);
        _exit(1);
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), end);
    return end;
}

// The main thread comes while the other one writes, and the other way round.
static void checkNoFreeze(NSString *name, dispatch_block_t prepare, dispatch_block_t onMain, dispatch_block_t onOtherThread)
{
    for (int isMainFirst = 0; isMainFirst < 2; isMainFirst++) {
        prepare();
        settle();
        listenToTheUserDefaults();
        __block BOOL isDone = NO;
        dispatch_block_t otherThread = ^{
            dispatch_async(methodQueue, ^{
                onOtherThread();
                isDone = YES;
            });
        };
        dispatch_block_t end = endIfFrozen([NSString stringWithFormat:@"%@, %@ writes first", name, isMainFirst ? @"the main thread" : @"the other thread"]);
        if (isMainFirst) {
            duringTheFirstWriteOnMain = ^{
                otherThread();
                [NSThread sleepForTimeInterval:0.1];
            };
            onMain();
            CHECK(!duringTheFirstWriteOnMain, @"%@: the main thread wrote nothing", name);
        } else {
            otherThread();
            CHECK(dispatch_semaphore_wait(otherThreadWrites, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0, @"%@: the other thread wrote nothing", name);
            onMain();
        }
        waitUntil(^{ return isDone; }, 5);
        dispatch_block_cancel(end);
        stopListening();
    }
}

static NSString *failedHash(NSDictionary *report);

// Everything that the library saves on the main thread, against one on another thread. An update is loading before each one.
static void checkNoFreezeWith(dispatch_block_t prepare, dispatch_block_t onOtherThread)
{
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    NSDictionary<NSString *, dispatch_block_t> *onMain = @{
        @"the user leaves": ^{ [center postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()]; },
        @"the user comes back": ^{ [center postNotificationName:UIApplicationDidBecomeActiveNotification object:RCTSharedApplication()]; },
        @"start": ^{ [CodePush registerStartOfPendingUpdate]; },
        @"rollback": ^{ [CodePush rollbackPackage]; },
        @"clearUpdates": ^{ [CodePush clearUpdates]; },
        @"refused update": ^{ [CodePushTelemetryManager saveRollbackReport:package(@"refused on main")]; },
    };
    for (NSString *name in onMain) {
        checkNoFreeze(name, ^{
            [CodePush clearUpdates];
            install(@"update", CodePushInstallModeOnNextRestart);
            [CodePush bundleURL];
            [CodePush registerStartOfPendingUpdate];
            if ([@[@"the user comes back", @"start"] containsObject:name]) {
                [center postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()];
            }
            prepare();
        }, onMain[name], onOtherThread);
    }
}

static const dispatch_block_t nothing = ^{};

static void prepareARollbackReport(void)
{
    [CodePushTelemetryManager saveRollbackReport:package(@"refused")];
    while ([CodePushTelemetryManager getSavedRollbackReport]) {}
}

static NSDictionary *rollbackReport(void)
{
    return @{ @"status": @"DeploymentFailed", @"package": package(@"refused") };
}

TEST(errorDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ failInJavaScript(RCTLogLevelFatal); }); }
TEST(handledErrorDoesNotFreezeTheApp) { RCTSetFatalHandler(^(NSError *error) {}); checkNoFreezeWith(nothing, ^{ failInJavaScript(RCTLogLevelFatal); }); }
TEST(reportOfTheUpdateDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [module notifyApplicationReady:ignoreResult rejecter:ignoreError]; }); }
TEST(reportWithAWaitingUpdateDoesNotFreezeTheApp)
{
    checkNoFreezeWith(nothing, ^{
        [module installUpdate:package(@"update") installMode:CodePushInstallModeOnNextRestart minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError];
        [module notifyApplicationReady:ignoreResult rejecter:ignoreError];
    });
}
TEST(wayBackToAnEarlierRecordDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [CodePush restorePendingUpdate:@{ @"hash": @"update" }]; }); }
TEST(refusedUpdateDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [CodePush saveFailedUpdate:package(@"refused") failureReason:CodePushFailureWrongHash]; }); }
TEST(clearFailedUpdateDoesNotFreezeTheApp)
{
    checkNoFreezeWith(^{ [CodePush saveFailedUpdate:package(@"refused") failureReason:CodePushFailureWrongHash]; },
                      ^{ [module clearFailedUpdate:@"refused" resolve:ignoreResult reject:ignoreError]; });
}
TEST(latestRollbackInfoDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [module setLatestRollbackInfo:@"refused" resolve:ignoreResult reject:ignoreError]; }); }
TEST(savedRollbackReportDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [CodePushTelemetryManager saveRollbackReport:package(@"refused")]; }); }
TEST(rollbackReportThatArrivesDoesNotFreezeTheApp) { checkNoFreezeWith(^{ prepareARollbackReport(); }, ^{ [module recordStatusReported:rollbackReport()]; }); }
TEST(rollbackReportThatFailsDoesNotFreezeTheApp) { checkNoFreezeWith(^{ prepareARollbackReport(); }, ^{ [module saveStatusReportForRetry:rollbackReport()]; }); }
TEST(otherReportDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [module recordStatusReported:@{ @"appVersion": @"1.0.0" }]; }); }
TEST(otherReportThatFailsDoesNotFreezeTheApp) { checkNoFreezeWith(nothing, ^{ [module saveStatusReportForRetry:@{ @"appVersion": @"1.0.0" }]; }); }

static void setReportErrors(id value);

// The stack comes with the error that React Native gives to the fatal handler.
static void failWithAnErrorToSave(void)
{
    failInJavaScript(RCTLogLevelFatal);
    RCTGetFatalHandler()([NSError errorWithDomain:@"test" code:0 userInfo:@{ NSLocalizedDescriptionKey: @"Unhandled JS Exception: Error: a timer" }]);
}

TEST(errorToReportDoesNotFreezeTheApp)
{
    setReportErrors(@YES);
    RCTSetFatalHandler(^(NSError *error) {});
    checkNoFreezeWith(nothing, ^{ failWithAnErrorToSave(); });
    // Alone, because above the first write is only the mark of the error. Only the first error of an update is saved.
    checkNoFreezeWith(nothing, ^{
        [CodePushTelemetryManager saveError:[NSError errorWithDomain:@"test" code:0 userInfo:nil] ofUpdate:NSUUID.UUID.UUIDString];
    });
}

// The removal of the saved errors on both threads.
TEST(removalOfErrorsDoesNotFreezeTheApp)
{
    setReportErrors(@YES);
    checkNoFreezeWith(^{
        for (NSString *hash in @[@"update", @"earlier"]) {
            [CodePushTelemetryManager saveError:[NSError errorWithDomain:@"test" code:0 userInfo:nil] ofUpdate:hash];
        }
    }, ^{ [CodePushTelemetryManager removeErrorsOfUpdatesExcept:@"update"]; });
}

TEST(libraryValueDoesNotFreezeTheApp)
{
    __block int number = 0;
    checkNoFreezeWith(nothing, ^{ [module setLibraryValue:@"key" value:@(number++).stringValue resolve:ignoreResult reject:ignoreError]; });
    checkNoFreeze(@"value on the main thread", nothing,
                  ^{ [module setLibraryValue:@"main" value:@(number++).stringValue resolve:ignoreResult reject:ignoreError]; },
                  ^{ [module setLibraryValue:@"key" value:@(number++).stringValue resolve:ignoreResult reject:ignoreError]; });
}

// The first use of the configuration saves the id of the phone. Until the class is ready, every other thread waits for it.
TEST(beforeTheStart_firstUseOfTheConfigurationDoesNotFreezeTheApp)
{
    listenToTheUserDefaults();
    dispatch_block_t end = endIfFrozen(@"first use of the configuration");
    __block NSString *identifier;
    dispatch_async(methodQueue, ^{ identifier = [CodePushConfig current].configuration[@"clientUniqueId"]; });
    CHECK(dispatch_semaphore_wait(otherThreadWrites, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0, @"The other thread wrote nothing");
    NSString *identifierOnMain = [CodePushConfig current].configuration[@"clientUniqueId"];
    waitUntil(^BOOL { return identifier != nil; }, 5);
    dispatch_block_cancel(end);
    NSString *saved = [NSUserDefaults.standardUserDefaults stringForKey:@"clientUniqueId"];
    CHECK(identifier && [identifier isEqualToString:identifierOnMain] && [identifier isEqualToString:saved], @"%@, %@, %@", identifier, identifierOnMain, saved);
}

static void saveFirstListSlowly(id self, SEL command, id value, NSString *key)
{
    static atomic_int writes;
    if ([key isEqualToString:@"CODE_PUSH_UNREPORTED_ROLLBACKS"] && atomic_fetch_add(&writes, 1) == 0) {
        [NSThread sleepForTimeInterval:0.5];
    }
    saveValue(self, command, value, key);
}

// The write of the first thread comes last, and it does not know of the second update.
TEST(twoThreadsDoNotLoseARollbackReport)
{
    prepareARollbackReport();
    saveValue = (void *)method_setImplementation(class_getInstanceMethod(NSUserDefaults.class, @selector(setObject:forKey:)), (IMP)saveFirstListSlowly);
    dispatch_async(methodQueue, ^{ [module recordStatusReported:rollbackReport()]; });
    [NSThread sleepForTimeInterval:0.1];
    [CodePushTelemetryManager saveRollbackReport:package(@"second")];
    CHECK(![CodePushTelemetryManager hasSavedRollbackReport:@"refused"], @"The report that arrived is still there during the write");
    settle();
    NSArray *saved = [NSUserDefaults.standardUserDefaults arrayForKey:@"CODE_PUSH_UNREPORTED_ROLLBACKS"];
    CHECK([[saved valueForKey:@"packageHash"] isEqual:@[@"second"]], @"Saved: %@", saved);
    CHECK([failedHash(nextReport()) isEqualToString:@"second"], @"The second rollback is not reported");
}

TEST(otherRootViewWithLateContentKeepsTheUpdate)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    RCTSetFatalHandler(^(NSError *error) {});
    failWithMessage(RCTLogLevelFatal, RenderError);
    pass(2.5);
    showContent();
    pass(1);
    checkThatItStaysInThisStart();
}

static void failAndLeave(void)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(0.5);
    leaveScreen();
    enterBackground();
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 0, @"Reloaded in the background");
}

TEST(userWhoComesBackToAnEmptyScreenGetsTheVersionBefore)
{
    failAndLeave();
    openApp();
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

TEST(updateThatFailedInTheBackgroundGoesAwayWhenTheUserOpensTheApp)
{
    startSecondUpdateInLaunch2(UIApplicationStateBackground);
    failWithMessage(RCTLogLevelFatal, LoadError);
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 0, @"Reloaded in the background");
    openApp();
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

// The content gets the whole time again, because there can be none in the background.
TEST(contentAfterTheUserComesBackKeepsTheUpdate)
{
    failAndLeave();
    openApp();
    pass(2);
    showContent();
    pass(1.3);
    [CodePush bundleURL]; // A second host asks for its bundle.
    openApp();
    pass(MoreThanTheWaitAfterAnError);
    checkThatItStaysInThisStart();
}

TEST(anotherUpdateStaysWhenTheUserComesBack)
{
    failAndLeave();
    install(@"third", CodePushInstallModeOnNextRestart);
    openApp();
    pass(MoreThanTheWaitAfterAnError);
    CHECK(reloads == 0, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"third"] && ![CodePush isFailedHash:@"third"], @"Runs %@", runningBundle());
}

#pragma mark - Download of an update that is on the disk

static NSString *bundleOnDisk(NSString *hash)
{
    return [NSString stringWithContentsOfFile:file([hash stringByAppendingPathComponent:@"app.jsbundle"]) encoding:NSUTF8StringEncoding error:nil];
}

// "first" runs, "second" waits for the restart, and the server offers "first" again. The block makes that download fail.
static void checkTheWayBackAfter(dispatch_block_t failedDownload)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeOnNextRestart);
        failedDownload();
        CHECK([bundleOnDisk(@"first") isEqualToString:@"first"], @"The update to go back to has the bundle %@", bundleOnDisk(@"first"));
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 2) {
        CHECK([runningBundle() isEqualToString:@"second"], @"Runs %@", runningBundle());
        launchAgain(UIApplicationStateActive); // It crashes.
    }
    CHECK([runningBundle() isEqualToString:@"first"], @"After the rollback runs %@", runningBundle());
}

TEST(downloadWithAnHttpErrorKeepsTheUpdateToGoBackTo)
{
    checkTheWayBackAfter(^{
        serverStatus = 503;
        serverChunks = @[[@"error page" dataUsingEncoding:NSUTF8StringEncoding]];
        CHECK(download(@"first", NO), @"The download did not fail");
    });
}

TEST(refusedDownloadKeepsTheUpdateToGoBackTo)
{
    checkTheWayBackAfter(^{
        setOption(@YES);
        serverChunks = @[[@"login page" dataUsingEncoding:NSUTF8StringEncoding]];
        CHECK(download(@"first", NO), @"The download did not fail");
        serveZip();
        CHECK(download(@"first", NO), @"The download did not fail");
    });
}

TEST(endOfTheAppDuringADownloadKeepsTheUpdateToGoBackTo)
{
    checkTheWayBackAfter(^{
        serverChunks = @[bytes(10), bytes(10)];
        serverDelay = 1;
        call(^{ [module downloadUpdate:package(@"first") notifyProgress:NO resolver:ignoreResult rejecter:ignoreError]; });
        pass(0.3);
    });
}

TEST(completeDownloadReplacesTheOldFiles)
{
    install(@"first", CodePushInstallModeOnNextRestart);
    [@"old" writeToFile:file(@"first/old.png") atomically:YES encoding:NSUTF8StringEncoding error:nil];
    serverChunks = @[[@"again" dataUsingEncoding:NSUTF8StringEncoding]];
    NSError *error = download(@"first", NO);
    CHECK(!error, @"%@", error);
    CHECK([bundleOnDisk(@"first") isEqualToString:@"again"], @"The bundle is %@", bundleOnDisk(@"first"));
    CHECK(![NSFileManager.defaultManager fileExistsAtPath:file(@"first/old.png")], @"A file of the old download is still there");
    NSArray *names = [[NSFileManager.defaultManager contentsOfDirectoryAtPath:file(@"") error:nil] sortedArrayUsingSelector:@selector(compare:)];
    CHECK([names isEqual:(@[@"codepush.json", @"first"])], @"On the disk: %@", names);
}

TEST(leftoversOfADownloadAreRemovedAtTheNextStart)
{
    NSArray *leftovers = @[@"download.zip", @"unzipped/file", @"new-update/file", @"new-update/of-an-earlier-launch/file"];
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        for (NSString *name in leftovers) {
            [NSFileManager.defaultManager createDirectoryAtPath:file(name).stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
            [@"x" writeToFile:file(name) atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }
        launchAgain(UIApplicationStateActive);
    }
    for (NSString *name in leftovers) {
        CHECK(![NSFileManager.defaultManager fileExistsAtPath:file(name)], @"%@ is still there", name);
    }
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

#pragma mark - Two downloads at the same time

// Like a download of JavaScript that a restart took away: it goes on, and its method queue is not that of the new module.
@interface HeldDownload : NSObject
@property NSString *path;
@property BOOL isDone;
@property NSError *error;
@end

@implementation HeldDownload
+ (HeldDownload *)of:(NSString *)hash path:(NSString *)path
{
    HeldDownload *download = [HeldDownload new];
    download.path = path;
    NSMutableDictionary *update = [package(hash) mutableCopy];
    update[@"downloadUrl"] = [@"https://updates.test" stringByAppendingString:path];
    serverHeaders = @{ @"Content-Type": @"application/zip" }; // Without it the system keeps the first data back to guess the type.
    call(^{
        [module downloadUpdate:update notifyProgress:NO resolver:^(id package) { download.isDone = YES; }
                      rejecter:^(NSString *code, NSString *message, NSError *error) { download.error = error; download.isDone = YES; }];
    });
    waitUntil(^BOOL { @synchronized (FakeServer.class) { return heldRequests[path] != nil; } }, 5);
    settle();
    return download;
}
// Also from a queue that the download does not use.
- (void)end:(SEL)how
{
    [heldRequests[self.path] performSelector:how onThread:serverThread withObject:nil waitUntilDone:NO];
    NSDate *end = [NSDate dateWithTimeIntervalSinceNow:5];
    while (!self.isDone && end.timeIntervalSinceNow > 0) {
        [NSThread sleepForTimeInterval:0.01];
    }
    CHECK(self.isDone, @"The download %@ did not end", self.path);
}
@end

static void restartWithAWaitingUpdate(void)
{
    install(@"waiting", CodePushInstallModeOnNextRestart);
    methodQueue = dispatch_queue_create("CodePush 2", DISPATCH_QUEUE_SERIAL);
    dispatch_queue_set_specific(methodQueue, "new", "new", NULL);
    [module restartApp:NO resolve:ignoreResult rejecter:ignoreError];
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

static void checkIsComplete(NSString *hash, NSError *error)
{
    CHECK(!error, @"The download failed: %@", error);
    CHECK(![CodePush isFailedHash:hash], @"The good update is on the failed list");
    NSString *bundle = [NSString stringWithContentsOfFile:file([hash stringByAppendingPathComponent:@"CodePush/main.jsbundle"]) encoding:NSUTF8StringEncoding error:nil];
    CHECK([bundle isEqualToString:@"zipped"], @"The bundle is %@", bundle);
    CHECK(![NSFileManager.defaultManager fileExistsAtPath:file(@"new-update")], @"Files of a download are left");
}

// The first download breaks at the moment in which the second one calls the method.
static void breakTheFirstDownloadWhenTheSecondCalls(SEL selector)
{
    NSString *hash = serveZip();
    HeldDownload *first = [HeldDownload of:hash path:@"/held"];
    restartWithAWaitingUpdate();

    Method method = class_getClassMethod(CodePushUpdateUtils.class, selector);
    void *(*original)(id, SEL, id, id, NSError **) = (void *)method_getImplementation(method); // An object or a BOOL.
    method_setImplementation(method, imp_implementationWithBlock(^void *(id self, id a, id b, NSError **error) {
        if (dispatch_get_specific("new") && !first.isDone) {
            [first end:@selector(breakOff)];
        }
        return original(self, selector, a, b, error);
    }));
    NSError *error = download(hash, NO);
    CHECK(first.error, @"The first download did not break");
    checkIsComplete(hash, error);
}

TEST(downloadThatBreaksWhileAnotherOneIsUnzippedDoesNotMatter)
{
    breakTheFirstDownloadWhenTheSecondCalls(@selector(copyEntriesInFolder:destFolder:error:));
}

TEST(downloadThatBreaksWhileAnotherOneIsCheckedDoesNotMatter)
{
    breakTheFirstDownloadWhenTheSecondCalls(@selector(findMainBundleInFolder:expectedFileName:error:));
}

TEST(downloadThatEndsWhileAnotherOneIsLoadedDoesNotMatter)
{
    NSString *hash = serveZip();
    HeldDownload *first = [HeldDownload of:hash path:@"/held1"];
    restartWithAWaitingUpdate();
    HeldDownload *second = [HeldDownload of:hash path:@"/held2"];
    [first end:@selector(finish)];
    [second end:@selector(finish)];
    CHECK(!first.error, @"The first download failed: %@", first.error);
    checkIsComplete(hash, second.error);
}

TEST(cleanupKeepsADownloadOfThisLaunch)
{
    NSString *hash = serveZip();
    HeldDownload *download = [HeldDownload of:hash path:@"/held"];
    [CodePushPackage performSelector:NSSelectorFromString(@"removeUnfinishedDownloads")];
    [download end:@selector(finish)];
    checkIsComplete(hash, download.error);
}

// The folder of all downloads goes away with the last one, in the moment in which the next one makes its folder there.
TEST(downloadFolderIsThereWhenAnotherOneGoesAway)
{
    SEL newPath = NSSelectorFromString(@"getNewDownloadFolderPath"), removeFolder = NSSelectorFromString(@"removeDownloadFolder:");
    [NSFileManager.defaultManager createDirectoryAtPath:file(@"") withIntermediateDirectories:YES attributes:nil error:nil];
    __block int failed = 0;
    dispatch_apply(4, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t i) {
        for (int n = 0; n < 2000; n++) {
            @autoreleasepool {
                NSString *path = ((id (*)(id, SEL))objc_msgSend)(CodePushPackage.class, newPath);
                if (![CodePushPackage createDownloadFolder:path error:nil] || ![NSFileManager.defaultManager fileExistsAtPath:path]) {
                    @synchronized (tests) { failed++; }
                }
                ((void (*)(id, SEL, id))objc_msgSend)(CodePushPackage.class, removeFolder, path);
            }
        }
    });
    CHECK(failed == 0, @"%d folders were not there", failed);
}

#pragma mark - Restart

TEST(queuedRestartWithoutAnUpdateIsDone)
{
    call(^{
        [module disallow:ignoreResult rejecter:ignoreError];
        [module restartApp:NO resolve:ignoreResult rejecter:ignoreError];
    });
    settle();
    CHECK(reloads == 0, @"Restarted although restarts are disallowed");
    call(^{ [module allow:ignoreResult rejecter:ignoreError]; });
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(queuedRestartOnlyForAnUpdateIsNotDoneWithoutOne)
{
    call(^{
        [module disallow:ignoreResult rejecter:ignoreError];
        [module restartApp:YES resolve:ignoreResult rejecter:ignoreError];
        [module allow:ignoreResult rejecter:ignoreError];
    });
    settle();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

TEST(secondQueuedRestartIsDoneWhenTheFirstHasNothingToDo)
{
    call(^{
        [module disallow:ignoreResult rejecter:ignoreError];
        [module restartApp:YES resolve:ignoreResult rejecter:ignoreError];
        [module restartApp:NO resolve:ignoreResult rejecter:ignoreError];
        [module allow:ignoreResult rejecter:ignoreError];
    });
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

#pragma mark - Restart during the start

static const NSTimeInterval MoreThanTheLongestWait = 5.3;

// The object that takes the place of the bridge in the New Architecture. React Native reports an error
// for every method that it does not have, also for isKindOfClass:.
@interface BridgeProxy : NSProxy
@end

@implementation BridgeProxy
- (NSURL *)bundleURL { return [CodePush bundleURL]; }
- (NSMethodSignature *)methodSignatureForSelector:(SEL)selector { return [RCTBridge instanceMethodSignatureForSelector:selector]; }
- (void)forwardInvocation:(NSInvocation *)invocation { CHECK(NO, @"%@ is unsupported", NSStringFromSelector(invocation.selector)); }
@end

// The next launch, up to the moment when the JavaScript runs but the first screen is not there.
static void startWithoutContent(RCTBridge *bridge)
{
    [CodePush bundleURL];
    startModule();
    module.bridge = bridge;
}

TEST(restartWaitsForTheFirstScreen)
{
    startWithoutContent(nil);
    install(@"new", CodePushInstallModeImmediate);
    restart(NO);
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    CHECK([CodePush isPendingUpdate:@"new"], @"The update counts as started");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([pendingUpdate()[@"isLoading"] boolValue], @"The start of the update is not registered");
}

// The bundle can run for a long time after it made the module, and the first screen starts only after it.
TEST(restartWithoutAScreenComesFiveSecondsAfterItsRequest)
{
    startWithoutContent(nil);
    waitUntil(^{ return NO; }, 1);
    NSDate *start = [NSDate date];
    restart(NO);
    waitUntil(^{ return (BOOL)(reloads > 0); }, 8);
    NSTimeInterval time = -start.timeIntervalSinceNow;
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(time > 4.8 && time < 5.8, @"Waited %f seconds", time);
}

TEST(laterRestartWithoutAScreenWaitsToo)
{
    startWithoutContent(nil);
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    restart(NO);
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(restartWithContentDoesNotWait)
{
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(moduleMadeAfterTheContentDoesNotWait)
{
    [CodePush bundleURL];
    showContent();
    startModule();
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(restartWithABridgeProxyWaits)
{
    startWithoutContent((RCTBridge *)[BridgeProxy alloc]);
    restart(NO);
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(restartInTheOldArchitectureDoesNotWait)
{
    startWithoutContent([RCTBridge new]);
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(waitingRestartCanBeCleared)
{
    startWithoutContent(nil);
    restart(NO);
    call(^{ [module clearPendingRestart:ignoreResult rejecter:ignoreError]; });
    showContent();
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    CHECK(reloads == 0, @"%d restarts", reloads);
    restart(NO);
    CHECK(reloads == 1, @"A later restart is lost");
}

TEST(waitingRestartCanBeDisallowed)
{
    startWithoutContent(nil);
    restart(NO);
    call(^{ [module disallow:ignoreResult rejecter:ignoreError]; });
    showContent();
    settle();
    CHECK(reloads == 0, @"Restarted although restarts are disallowed");
    call(^{ [module allow:ignoreResult rejecter:ignoreError]; });
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(allowRestartDoesNotSkipTheWait)
{
    startWithoutContent(nil);
    call(^{ [module disallow:ignoreResult rejecter:ignoreError]; });
    restart(NO);
    call(^{ [module allow:ignoreResult rejecter:ignoreError]; });
    settle();
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

TEST(manyWaitingRestartsMakeOne)
{
    startWithoutContent(nil);
    restart(NO);
    restart(NO);
    restart(YES);
    showContent();
    settle();
    showContent();
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

// A second restart would find the update not confirmed and roll it back.
TEST(reloadBySomeoneElseEndsTheWait)
{
    startWithoutContent(nil);
    install(@"new", CodePushInstallModeImmediate);
    restart(NO);
    [CodePush bundleURL];
    RCTTriggerReloadCommandListeners(@"not by CodePush");
    showContent();
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(![CodePush isFailedHash:@"new"], @"The update was rolled back");
}

// React Native calls invalidate on the old JavaScript thread, which can be busy.
TEST(oldModuleThatIsInvalidatedLateDoesNotRestart)
{
    startWithoutContent(nil);
    install(@"new", CodePushInstallModeImmediate);
    restart(NO);
    invalidateIsLate = YES;
    [CodePush bundleURL];
    RCTTriggerReloadCommandListeners(@"not by CodePush");
    showContent();
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    call(^{ [moduleInvalidatedLate invalidate]; });
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(![CodePush isFailedHash:@"new"], @"The update was rolled back");
}

// The old module is still the newest one until the new bundle asks for its own.
TEST(invalidatedModuleDoesNotRestartBeforeTheNewOneExists)
{
    startWithoutContent(nil);
    restart(NO);
    call(^{ [module invalidate]; });
    showContent();
    settle();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

// The timer of the old module would restart the app while the update starts, and roll it back.
TEST(reloadBySomeoneElseStopsTheSuspendTimer)
{
    install(@"new", CodePushInstallModeOnNextRestart);
    call(^{ [module installUpdate:package(@"new") installMode:CodePushInstallModeOnNextSuspend minimumBackgroundDuration:1 resolver:ignoreResult rejecter:ignoreError]; });
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()];
    [CodePush bundleURL];
    RCTTriggerReloadCommandListeners(@"not by CodePush");
    waitUntil(^{ return NO; }, 1.5);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(![CodePush isFailedHash:@"new"], @"The update was rolled back");
    CHECK([runningBundle() isEqualToString:@"new"], @"Runs %@", runningBundle());
}

static void installAndLeaveApp(void)
{
    install(@"new", CodePushInstallModeOnNextRestart);
    call(^{ [module installUpdate:package(@"new") installMode:CodePushInstallModeOnNextSuspend minimumBackgroundDuration:1 resolver:ignoreResult rejecter:ignoreError]; });
    settle();
    [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:RCTSharedApplication()];
}

TEST(suspendTimerOfAModuleThatIsInvalidatedLateDoesNotRestart)
{
    installAndLeaveApp();
    invalidateIsLate = YES;
    [CodePush bundleURL];
    RCTTriggerReloadCommandListeners(@"not by CodePush");
    showContent();
    waitUntil(^{ return NO; }, 1.5);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(![CodePush isFailedHash:@"new"], @"The update was rolled back");
}

// An app can have two React Native hosts, each with a module of its own.
TEST(suspendTimerOfTheFirstOfTwoHostsRestarts)
{
    CodePush *first = module;
    startModule();
    CodePush *second = module;
    module = first;
    installAndLeaveApp();
    waitUntil(^{ return NO; }, 1.5);
    CHECK(second, @"There is no second module");
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"new"], @"Runs %@", runningBundle());
}

TEST(appThatEndsDuringTheWaitStartsTheUpdate)
{
    if (launchNumber() == 0) {
        startWithoutContent(nil);
        install(@"new", CodePushInstallModeImmediate);
        restart(NO);
        [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:nil];
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"new"], @"Runs %@", runningBundle());
    CHECK([pendingUpdate()[@"starts"] isEqual:@1], @"Starts of the update: %@", pendingUpdate()[@"starts"]);
}

#pragma mark - Rollback protection

TEST(waitingUpdateKeepsItsRollbackProtection)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        confirm(); // By the bundle that still runs.
        CHECK([CodePush isPendingUpdate:@"broken"], @"The update that never ran was confirmed");
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        CHECK([runningBundle() isEqualToString:@"broken"], @"Runs %@", runningBundle());
        launchAgain(UIApplicationStateActive); // It crashed before it could confirm.
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"The broken update was not rolled back");
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

// JavaScript calls restartApp() and right after it notifyAppReady(). The restart runs on another queue,
// so the old bundle can confirm when the update is already loading.
TEST(bundleThatRestartsDoesNotConfirmTheUpdate)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        CodePush *oldModule = module;
        restart(NO);
        CHECK(reloads == 1, @"%d restarts", reloads);
        call(^{ [oldModule notifyApplicationReady:ignoreResult rejecter:ignoreError]; });
        CHECK([pendingUpdate()[@"isLoading"] boolValue], @"The old bundle confirmed the update");
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"The broken update was not rolled back");
}

TEST(restartWithoutAnUpdateDoesNotStopTheConfirmation)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    CodePush *oldModule = module;
    call(^{
        [oldModule restartApp:NO resolve:ignoreResult rejecter:ignoreError];
        [oldModule notifyApplicationReady:ignoreResult rejecter:ignoreError];
    });
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

static NSDictionary *metadata(CodePushUpdateState state)
{
    __block NSDictionary *result;
    call(^{ [module getUpdateMetadata:state resolver:^(id package) { result = package; } rejecter:ignoreError]; });
    return result;
}

// sync() returns UPDATE_INSTALLED as long as the update is shown as pending, and an app can reload on that.
TEST(waitingUpdateIsNotShownAsPendingAfterTheConfirmation)
{
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK([metadata(CodePushUpdateStateLatest)[@"isPending"] boolValue], @"The installed update is not pending");
    confirm();
    CHECK(![metadata(CodePushUpdateStateLatest)[@"isPending"] boolValue], @"The update is still shown as pending");
    CHECK(!metadata(CodePushUpdateStatePending), @"There is still a pending update");

    install(@"newer", CodePushInstallModeOnNextRestart);
    CHECK([metadata(CodePushUpdateStateLatest)[@"isPending"] boolValue], @"The next update is not pending");
    confirm();
    call(^{ [module restartApp:YES resolve:ignoreResult rejecter:ignoreError]; });
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() isEqualToString:@"newer"], @"Runs %@", runningBundle());
}

TEST(updateThatRunsIsConfirmed)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

TEST(updateThatRunsWithoutAScreenIsConfirmed)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() == 1) {
        confirm();
        CHECK(!pendingUpdate(), @"The update is not confirmed");
        [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationDidBecomeActiveNotification object:nil];
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
}

#pragma mark - Two hosts

// Both start in the same launch. The second one starts before the update reports ready.
TEST(secondHostIsNotANewStartOfTheUpdate)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    [CodePush bundleURL];
    NSString *log = logOf(^{ startModule(); });
    CHECK([log containsString:@"second React Native"], @"Log: %@", log);
    settle();
    CHECK(reloads == 0, @"%d restarts", reloads);
    checkThatItStays(@"good");
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

TEST(secondHostAfterARestartIsNotANewStartOfTheUpdate)
{
    install(@"good", CodePushInstallModeOnNextRestart);
    restart(NO);
    startModule();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
    checkThatItStays(@"good");
}

TEST(reloadBeforeTheReportStillRollsBack)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    RCTTriggerReloadCommandListeners(@"by someone else");
    settle();
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

#pragma mark - Another bundle than that of the installed update

// React Native got the URL once, so a reload by someone else runs the same bundle again.
static void reloadBundle(NSString *hash)
{
    startModule();
    module.bundleManager.bundleURL = [NSURL fileURLWithPath:file([hash stringByAppendingPathComponent:@"app.jsbundle"])];
    settle();
}

static void installSecondInLaunch1(void)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeOnNextRestart);
    }
}

TEST(olderUpdateDoesNotConfirmTheWaitingOne)
{
    installSecondInLaunch1();
    if (launchNumber() == 1) {
        reloadBundle(@"first");
        confirm();
        CHECK([CodePush isPendingUpdate:@"second"], @"Pending: %@", pendingUpdate());
    }
    if (launchNumber() < 3) {
        launchAgain(UIApplicationStateActive); // Launch 2 crashes.
    }
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"second"], @"The broken update is not on the failed list");
}

TEST(endOfAnOlderUpdateIsNotACrashOfTheWaitingOne)
{
    installSecondInLaunch1();
    if (launchNumber() == 1) {
        reloadBundle(@"first");
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"second"], @"Runs %@", runningBundle());
}

TEST(reloadIntoTheWaitingUpdateIsItsStart)
{
    installSecondInLaunch1();
    reloadBundle(@"second");
    CHECK([pendingUpdate()[@"isLoading"] boolValue], @"Pending: %@", pendingUpdate());
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

TEST(bundleOfTheStoreDoesNotConfirmTheWaitingUpdate)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        startModule();
        settle();
        confirm();
        CHECK([CodePush isPendingUpdate:@"broken"], @"Pending: %@", pendingUpdate());
    }
    if (launchNumber() < 2) {
        launchAgain(UIApplicationStateActive);
    }
    CHECK([CodePush isFailedHash:@"broken"], @"The broken update is not on the failed list");
}

// The next launch cannot read app.json, so the bundle of the store runs.
static void launchWithAFileThatCannotBeRead(void)
{
    [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0 } ofItemAtPath:file(@"update/app.json") error:nil];
    launchAgain(UIApplicationStateActive);
}

static void makeTheFileReadable(void)
{
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0644 } ofItemAtPath:file(@"update/app.json") error:nil];
}

TEST(storeBundleInsteadOfAnUnreadableUpdateDoesNotConfirmIt)
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchWithAFileThatCannotBeRead();
    }
    if (launchNumber() == 1) {
        makeTheFileReadable();
        confirm();
        CHECK([CodePush isPendingUpdate:@"update"], @"Pending: %@", pendingUpdate());
    }
}

TEST(endOfTheStoreBundleIsNotACrashOfAnUnreadableUpdate)
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchWithAFileThatCannotBeRead();
    }
    if (launchNumber() == 1) {
        makeTheFileReadable();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"update"], @"Runs %@", runningBundle());
}

TEST(crashBeforeAnUnreadableStartStillCounts)
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        launchWithAFileThatCannotBeRead(); // It crashes.
    }
    if (launchNumber() == 2) {
        makeTheFileReadable();
        confirm();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"update"], @"The update is not on the failed list");
}

#pragma mark - Rollback report

// What notifyAppReady() does after it confirmed the update.
static NSDictionary *nextReport(void)
{
    __block NSDictionary *report;
    call(^{ [module getNewStatusReport:^(id result) { report = result; } rejecter:ignoreError]; });
    if ([report[@"status"] isEqualToString:@"DeploymentFailed"]) {
        call(^{ [module setLatestRollbackInfo:report[@"package"][@"packageHash"] resolve:ignoreResult reject:ignoreError]; });
    }
    return report;
}

static void reportArrives(NSDictionary *report)
{
    call(^{ [module recordStatusReported:report]; });
}

static void reportFails(NSDictionary *report)
{
    call(^{ [module saveStatusReportForRetry:report]; });
}

static NSString *failedHash(NSDictionary *report)
{
    return [report[@"status"] isEqualToString:@"DeploymentFailed"] ? report[@"package"][@"packageHash"] : nil;
}

static int rollbackCount(void)
{
    return [[NSUserDefaults.standardUserDefaults dictionaryForKey:@"LATEST_ROLLBACK_INFO"][@"count"] intValue];
}

// Launch 0 installs the update, launch 1 crashes, launch 2 rolls back.
static void rollBackInLaunch2(NSString *hash)
{
    if (launchNumber() == 0) {
        install(hash, CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() < 2) {
        launchAgain(UIApplicationStateActive);
    }
}

TEST(rollbackIsReportedOnce)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        NSDictionary *report = nextReport();
        CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
        CHECK(!failedHash(nextReport()), @"Reported again while the first report is on its way");
        reportArrives(report);
        CHECK(!failedHash(nextReport()), @"Reported again after it arrived");
        launchAgain(UIApplicationStateActive);
    }
    CHECK(!failedHash(nextReport()), @"Reported again at the next launch");
    CHECK(rollbackCount() == 1, @"Counted %d times", rollbackCount());
}

TEST(rollbackIsReportedWhenTheAppEndedBeforeTheReport)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
}

TEST(rollbackIsReportedWhenTheAppEndedDuringTheReport)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        nextReport();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([failedHash(nextReport()) isEqualToString:@"broken"], @"The rollback is not reported");
    CHECK(rollbackCount() == 1, @"Counted %d times", rollbackCount());
}

TEST(rollbackIsReportedAgainAfterAnErrorWhileTheBinaryRuns)
{
    if (launchNumber() == 0) {
        reportArrives(nextReport()); // The report of the binary.
    }
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        reportFails(nextReport());
        NSDictionary *report = nextReport(); // When the app becomes active again.
        CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
        reportFails(report);
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
    CHECK(rollbackCount() == 1, @"Counted %d times", rollbackCount());
    reportArrives(report);
    CHECK(!failedHash(nextReport()), @"Reported again after it arrived");
}

// The report of the first run is made only in this launch, that of the rollback can wait.
TEST(firstRunOfAnUpdateIsReportedBeforeAnOldRollback)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 3) {
        NSDictionary *report = nextReport();
        CHECK([report[@"status"] isEqualToString:@"DeploymentSucceeded"], @"%@", report);
        reportArrives(report);
        confirm();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([failedHash(nextReport()) isEqualToString:@"broken"], @"The rollback is not reported");
}

// The server knows the version that starts for the first time, so only the rollback is left to report.
TEST(rollbackIsReportedInTheFirstRunOfAKnownVersion)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        reportArrives(@{ @"package": package(@"good"), @"status": @"DeploymentSucceeded" });
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
}

TEST(waitingUpdateIsNotReportedAsInstalled)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    confirm();
    install(@"second", CodePushInstallModeOnNextRestart);
    NSDictionary *report = nextReport();
    CHECK([report[@"status"] isEqualToString:@"DeploymentSucceeded"], @"Report: %@", report);
    CHECK([report[@"package"][@"packageHash"] isEqualToString:@"first"], @"Report: %@", report);
}

TEST(everyRollbackIsReported)
{
    rollBackInLaunch2(@"first");
    if (launchNumber() == 2) {
        install(@"second", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() < 4) {
        launchAgain(UIApplicationStateActive);
    }
    NSMutableSet *hashes = [NSMutableSet new];
    for (int i = 0; i < 2; i++) {
        NSDictionary *report = nextReport();
        [hashes addObject:failedHash(report) ?: @"none"];
        reportArrives(report);
    }
    CHECK([hashes isEqualToSet:([NSSet setWithObjects:@"first", @"second", nil])], @"%@", hashes);
    NSDictionary *info = [NSUserDefaults.standardUserDefaults dictionaryForKey:@"LATEST_ROLLBACK_INFO"];
    CHECK([info[@"packageHash"] isEqualToString:@"second"], @"The older report replaced the latest rollback: %@", info);
    CHECK(!failedHash(nextReport()), @"Reported again");
}

// For example because the deployment was deleted.
TEST(refusedRollbackReportDoesNotBlockTheReportOfTheBinary)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        reportFails(nextReport());
        NSDictionary *report = nextReport();
        CHECK([report[@"appVersion"] isEqualToString:@"1.0.0"], @"%@", report);
        reportArrives(report);
        launchAgain(UIApplicationStateActive);
    }
    for (int i = 0; i < 3; i++) {
        NSDictionary *report = nextReport();
        CHECK([failedHash(report) isEqualToString:@"broken"], @"Not tried again: %@", report);
        reportFails(report);
    }
}

TEST(refusedRollbackReportDoesNotBlockTheReportOfTheUpdate)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() == 1) {
        confirm();
        reportFails(nextReport());
        install(@"broken", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() < 3) {
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *rollback = nextReport();
    CHECK([failedHash(rollback) isEqualToString:@"broken"], @"%@", rollback);
    reportFails(rollback);
    NSDictionary *report = nextReport();
    CHECK([report[@"status"] isEqualToString:@"DeploymentSucceeded"], @"%@", report);
    reportArrives(report);
    CHECK([failedHash(nextReport()) isEqualToString:@"broken"], @"The rollback is not tried again");
}

TEST(refusedReportsTakeTurns)
{
    rollBackInLaunch2(@"first");
    if (launchNumber() == 2) {
        install(@"second", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() < 4) {
        launchAgain(UIApplicationStateActive);
    }
    NSMutableArray *order = [NSMutableArray new];
    for (int i = 0; i < 4; i++) {
        NSDictionary *report = nextReport();
        [order addObject:failedHash(report) ?: report[@"appVersion"] ?: @"none"];
        reportFails(report);
    }
    CHECK([order isEqualToArray:(@[@"first", @"1.0.0", @"second", @"1.0.0"])], @"%@", order);
}

TEST(reportOfTheBinaryStillArrives)
{
    NSDictionary *report = nextReport();
    CHECK([report[@"appVersion"] isEqualToString:@"1.0.0"], @"%@", report);
    reportArrives(report);
    CHECK(!nextReport(), @"Reported again");
}

#pragma mark - Death during the install

typedef BOOL (^InstallPackage)(BOOL (^original)(void), NSError **error);

// Runs the block in place of the step that makes the new package the current one.
static void replaceInstallPackage(InstallPackage block)
{
    Method method = class_getClassMethod(CodePushPackage.class, @selector(installPackage:removePendingUpdate:error:));
    BOOL (*original)(id, SEL, NSDictionary *, BOOL, NSError **) = (void *)method_getImplementation(method);
    method_setImplementation(method, imp_implementationWithBlock(^BOOL(id self, NSDictionary *package, BOOL removePendingUpdate, NSError **error) {
        return block(^{ return original(self, @selector(installPackage:removePendingUpdate:error:), package, removePendingUpdate, error); }, error);
    }));
}

static void failInstallPackage(void)
{
    replaceInstallPackage(^BOOL(BOOL (^original)(void), NSError **error) {
        *error = [NSError errorWithDomain:NSCocoaErrorDomain code:NSFileWriteOutOfSpaceError userInfo:nil];
        return NO;
    });
}

TEST(updateIsProtectedWhenTheAppDiesRightAfterTheSwitch)
{
    if (launchNumber() == 0) {
        replaceInstallPackage(^BOOL(BOOL (^original)(void), NSError **error) {
            original();
            launchAgain(UIApplicationStateActive);
            return YES;
        });
        install(@"broken", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() == 1) {
        CHECK([runningBundle() isEqualToString:@"broken"], @"Runs %@", runningBundle());
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"The broken update was not rolled back");
}

// The first update still waits. It must not lose its protection to the second one, which never became the current one.
TEST(waitingUpdateIsProtectedWhenTheAppDiesRightBeforeTheSwitch)
{
    if (launchNumber() == 0) {
        install(@"broken", CodePushInstallModeOnNextRestart);
        replaceInstallPackage(^BOOL(BOOL (^original)(void), NSError **error) {
            launchAgain(UIApplicationStateActive);
            return YES;
        });
        install(@"next", CodePushInstallModeOnNextRestart);
    }
    if (launchNumber() == 1) {
        CHECK([runningBundle() isEqualToString:@"broken"], @"Runs %@", runningBundle());
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"The broken update was not rolled back");
}

TEST(nothingIsPendingWhenTheAppDiesBeforeTheFirstSwitch)
{
    if (launchNumber() == 0) {
        replaceInstallPackage(^BOOL(BOOL (^original)(void), NSError **error) {
            launchAgain(UIApplicationStateActive);
            return YES;
        });
        install(@"next", CodePushInstallModeOnNextRestart);
    }
    CHECK(!pendingUpdate(), @"Pending: %@", pendingUpdate());
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
}

TEST(failedInstallKeepsTheRecordOfTheOtherUpdate)
{
    install(@"old", CodePushInstallModeOnNextRestart);
    NSDictionary *record = @{ @"hash": @"old", @"isLoading": @YES, @"isInterrupted": @YES, @"starts": @2 };
    [NSUserDefaults.standardUserDefaults setObject:record forKey:@"CODE_PUSH_PENDING_UPDATE"];
    failInstallPackage();
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK([pendingUpdate() isEqualToDictionary:record], @"Pending: %@", pendingUpdate());
}

TEST(failedInstallWithoutAnotherUpdateLeavesNoRecord)
{
    failInstallPackage();
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK(!pendingUpdate(), @"Pending: %@", pendingUpdate());
}

TEST(updateThatRunsWithoutAScreenIsConfirmedAfterAFailedInstall)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    failInstallPackage();
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK(![CodePush isPendingUpdate:nil], @"The update that runs counts as waiting");
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

TEST(finishedInstallLeavesAPlainRecord)
{
    install(@"first", CodePushInstallModeOnNextRestart);
    install(@"second", CodePushInstallModeOnNextRestart);
    NSDictionary *record = @{ @"hash": @"second", @"isLoading": @NO };
    CHECK([pendingUpdate() isEqualToDictionary:record], @"Pending: %@", pendingUpdate());
}

#pragma mark - Broken files

static void testBrokenFile(NSString *name, NSData *content)
{
    if (launchNumber() == 0) {
        install(@"old", CodePushInstallModeOnNextRestart);
        [content writeToFile:file(name) atomically:YES];
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());

    __block NSError *metadataError;
    call(^{ [module getUpdateMetadata:CodePushUpdateStateLatest resolver:ignoreResult rejecter:^(NSString *code, NSString *message, NSError *error) { metadataError = error; }]; });
    CHECK(!metadataError, @"JavaScript cannot read the update: %@", metadataError);

    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK([runningBundle() isEqualToString:@"new"], @"After the next install runs %@", runningBundle());
}

TEST(rubbishInStatusFileIsRemoved)
{
    testBrokenFile(@"codepush.json", [@"rubbish" dataUsingEncoding:NSUTF8StringEncoding]);
}

TEST(statusFileThatIsNotTextIsRemoved)
{
    testBrokenFile(@"codepush.json", [NSData dataWithBytes:"\xff\xfe\xfd" length:3]);
}

TEST(emptyStatusFileIsRemoved)
{
    testBrokenFile(@"codepush.json", [NSData data]);
}

TEST(rubbishInPackageFileIsRemoved)
{
    testBrokenFile(@"old/app.json", bytes(100));
}

TEST(statusFileWithoutAnObjectIsRemoved)
{
    testBrokenFile(@"codepush.json", [@"[]" dataUsingEncoding:NSUTF8StringEncoding]);
}

TEST(packageFileWithoutAnObjectIsRemoved)
{
    testBrokenFile(@"old/app.json", [@"[]" dataUsingEncoding:NSUTF8StringEncoding]);
}

// For example before the first unlock of the phone. The file is good, so the update must stay.
TEST(updateStaysWhenItsFileCannotBeReadNow)
{
    install(@"old", CodePushInstallModeOnNextRestart);
    [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0 } ofItemAtPath:file(@"codepush.json") error:nil];
    CHECK([runningBundle() hasPrefix:@"binary"], @"Runs %@", runningBundle());
    [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0644 } ofItemAtPath:file(@"codepush.json") error:nil];
    CHECK([runningBundle() isEqualToString:@"old"], @"Runs %@", runningBundle());
}

#pragma mark - Updates without a usable hash

static NSDictionary<NSString *, id> *filesOfTheApp(void)
{
    NSString *folder = [CodePush getApplicationSupportDirectory];
    NSMutableDictionary *files = [NSMutableDictionary new];
    for (NSString *path in [NSFileManager.defaultManager subpathsAtPath:folder]) {
        files[path] = [NSData dataWithContentsOfFile:[folder stringByAppendingPathComponent:path]] ?: @"folder";
    }
    return files;
}

// One update runs and another one waits for the restart. The refused one must change neither of them.
static void checkIsRefused(id hash)
{
    if (launchNumber() == 0) {
        install(@"running", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"waiting", CodePushInstallModeOnNextRestart);
        [@"of the app" writeToFile:file(@"../other") atomically:YES encoding:NSUTF8StringEncoding error:nil];
        NSDictionary *filesBefore = filesOfTheApp();
        NSDictionary *pendingBefore = pendingUpdate();
        serverChunks = @[[@"bundle" dataUsingEncoding:NSUTF8StringEncoding]];

        NSMutableDictionary *update = [package(@"") mutableCopy];
        update[@"packageHash"] = hash;
        NSError *error = downloadUpdate(update, NO);
        setOption(@YES);
        NSError *errorWithOption = downloadUpdate(update, NO);

        CHECK([error.localizedDescription containsString:@"packageHash"], @"No useful error: %@", error);
        CHECK([errorWithOption isEqual:error], @"With CodePushVerifyUpdateHash: %@", errorWithOption);
        CHECK(serverRequests == 0, @"The update was loaded");
        CHECK([filesOfTheApp() isEqual:filesBefore], @"The files were %@ and are %@", filesBefore.allKeys, filesOfTheApp().allKeys);
        CHECK([pendingUpdate() isEqual:pendingBefore], @"The waiting update is %@", pendingUpdate());
        CHECK(![NSUserDefaults.standardUserDefaults objectForKey:@"CODE_PUSH_FAILED_UPDATES"], @"There is a failed update");
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"waiting"], @"Runs %@", runningBundle());
}

TEST(nullHashIsRefused) { checkIsRefused(NSNull.null); }
TEST(missingHashIsRefused) { checkIsRefused(nil); }
TEST(emptyHashIsRefused) { checkIsRefused(@""); }
TEST(numberAsHashIsRefused) { checkIsRefused(@1); }
TEST(hashOfTheFolderItselfIsRefused) { checkIsRefused(@"."); }
TEST(hashOfTheFolderAboveIsRefused) { checkIsRefused(@".."); }
TEST(hashOutsideTheFolderIsRefused) { checkIsRefused(@"../other"); }
TEST(hashInsideTheRunningUpdateIsRefused) { checkIsRefused(@"running/app.jsbundle"); }
// containsString: does not find a slash that a combining character follows.
TEST(hashWithASlashAndACombiningCharacterIsRefused) { checkIsRefused(@"a/\u0338b"); }
// No file can have a name with it, and NSFileManager throws an exception.
TEST(hashWithANulCharacterIsRefused) { checkIsRefused([NSString stringWithFormat:@"a%Cb", (unichar)0]); }
TEST(hashWithTheNameOfTheStatusFileIsRefused) { checkIsRefused(@"codepush.json"); }
TEST(hashWithTheNameOfTheDownloadIsRefused) { checkIsRefused(@"download.zip"); }
TEST(hashWithTheNameOfTheUnzippedFolderIsRefused) { checkIsRefused(@"unzipped"); }
TEST(hashWithTheNameOfTheFolderOfADownloadIsRefused) { checkIsRefused(@"new-update"); }

// Other servers can use another format than the CLI.
TEST(hashInAnotherFormatIsAccepted)
{
    serverChunks = @[[@"bundle" dataUsingEncoding:NSUTF8StringEncoding]];
    for (NSString *hash in @[@"v1.2-beta", @"sha256:Ab+c=", @"..new", @"with space"]) {
        NSError *error = download(hash, NO);
        CHECK(!error, @"%@ was refused: %@", hash, error);
        CHECK([NSFileManager.defaultManager fileExistsAtPath:file([hash stringByAppendingPathComponent:@"app.jsbundle"])], @"No bundle for %@", hash);
    }
}

#import "SignatureTests.h"

#pragma mark - An update without its bundle

static void runUpdate(NSString *hash)
{
    startModule();
    install(hash, CodePushInstallModeOnNextRestart);
    restart(NO);
    confirm();
    CHECK([runningBundle() isEqualToString:hash], @"%@ runs", runningBundle());
}

TEST(binaryRunsWhenTheBundleOfTheUpdateIsMissing)
{
    runUpdate(@"a");
    [NSFileManager.defaultManager removeItemAtPath:file(@"a/app.jsbundle") error:nil];
    CHECK([[CodePush bundleURL] isEqual:[CodePush binaryBundleURL]], @"%@", [CodePush bundleURL]);
}

static void removeBundle(NSString *hash)
{
    [NSFileManager.defaultManager removeItemAtPath:file([hash stringByAppendingPathComponent:@"app.jsbundle"]) error:nil];
}

static NSError *installError(NSString *hash)
{
    __block NSError *result;
    call(^{
        [module installUpdate:package(hash) installMode:CodePushInstallModeImmediate minimumBackgroundDuration:0 resolver:ignoreResult
                     rejecter:^(NSString *code, NSString *message, NSError *error) { result = error; }];
    });
    return result;
}

TEST(versionBeforeRunsWhenTheBundleIsMissing)
{
    for (NSString *missing in @[@"b/app.jsbundle", @"c"]) {
        NSString *hash = missing.pathComponents[0];
        runUpdate(@"a");
        runUpdate(hash);
        [NSFileManager.defaultManager removeItemAtPath:file(missing) error:nil];
        CHECK([runningBundle() isEqualToString:@"a"], @"Without %@: %@ runs", missing, runningBundle());
        CHECK(![CodePush isFailedHash:hash], @"The update is blocked");
    }
}

TEST(storeBundleRunsWhenTheVersionBeforeIsIncompleteToo)
{
    runUpdate(@"a");
    runUpdate(@"b");
    removeBundle(@"a");
    removeBundle(@"b");
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());
}

// The start before ended in the crash that the missing bundle causes, in an earlier version of the library.
TEST(missingBundleIsNotACrashOfTheUpdate)
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        CHECK([pendingUpdate()[@"isLoading"] boolValue], @"The update did not start");
        removeBundle(@"update");
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());
    CHECK(![CodePush isFailedHash:@"update"], @"The update is blocked");
    CHECK(!pendingUpdate(), @"Still waits: %@", pendingUpdate());
}

TEST(nothingIsDeletedWhileThePhoneIsLocked)
{
    runUpdate(@"a");
    runUpdate(@"b");
    RCTSharedApplication().protectedDataAvailable = NO;
    [NSFileManager.defaultManager moveItemAtPath:file(@"b") toPath:file(@"hidden") error:nil];
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());
    [NSFileManager.defaultManager moveItemAtPath:file(@"hidden") toPath:file(@"b") error:nil];
    CHECK([runningBundle() isEqualToString:@"b"], @"%@ runs after the unlock", runningBundle());

    chmod(file(@"b/app.jsbundle").fileSystemRepresentation, 0);
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());
    RCTSharedApplication().protectedDataAvailable = YES;
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());
    chmod(file(@"b/app.jsbundle").fileSystemRepresentation, 0600);
    CHECK([runningBundle() isEqualToString:@"b"], @"%@ runs when the file can be read", runningBundle());
}

// The system ended the app in the background. The next start cannot open the files, and the user opens the app.
TEST(startWithoutTheFilesDoesNotMakeAnEndInTheBackgroundACrash)
{
    NSString *bundle = file(@"update/app.jsbundle");
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() == 1) {
        chmod(bundle.fileSystemRepresentation, 0);
        launchAgain(UIApplicationStateBackground);
    }
    if (launchNumber() == 2) {
        [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationDidBecomeActiveNotification object:nil];
        chmod(bundle.fileSystemRepresentation, 0600);
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"update"], @"%@ runs", runningBundle());
}

TEST(updateThatLosesItsBundleAgainRestartsOnlyOnce)
{
    install(@"a", CodePushInstallModeOnNextRestart);
    removeBundle(@"a");
    restart(YES);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([runningBundle() hasPrefix:@"binary"], @"%@ runs", runningBundle());

    [NSFileManager.defaultManager createDirectoryAtPath:file(@"a") withIntermediateDirectories:YES attributes:nil error:nil];
    NSError *error = installError(@"a");
    CHECK(error && ![CodePushErrorUtils isCodePushError:error], @"The second install: %@", error);
    CHECK(!exists(@"a"), @"The files of the refused install are left");
    restart(YES);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK(!installError(@"other"), @"Another update cannot be installed");
}

#pragma mark - The same update as the current and the previous one

// B waits, the server goes back to A, and then C is released. All before a restart.
TEST(runningUpdateStaysWhenItReplacedAWaitingOne)
{
    runUpdate(@"a");
    install(@"b", CodePushInstallModeOnNextRestart);
    install(@"a", CodePushInstallModeOnNextRestart);
    install(@"c", CodePushInstallModeOnNextRestart);
    CHECK(exists(@"a/app.jsbundle"), @"The running update was deleted");
}

// The same, but A starts again and is confirmed before C comes.
TEST(runningUpdateStaysAfterARestartToo)
{
    runUpdate(@"a");
    install(@"b", CodePushInstallModeOnNextRestart);
    install(@"a", CodePushInstallModeOnNextRestart);
    restart(NO);
    confirm();
    install(@"c", CodePushInstallModeOnNextRestart);
    CHECK(exists(@"a/app.jsbundle"), @"The running update was deleted");
}

// There is no other update to go back to, and the same one again would fail again.
TEST(failedUpdateThatReplacesItselfGoesBackToTheStoreBundle)
{
    runUpdate(@"a");
    install(@"b", CodePushInstallModeOnNextRestart);
    install(@"a", CodePushInstallModeOnNextRestart);
    call(^{ [CodePush rollbackPackage]; });
    CHECK([runningBundle() isEqualToString:@"binary\n"], @"%@ runs", runningBundle());
    CHECK(!exists(@"a"), @"The files of the failed update are still there");
    CHECK([CodePush isFailedHash:@"a"], @"The update is not on the failed list");
}

TEST(crashOfTheNextUpdateGoesBackToTheRunningOne)
{
    runUpdate(@"a");
    for (NSString *hash in @[@"b", @"a", @"c", @"d"]) {
        install(hash, CodePushInstallModeOnNextRestart);
    }
    call(^{ [CodePush rollbackPackage]; });
    CHECK([runningBundle() isEqualToString:@"a"], @"%@ runs", runningBundle());
}

#pragma mark - File names that are not ASCII

// The hash of the CLI: the names as they are in the zip, sorted like JavaScript does it. The second update is a diff.
static void checkHashes(NSString *first, NSString *firstZip, NSString *second, NSString *diffZip)
{
    startModule();
    setOption(@YES);
    serverChunks = @[[[NSData alloc] initWithBase64EncodedString:firstZip options:0]];
    NSError *error = download(first, NO);
    CHECK(!error, @"Full update: %@", error);

    setOption(@NO);
    CHECK(!download(first, NO), @"The full update was refused without the option");
    call(^{ [module installUpdate:package(first) installMode:CodePushInstallModeOnNextRestart minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError]; });
    serverChunks = @[[[NSData alloc] initWithBase64EncodedString:diffZip options:0]];
    error = download(second, NO);
    CHECK(!error, @"Diff update: %@", error);
    CHECK(![CodePush isFailedHash:second], @"The diff update is on the failed list");
}

TEST(asciiNamesHaveTheHashOfTheCli)
{
    checkHashes(@"d9bb8d5796bc5e9c6a1aa8b5fc78001bce495d66d6bce9b7af9a26bf7b34d853",
        @"UEsDBBQAAAAAABtHIl7xhmx6AwAAAAMAAAAWAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZW9uZVBLAwQUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFQAAAENvZGVQdXNoL2Fzc2V0cy9hLnBuZ2ltYWdlUEsDBBQAAAAAABtHIl5fBD3FBQAAAAUAAAAVAAAAQ29kZVB1c2gvYXNzZXRzL3oucG5naW1hZ2VQSwECFAMUAAAAAAAbRyJe8YZsegMAAAADAAAAFgAAAAAAAAAAAAAAgAEAAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLAQIUAxQAAAAAABtHIl5fBD3FBQAAAAUAAAAVAAAAAAAAAAAAAACAATcAAABDb2RlUHVzaC9hc3NldHMvYS5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFQAAAAAAAAAAAAAAgAFvAAAAQ29kZVB1c2gvYXNzZXRzL3oucG5nUEsFBgAAAAADAAMAygAAAKcAAAAAAA==",
        @"4f2a21c84169d89515097b097dbe0202d37eb0d0b7aada65ce64bc682b0c2880",
        @"UEsDBBQAAAAAABtHIl7Mh5XjEwAAABMAAAAQAAAAaG90Y29kZXB1c2guanNvbnsiZGVsZXRlZEZpbGVzIjpbXX1QSwMEFAAAAAAAG0ciXmaKyhEDAAAAAwAAABYAAABDb2RlUHVzaC9tYWluLmpzYnVuZGxldHdvUEsBAhQDFAAAAAAAG0ciXsyHleMTAAAAEwAAABAAAAAAAAAAAAAAAIABAAAAAGhvdGNvZGVwdXNoLmpzb25QSwECFAMUAAAAAAAbRyJeZorKEQMAAAADAAAAFgAAAAAAAAAAAAAAgAFBAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLBQYAAAAAAgACAIIAAAB4AAAAAAA=");
}

TEST(koreanNameHasTheHashOfTheCli)
{
    checkHashes(@"d14629fb503429a6b0042081a6ee792ff588260f46cff9a39648973287405034",
        @"UEsDBBQAAAAAABtHIl7xhmx6AwAAAAMAAAAWAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZW9uZVBLAwQUAAAIAAAbRyJeXwQ9xQUAAAAFAAAAHQAAAENvZGVQdXNoL2Fzc2V0cy/spIDruYTspJEucG5naW1hZ2VQSwECFAMUAAAAAAAbRyJe8YZsegMAAAADAAAAFgAAAAAAAAAAAAAAgAEAAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLAQIUAxQAAAgAABtHIl5fBD3FBQAAAAUAAAAdAAAAAAAAAAAAAACAATcAAABDb2RlUHVzaC9hc3NldHMv7KSA67mE7KSRLnBuZ1BLBQYAAAAAAgACAI8AAAB3AAAAAAA=",
        @"339514f6ccfa6362a1f0ae30e29c431756c8c0d12607fc8cec2757112a004b6a",
        @"UEsDBBQAAAAAABtHIl7Mh5XjEwAAABMAAAAQAAAAaG90Y29kZXB1c2guanNvbnsiZGVsZXRlZEZpbGVzIjpbXX1QSwMEFAAAAAAAG0ciXmaKyhEDAAAAAwAAABYAAABDb2RlUHVzaC9tYWluLmpzYnVuZGxldHdvUEsBAhQDFAAAAAAAG0ciXsyHleMTAAAAEwAAABAAAAAAAAAAAAAAAIABAAAAAGhvdGNvZGVwdXNoLmpzb25QSwECFAMUAAAAAAAbRyJeZorKEQMAAAADAAAAFgAAAAAAAAAAAAAAgAFBAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLBQYAAAAAAgACAIIAAAB4AAAAAAA=");
}

TEST(accentedNameIsSortedLikeTheCliDoesIt)
{
    checkHashes(@"60e750edf20717eba9b9c9f4a8adedd8206031347782ccff3baf886faa22adca",
        @"UEsDBBQAAAAAABtHIl7xhmx6AwAAAAMAAAAWAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZW9uZVBLAwQUAAAIAAAbRyJeXwQ9xQUAAAAFAAAAFgAAAENvZGVQdXNoL2Fzc2V0cy/DqS5wbmdpbWFnZVBLAwQUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFQAAAENvZGVQdXNoL2Fzc2V0cy96LnBuZ2ltYWdlUEsBAhQDFAAAAAAAG0ciXvGGbHoDAAAAAwAAABYAAAAAAAAAAAAAAIABAAAAAENvZGVQdXNoL21haW4uanNidW5kbGVQSwECFAMUAAAIAAAbRyJeXwQ9xQUAAAAFAAAAFgAAAAAAAAAAAAAAgAE3AAAAQ29kZVB1c2gvYXNzZXRzL8OpLnBuZ1BLAQIUAxQAAAAAABtHIl5fBD3FBQAAAAUAAAAVAAAAAAAAAAAAAACAAXAAAABDb2RlUHVzaC9hc3NldHMvei5wbmdQSwUGAAAAAAMAAwDLAAAAqAAAAAAA",
        @"367e7a193fb87821aa81d55bb9ffcc3d9edc46e8df9b62b549e9b81a9b66d2ca",
        @"UEsDBBQAAAAAABtHIl7Mh5XjEwAAABMAAAAQAAAAaG90Y29kZXB1c2guanNvbnsiZGVsZXRlZEZpbGVzIjpbXX1QSwMEFAAAAAAAG0ciXmaKyhEDAAAAAwAAABYAAABDb2RlUHVzaC9tYWluLmpzYnVuZGxldHdvUEsBAhQDFAAAAAAAG0ciXsyHleMTAAAAEwAAABAAAAAAAAAAAAAAAIABAAAAAGhvdGNvZGVwdXNoLmpzb25QSwECFAMUAAAAAAAbRyJeZorKEQMAAAADAAAAFgAAAAAAAAAAAAAAgAFBAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLBQYAAAAAAgACAIIAAAB4AAAAAAA=");
}

TEST(mixedCaseNamesAreSortedLikeTheCliDoesIt)
{
    checkHashes(@"7725603d4588e06fbc02a06916885ebb8302795d56291343b5d16b78b6c0d732",
        @"UEsDBBQAAAAAABtHIl7xhmx6AwAAAAMAAAAWAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZW9uZVBLAwQUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFQAAAENvZGVQdXNoL2Fzc2V0cy9CLnBuZ2ltYWdlUEsDBBQAAAAAABtHIl5fBD3FBQAAAAUAAAAVAAAAQ29kZVB1c2gvYXNzZXRzL2EucG5naW1hZ2VQSwMEFAAAAAAAG0ciXl8EPcUFAAAABQAAABcAAABDb2RlUHVzaC9hc3NldHMvYS1iLnBuZ2ltYWdlUEsDBBQAAAAAABtHIl5fBD3FBQAAAAUAAAAXAAAAQ29kZVB1c2gvYXNzZXRzL2FfYi5wbmdpbWFnZVBLAwQUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAGAAAAENvZGVQdXNoL2Fzc2V0cy9hQDJ4LnBuZ2ltYWdlUEsDBBQAAAAAABtHIl5fBD3FBQAAAAUAAAAWAAAAQ29kZVB1c2gvYXNzZXRzL0ExLnBuZ2ltYWdlUEsDBBQAAAAAABtHIl5fBD3FBQAAAAUAAAAXAAAAQ29kZVB1c2gvYXNzZXRzL2ExMC5wbmdpbWFnZVBLAwQUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFgAAAENvZGVQdXNoL2Fzc2V0cy9hOS5wbmdpbWFnZVBLAQIUAxQAAAAAABtHIl7xhmx6AwAAAAMAAAAWAAAAAAAAAAAAAACAAQAAAABDb2RlUHVzaC9tYWluLmpzYnVuZGxlUEsBAhQDFAAAAAAAG0ciXl8EPcUFAAAABQAAABUAAAAAAAAAAAAAAIABNwAAAENvZGVQdXNoL2Fzc2V0cy9CLnBuZ1BLAQIUAxQAAAAAABtHIl5fBD3FBQAAAAUAAAAVAAAAAAAAAAAAAACAAW8AAABDb2RlUHVzaC9hc3NldHMvYS5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFwAAAAAAAAAAAAAAgAGnAAAAQ29kZVB1c2gvYXNzZXRzL2EtYi5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFwAAAAAAAAAAAAAAgAHhAAAAQ29kZVB1c2gvYXNzZXRzL2FfYi5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAGAAAAAAAAAAAAAAAgAEbAQAAQ29kZVB1c2gvYXNzZXRzL2FAMngucG5nUEsBAhQDFAAAAAAAG0ciXl8EPcUFAAAABQAAABYAAAAAAAAAAAAAAIABVgEAAENvZGVQdXNoL2Fzc2V0cy9BMS5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFwAAAAAAAAAAAAAAgAGPAQAAQ29kZVB1c2gvYXNzZXRzL2ExMC5wbmdQSwECFAMUAAAAAAAbRyJeXwQ9xQUAAAAFAAAAFgAAAAAAAAAAAAAAgAHJAQAAQ29kZVB1c2gvYXNzZXRzL2E5LnBuZ1BLBQYAAAAACQAJAGcCAAACAgAAAAA=",
        @"272aec1b65273a847d5988a5b60c7bc43f687729a6e83cce306fd17aaf727b05",
        @"UEsDBBQAAAAAABtHIl7Mh5XjEwAAABMAAAAQAAAAaG90Y29kZXB1c2guanNvbnsiZGVsZXRlZEZpbGVzIjpbXX1QSwMEFAAAAAAAG0ciXmaKyhEDAAAAAwAAABYAAABDb2RlUHVzaC9tYWluLmpzYnVuZGxldHdvUEsBAhQDFAAAAAAAG0ciXsyHleMTAAAAEwAAABAAAAAAAAAAAAAAAIABAAAAAGhvdGNvZGVwdXNoLmpzb25QSwECFAMUAAAAAAAbRyJeZorKEQMAAAADAAAAFgAAAAAAAAAAAAAAgAFBAAAAQ29kZVB1c2gvbWFpbi5qc2J1bmRsZVBLBQYAAAAAAgACAIIAAAB4AAAAAAA=");
}

#pragma mark - Answers that are not an update

static void checkThatItIsTriedAgain(NSInteger status, NSArray<NSString *> *chunks)
{
    serverStatus = status;
    NSMutableArray *data = [NSMutableArray array];
    for (NSString *chunk in chunks) {
        [data addObject:[chunk dataUsingEncoding:NSUTF8StringEncoding]];
    }
    serverChunks = data;
    CHECK(download(OtherHash, NO), @"%ld with %@ was accepted", (long)status, chunks);
    CHECK(![CodePush isFailedHash:OtherHash], @"%ld with %@ blocks the update", (long)status, chunks);
}

static void checkAnswers(void)
{
    serverHeaders = @{ @"Content-Type": @"text/html" };
    checkThatItIsTriedAgain(200, @[@"<html>Login</html>"]);
    checkThatItIsTriedAgain(200, @[@"\uFEFF\r\n\t <!DOCTYPE html>"]);
    checkThatItIsTriedAgain(200, @[@"\n\n", @"  \n ", @"<html>Login</html>"]);
    for (NSNumber *status in @[@201, @204, @206, @302]) {
        checkThatItIsTriedAgain(status.integerValue, @[@"text"]);
    }
}

TEST(webPageIsNotAnUpdate)
{
    checkAnswers();
}

TEST(webPageDoesNotBlockASignedUpdate)
{
    ourKey(); // The app has a public key from now on.
    checkAnswers();
}

TEST(bundleWithALessThanSignIsAnUpdate)
{
    serverChunks = @[[@" a<b" dataUsingEncoding:NSUTF8StringEncoding]];
    NSError *error = download(@"hash", NO);
    CHECK(!error, @"%@", error);
}

#pragma mark - A bundle from Metro

TEST(restartKeepsTheBundleOfMetro)
{
    NSURL *metro = [NSURL URLWithString:@"http://localhost:8081/index.bundle?platform=ios"];
    install(@"update", CodePushInstallModeOnNextRestart);
    RCTBundleManager *manager = module.bundleManager;
    manager.bundleURL = metro;
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
    CHECK([manager.bundleURL isEqual:metro], @"Loads %@", manager.bundleURL);
}

#pragma mark - The error of a failed update

static void setReportErrors(id value)
{
    Method method = class_getInstanceMethod(NSBundle.class, @selector(objectForInfoDictionaryKey:));
    id (*original)(id, SEL, NSString *) = (void *)method_getImplementation(method);
    method_setImplementation(method, imp_implementationWithBlock(^id(id self, NSString *key) {
        return [key isEqualToString:@"CodePushReportErrors"] ? value : original(self, @selector(objectForInfoDictionaryKey:), key);
    }));
    setenv("CODEPUSH_TEST_REPORT_ERRORS", "YES", 1); // The next launch has it from its start.
}

static NSDictionary *savedErrors(void)
{
    return [NSUserDefaults.standardUserDefaults dictionaryForKey:@"CODE_PUSH_UPDATE_ERRORS"];
}

static NSError *javaScriptError(NSString *message, id stack)
{
    return [NSError errorWithDomain:@"RCTErrorDomain" code:0 userInfo:@{
        NSLocalizedDescriptionKey: [@"Unhandled JS Exception: " stringByAppendingString:message], RCTJSStackTraceKey: stack }];
}

static NSArray *stackOf(NSUInteger count, NSString *function)
{
    NSMutableArray *frames = [NSMutableArray array];
    for (NSUInteger i = 0; i < count; i++) {
        [frames addObject:@{ @"methodName": function, @"file": @"/var/mobile/Containers/Data/ID/app.jsbundle", @"lineNumber": @1, @"column": @(i) }];
    }
    return frames;
}

// Without a handler, React Native throws an exception. Returns it.
static NSException *fail(NSString *message, id stack)
{
    @try {
        RCTFatal(javaScriptError(message, stack));
    } @catch (NSException *exception) {
        return exception;
    }
    return nil;
}

// The error ends the first start of an update. Returns what the next launch reports.
static NSDictionary *failureAfter(NSString *message, id stack)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 2) {
        fail(message, stack);
        launchAgain(UIApplicationStateActive);
    }
    return nextReport()[@"failure"];
}

TEST(errorOfAFailedUpdateIsInTheReport)
{
    setReportErrors(@"true");
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 2) {
        CHECK(fail(@"[runtime not ready]: TypeError: x is not a function", stackOf(2, @"render")), @"The app did not end");
        CHECK([savedErrors()[@"second"][@"time"] doubleValue] > 1e12, @"Saved: %@", savedErrors());
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    NSDictionary *expected = @{ @"reason": @"crashed", @"name": @"TypeError", @"message": @"x is not a function", @"stack": @"render@app.jsbundle:1:0\nrender@app.jsbundle:1:1" };
    CHECK([report[@"failure"] isEqual:expected], @"Report: %@", report);
    CHECK([report[@"package"][@"packageHash"] isEqualToString:@"second"], @"Report: %@", report);
    call(^{ [module saveStatusReportForRetry:report]; });
    CHECK([nextReport()[@"failure"] isEqual:expected], @"The error is not in the second try");
    reportArrives(report);
    CHECK(!savedErrors(), @"Still there: %@", savedErrors());
}

TEST(nothingIsSavedWithoutTheOption)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    __block int handlers = 0;
    RCTAddLogFunction(^(RCTLogLevel level, RCTLogSource source, NSString *fileName, NSNumber *lineNumber, NSString *message) { handlers += RCTGetFatalHandler() != nil; });
    fail(@"Error: x", stackOf(1, @"f"));
    CHECK(handlers == 0 && !savedErrors(), @"%d handlers, saved: %@", handlers, savedErrors());
    [CodePush rollbackPackage];
    NSDictionary *report = nextReport();
    CHECK(report.count == 2 && report[@"package"] && report[@"status"], @"Report: %@", report);
}

TEST(errorIsRemovedWhenTheOptionIsGone)
{
    [NSUserDefaults.standardUserDefaults setObject:@{ @"old": @{} } forKey:@"CODE_PUSH_UPDATE_ERRORS"];
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateActive);
    }
    [NSUserDefaults.standardUserDefaults setObject:@{ @"old": @{} } forKey:@"CODE_PUSH_UPDATE_ERRORS"];
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK(!savedErrors(), @"Still there: %@", savedErrors());
}

TEST(appEndsAsWithoutTheOption)
{
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    NSString *message = [@"Error: " stringByPaddingToLength:300 withString:@"long " startingAtIndex:0];
    NSException *without = fail(message, stackOf(3, @"f"));
    setReportErrors(@YES);
    NSException *with = fail(message, stackOf(3, @"f"));
    CHECK(with && [with.name isEqualToString:without.name] && [with.reason isEqualToString:without.reason] && [with.userInfo isEqual:without.userInfo], @"%@ and %@", without, with);
    CHECK(!RCTGetFatalHandler(), @"A handler stays");
    CHECK(savedErrors().count == 1, @"Saved: %@", savedErrors());
}

// Also one that the app sets after the update started, as a crash reporter does.
TEST(handlerOfTheAppGetsTheErrorOnce)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    for (int i = 1; i <= 2; i++) {
        NSMutableArray *errors = [NSMutableArray array];
        RCTFatalHandler handler = ^(NSError *error) { [errors addObject:error]; };
        RCTSetFatalHandler(handler);
        NSError *error = javaScriptError([NSString stringWithFormat:@"Error: %d", i], NSNull.null);
        RCTFatal(error);
        CHECK(errors.count == 1 && errors[0] == error, @"Got %@", errors);
        CHECK(RCTGetFatalHandler() == handler, @"The handler is another one");
    }
    NSDictionary *saved = savedErrors()[@"second"];
    CHECK([saved[@"message"] isEqualToString:@"1"], @"Not the first error: %@", saved);
    CHECK(!saved[@"stack"], @"A stack that is not known is left out: %@", saved);
}

TEST(errorOfAnUpdateThatIsReadyIsNotSaved)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    fail(@"Error: early", stackOf(1, @"f"));
    CHECK(savedErrors()[@"second"], @"Nothing was saved");
    confirm();
    CHECK(!savedErrors(), @"Still there: %@", savedErrors());
    fail(@"Error: late", stackOf(1, @"f"));
    CHECK(!savedErrors(), @"Saved: %@", savedErrors());
}

TEST(errorOfTheStoreBundleIsNotSaved)
{
    setReportErrors(@YES);
    install(@"update", CodePushInstallModeOnNextRestart);
    fail(@"Error: x", stackOf(1, @"f"));
    CHECK(!savedErrors(), @"Saved: %@", savedErrors());
}

TEST(errorGoesAwayWithItsUpdate)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    fail(@"Error: x", stackOf(1, @"f"));
    CHECK(savedErrors()[@"second"], @"Nothing was saved");
    install(@"third", CodePushInstallModeOnNextRestart);
    CHECK(!savedErrors(), @"Still there: %@", savedErrors());
}

TEST(longErrorIsCut)
{
    // The limit is in the middle of a character of two units.
    NSString *message = [[@"" stringByPaddingToLength:499 withString:@"m" startingAtIndex:0] stringByAppendingString:[@"" stringByPaddingToLength:100000 withString:@"\U0001F600" startingAtIndex:0]];
    NSDictionary *failure = failureAfter([@"Error: " stringByAppendingString:message], stackOf(100, @"f"));
    CHECK([failure[@"message"] length] == 499, @"%lu characters", (unsigned long)[failure[@"message"] length]);
    CHECK([failure[@"stack"] componentsSeparatedByString:@"\n"].count == 20, @"Stack: %@", failure[@"stack"]);
}

// 41 s on a Mac when the time grew with the square of the slashes, and base64 is full of them. Counted is the time of
// the processor, and the limit is more than 100 times of what it takes, so a busy computer does not matter.
TEST(manySlashesDoNotHoldTheApp)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    NSString *slashes = [@"" stringByPaddingToLength:10000 withString:@"/" startingAtIndex:0];
    clock_t start = clock();
    fail([@"Error: " stringByAppendingString:slashes], stackOf(1, @"f"));
    [CodePushTelemetryManager withoutFolders:slashes];
    double seconds = (double)(clock() - start) / CLOCKS_PER_SEC;
    CHECK(seconds < 0.5, @"It took %f s", seconds);
    CHECK([savedErrors()[@"second"][@"message"] length] == 500, @"Saved: %@", savedErrors());
}

static NSString *(*withoutFolders)(id self, SEL command, NSString *text);
static BOOL isLockFree = NO;

static NSString *withoutFoldersWhileAnotherThreadNeedsTheLock(id self, SEL command, NSString *text)
{
    dispatch_semaphore_t hasLock = dispatch_semaphore_create(0);
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        [CodePushTelemetryManager removeErrorsOfUpdatesExcept:nil];
        dispatch_semaphore_signal(hasLock);
    });
    isLockFree = dispatch_semaphore_wait(hasLock, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) == 0;
    return withoutFolders(self, command, text);
}

// The rollback on the main thread needs the same lock.
TEST(searchInTheMessageDoesNotHoldTheLock)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    withoutFolders = (void *)method_setImplementation(class_getClassMethod(CodePushTelemetryManager.class, @selector(withoutFolders:)), (IMP)withoutFoldersWhileAnotherThreadNeedsTheLock);
    fail(@"Error: x", stackOf(1, @"f"));
    CHECK(isLockFree, @"Another thread waits for the search");
    CHECK(savedErrors()[@"second"], @"Nothing was saved");
}

TEST(longStackIsCut)
{
    NSDictionary *failure = failureAfter(@"Error: x", stackOf(20, [@"" stringByPaddingToLength:1000 withString:@"f" startingAtIndex:0]));
    CHECK([failure[@"stack"] length] == 4000, @"Another length");
}

TEST(pathsOfTheInstallationAreNotSaved)
{
    NSDictionary *failure = failureAfter(@"Error: see https://a.test/b/c\n    at App (/var/mobile/Containers/Data/Application/ID/Library/Application Support/CodePush/x/app.jsbundle:1:2)\n    at B (file:///var/ID/main.jsbundle:3:4)", stackOf(1, @"f"));
    NSString *message = failure[@"message"];
    CHECK([message isEqualToString:@"see https://a.test/b/c\n    at App (app.jsbundle:1:2)\n    at B (main.jsbundle:3:4)"], @"%@", message);

    NSDictionary<NSString *, NSString *> *others = @{
        @"": @"",
        @"no path": @"no path",
        @"/app.jsbundle": @"/app.jsbundle",
        @"a bundle and /var/ID/x.png": @"a bundle and /var/ID/x.png",
        @"/var/ID/x.bundle/image.png": @"x.bundle/image.png",
        @"/a/one.bundle /b/two.bundle": @"two.bundle",
        @"/a/one.bundle\n/b/two.bundle": @"one.bundle\ntwo.bundle",
        @"at file:///a/x.bundle:1 and /b/y.bundle:2": @"at x.bundle:1 and y.bundle:2",
        @"file:///x.bundle": @"file:x.bundle",
    };
    for (NSString *text in others) {
        NSString *result = [CodePushTelemetryManager withoutFolders:text];
        CHECK([result isEqualToString:others[text]], @"%@ became %@", text, result);
    }
}

// The path of a simulator has the user name of the developer, and it is so long that many lines are short without it.
TEST(pathAcrossTheCutIsNotSaved)
{
    NSString *identifier = @"8C0E6F0A-1111-2222-3333-444455556666";
    NSString *line = [NSString stringWithFormat:@"\n    at M (/Users/developer/Library/Developer/CoreSimulator/Devices/%@/data/Containers/Data/Application/%@/Library/Application Support/CodePush/%@/CodePush/main.jsbundle:1:2)", identifier, identifier, OtherHash];
    NSString *stack = [@"" stringByPaddingToLength:100 * line.length withString:line startingAtIndex:0];
    // Each position of the cut in a line.
    for (NSUInteger shift = 0; shift < line.length; shift++) {
        NSString *message = [[@"" stringByPaddingToLength:shift withString:@"m" startingAtIndex:0] stringByAppendingString:stack];
        NSString *saved = [CodePushTelemetryManager entryOfError:javaScriptError(message, NSNull.null)][@"message"];
        if ([saved containsString:@"/Users"]) {
            CHECK(NO, @"Shift %lu: %@", (unsigned long)shift, saved);
            break;
        }
    }
}

// For example a crash in native code, or before the first line of JavaScript.
TEST(crashWithoutAnErrorHasOnlyTheReason)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 2) {
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([report[@"failure"] isEqual:@{ @"reason": @"no_start" }], @"Report: %@", report);
}

// An app with its own fatal handler goes on after the error. The reason must fit to the error in the same report.
TEST(updateWithASavedErrorCrashedAlsoWhenItsLastStartHadNone)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 2) {
        RCTSetFatalHandler(^(NSError *error) {});
        fail(@"Error: x", stackOf(1, @"f"));
        closeTheApp();
    }
    if (launchNumber() == 3) {
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([report[@"failure"][@"reason"] isEqual:@"crashed"] && [report[@"failure"][@"message"] isEqual:@"x"], @"Report: %@", report);
    CHECK([report[@"package"][@"failedReason"] isEqual:@"crashed"], @"Report: %@", report);
}

TEST(refusalHasItsReasonInTheFailure)
{
    setReportErrors(@YES);
    if (launchNumber() == 0) {
        begin(YES);
        checkRefused(@"unsigned", zip(update(@"new")), hashOf(update(@"new")));
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([report[@"failure"] isEqual:@{ @"reason": @"signature_missing" }], @"Report: %@", report);
}

// JavaScript can take the update off the failed list before the server has the report.
static NSDictionary *reportWithoutTheFailedList(NSString *message)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    if (launchNumber() == 2) {
        if (message) {
            fail(message, stackOf(1, @"f"));
        }
        launchAgain(UIApplicationStateActive);
    }
    [NSUserDefaults.standardUserDefaults removeObjectForKey:@"CODE_PUSH_FAILED_UPDATES"];
    NSDictionary *report = nextReport();
    CHECK([report[@"status"] isEqualToString:@"DeploymentFailed"], @"Report: %@", report);
    return report;
}

TEST(errorHasAReasonWithoutTheFailedList)
{
    NSDictionary *report = reportWithoutTheFailedList(@"Error: x");
    CHECK([report[@"failure"][@"reason"] isEqualToString:@"crashed"], @"Report: %@", report);
}

TEST(unknownReasonIsNotInTheReport)
{
    NSDictionary *report = reportWithoutTheFailedList(nil);
    CHECK(!report[@"failure"], @"Report: %@", report);
}

static void refuseToSaveErrors(id self, SEL command, id value, NSString *key)
{
    if ([key isEqualToString:@"CODE_PUSH_UPDATE_ERRORS"]) {
        [NSException raise:NSGenericException format:@"The disk is full"];
    }
    saveValue(self, command, value, key);
}

TEST(errorOfTheAppSurvivesAFullDisk)
{
    setReportErrors(@YES);
    startSecondUpdateInLaunch2(UIApplicationStateActive);
    __block int errors = 0;
    RCTSetFatalHandler(^(NSError *error) { errors++; });
    saveValue = (void *)method_setImplementation(class_getInstanceMethod(NSUserDefaults.class, @selector(setObject:forKey:)), (IMP)refuseToSaveErrors);
    RCTFatal(javaScriptError(@"Error: x", stackOf(1, @"f")));
    CHECK(errors == 1, @"The handler got %d errors", errors);
}

// The old bundle runs to its end after the restart. Its error must not go to the server as one of the new update.
TEST(errorOfTheOldBundleIsNotSavedForTheNewUpdate)
{
    setReportErrors(@YES);
    restartIntoASlowUpdate(YES);
    RCTFatal(javaScriptError(@"Error: old", stackOf(1, @"f")));
    CHECK(!savedErrors(), @"Saved: %@", savedErrors());

    call(^{ [moduleInvalidatedLate invalidate]; });
    RCTFatal(javaScriptError(@"Error: new", stackOf(1, @"f")));
    CHECK([savedErrors()[@"second"][@"message"] isEqualToString:@"new"], @"Saved: %@", savedErrors());
}

// The new update is marked as loading before the reload, and the new module comes later. Until then the old bundle still
// runs, for example the cleanup of its effects.
static void checkErrorDuringTheReload(NSString *oldBundle)
{
    setReportErrors(@YES);
    if (launchNumber() == 0) {
        if (oldBundle) {
            install(oldBundle, CodePushInstallModeOnNextRestart);
        }
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeOnNextRestart);
        __block int errors = 0;
        RCTSetFatalHandler(^(NSError *error) { errors++; });
        CodePush *oldModule = module;
        invalidateIsLate = YES;
        [NSNotificationCenter.defaultCenter addObserverForName:@"RCTTriggerReloadCommandNotification" object:nil queue:nil usingBlock:^(NSNotification *notification) {
            CHECK(module == oldModule && [pendingUpdate()[@"hash"] isEqual:@"second"] && [pendingUpdate()[@"isLoading"] boolValue], @"Another moment: %@", pendingUpdate());
            RCTFatal(javaScriptError(@"Error: old, before the new module", stackOf(1, @"f")));
        }];
        restart(NO);
        CHECK(module != oldModule, @"There is no new module");
        RCTFatal(javaScriptError(@"Error: old, after the new module", stackOf(1, @"f")));
        CHECK(errors == 2, @"The handler of the app got %d errors", errors);
        CHECK(!savedErrors(), @"Saved: %@", savedErrors());
        call(^{ [oldModule invalidate]; });
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([failedHash(report) isEqual:@"second"] && [report[@"failure"] isEqual:@{ @"reason": @"no_start" }], @"Report: %@", report);
}

TEST(errorOfTheStoreBundleDuringTheReloadIsNotSavedForTheUpdate) { checkErrorDuringTheReload(nil); }
TEST(errorOfAnUpdateDuringTheReloadIsNotSavedForTheNextOne) { checkErrorDuringTheReload(@"first"); }

#pragma mark - Values of the library

static BOOL setValue(NSString *key, NSString *value)
{
    __block id answer = nil;
    call(^{ [module setLibraryValue:key value:value resolve:^(id result) { answer = result; } reject:ignoreError]; });
    CHECK([answer isKindOfClass:[NSNumber class]], @"%@ answered %@", key, answer);
    return [answer boolValue];
}

static NSString *getValue(NSString *key)
{
    __block id answer = @"no answer";
    call(^{ [module getLibraryValue:key resolve:^(id result) { answer = result; } reject:ignoreError]; });
    return answer;
}

static NSString *text(NSUInteger length)
{
    return [@"" stringByPaddingToLength:length withString:@"x" startingAtIndex:0];
}

TEST(libraryValueStaysAfterTheNextStart)
{
    if (launchNumber() == 0) {
        CHECK(!getValue(@"a"), @"Got %@", getValue(@"a"));
        CHECK(setValue(@"a", @"first") && setValue(@"a", @"\u00e9 \U0001F600") && setValue(@"empty", @""), @"Not saved");
        launchAgain(UIApplicationStateActive);
    }
    CHECK([getValue(@"a") isEqualToString:@"\u00e9 \U0001F600"], @"Got %@", getValue(@"a"));
    CHECK([getValue(@"empty") isEqualToString:@""], @"Got %@", getValue(@"empty"));
}

TEST(nullRemovesALibraryValue)
{
    CHECK(setValue(@"a", @"1") && setValue(@"b", @"2"), @"Not saved");
    CHECK(setValue(@"a", nil) && setValue(@"never there", nil), @"Another answer");
    CHECK(!getValue(@"a") && [getValue(@"b") isEqualToString:@"2"], @"a is %@, b is %@", getValue(@"a"), getValue(@"b"));
}

TEST(tooLongLibraryValueIsRefused)
{
    CHECK(setValue(text(64), text(4096)), @"The limits are not allowed");
    CHECK([getValue(text(64)) length] == 4096, @"Another length");
    CHECK(!setValue(text(64), text(4097)), @"The value is too long");
    CHECK([getValue(text(64)) length] == 4096, @"The value before is gone");
    CHECK(!setValue(text(65), @"1") && !getValue(text(65)), @"The key is too long");
    CHECK(!setValue(@"", @"1") && !getValue(@""), @"The key is empty");
    CHECK(!setValue(nil, @"1") && !getValue(nil), @"There is no key");
}

TEST(fiftyLibraryValuesAreTheLimit)
{
    for (int i = 0; i < 50; i++) {
        CHECK(setValue(@(i).stringValue, @"old"), @"Key %d was refused", i);
    }
    CHECK(!setValue(@"one more", @"1") && !getValue(@"one more"), @"More than 50 keys");
    CHECK(setValue(@"7", @"new") && [getValue(@"7") isEqualToString:@"new"], @"An old key cannot be changed");
    CHECK(setValue(@"8", nil) && setValue(@"one more", @"1"), @"The place of a removed key is not free");
}

// A key with the name of a key of the native code.
TEST(libraryValueIsAwayFromTheStateOfTheLibrary)
{
    install(@"update", CodePushInstallModeOnNextRestart);
    NSDictionary *pendingUpdate = [NSUserDefaults.standardUserDefaults dictionaryForKey:@"CODE_PUSH_PENDING_UPDATE"];
    CHECK(pendingUpdate && !getValue(@"CODE_PUSH_PENDING_UPDATE"), @"Got %@", getValue(@"CODE_PUSH_PENDING_UPDATE"));
    CHECK(setValue(@"CODE_PUSH_PENDING_UPDATE", @"x") && setValue(@"CODE_PUSH_PENDING_UPDATE", nil), @"Not saved");
    CHECK([[NSUserDefaults.standardUserDefaults dictionaryForKey:@"CODE_PUSH_PENDING_UPDATE"] isEqual:pendingUpdate], @"The state was changed");
}

TEST(libraryValueStaysWhenTheUpdatesAreCleared)
{
    CHECK(setValue(@"a", @"1"), @"Not saved");
    [CodePush clearUpdates];
    CHECK([getValue(@"a") isEqualToString:@"1"], @"Got %@", getValue(@"a"));
}

#pragma mark - Program

int main(int argc, char **argv)
{
    @autoreleasepool {
        setvbuf(stdout, NULL, _IONBF, 0);
        NSString *name = argc > 1 ? @(argv[1]) : @"--list";
        if ([name isEqualToString:@"--list"]) {
            puts([[tests.allKeys sortedArrayUsingSelector:@selector(compare:)] componentsJoinedByString:@"\n"].UTF8String ?: "");
            return 0;
        }
        if (!tests[name]) {
            printf("There is no test %s\n", name.UTF8String);
            return 1;
        }

        method_setImplementation(class_getClassMethod(CodePush.class, @selector(getApplicationSupportDirectory)), (IMP)supportDirectory);
        [NSURLProtocol registerClass:FakeServer.class];
        methodQueue = dispatch_queue_create("CodePush", DISPATCH_QUEUE_SERIAL);
        progressEvents = [NSMutableArray new];

        if (getenv("CODEPUSH_TEST_REPORT_ERRORS")) {
            setReportErrors(@YES);
        }
        if ([name hasPrefix:@"beforeTheStart"]) {
            tests[name]();
            return failures > 0;
        }

        RCTSharedApplication().applicationState = [NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_STATE"] integerValue];
        [CodePush bundleURL];
        startModule();
        showContent();
        tests[name]();
        return failures > 0;
    }
}
