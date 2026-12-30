#import "CodePush.h"
#import <CommonCrypto/CommonCrypto.h>
#import <crt_externs.h>
#import <objc/runtime.h>
#import "SSZipArchive.h"

#define CHECK(condition, ...) do { if (!(condition)) { printf("%s:%d: %s\n", __FILE_NAME__, __LINE__, [NSString stringWithFormat:__VA_ARGS__].UTF8String); failures++; } } while (0)

@interface CodePush (Tests) <RCTBridgeModule>
+ (BOOL)hasScenes;
- (void)getNewStatusReport:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)recordStatusReported:(NSDictionary *)statusReport;
- (void)saveStatusReportForRetry:(NSDictionary *)statusReport;
- (void)setLatestRollbackInfo:(NSString *)packageHash resolve:(RCTPromiseResolveBlock)resolve reject:(RCTPromiseRejectBlock)reject;
- (void)allow:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)disallow:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)clearPendingRestart:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)restartApp:(BOOL)onlyIfUpdateIsPending resolve:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)notifyApplicationReady:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)getUpdateMetadata:(CodePushUpdateState)state resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)downloadUpdate:(NSDictionary *)package notifyProgress:(BOOL)notifyProgress resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
- (void)installUpdate:(NSDictionary *)package installMode:(CodePushInstallMode)mode minimumBackgroundDuration:(int)duration resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject;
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

#pragma mark - React Native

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

@implementation FakeServer
+ (BOOL)canInitWithRequest:(NSURLRequest *)request { return YES; }
+ (NSURLRequest *)canonicalRequestForRequest:(NSURLRequest *)request { return request; }
- (void)startLoading
{
    serverRequests++;
    NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:self.request.URL statusCode:serverStatus HTTPVersion:@"HTTP/1.1" headerFields:serverHeaders];
    [self.client URLProtocol:self didReceiveResponse:response cacheStoragePolicy:NSURLCacheStorageNotAllowed];
    for (NSData *chunk in serverChunks) {
        [NSThread sleepForTimeInterval:serverDelay];
        [self.client URLProtocol:self didLoadData:chunk];
    }
    [self.client URLProtocolDidFinishLoading:self];
}
- (void)stopLoading {}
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

static NSDictionary *pendingUpdate(void)
{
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

// The Info.plist of the tests has no scenes. A test switches them on for its next launches.
static BOOL hasScenes(id self, SEL command)
{
    return NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_SCENES"] != nil;
}

static NSMutableDictionary<NSString *, dispatch_block_t> *tests;

#define TEST(name) \
    static void name(void); \
    __attribute__((constructor)) static void register_##name(void) { if (!tests) tests = [NSMutableDictionary new]; tests[@#name] = ^{ name(); }; } \
    static void name(void)

#pragma mark - Download

__attribute__((unused)) static void unused_httpErrorDoesNotBlockTheUpdate(void)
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

__attribute__((unused)) static void unused_emptyResponseDoesNotBlockTheUpdate(void)
{
    serverChunks = @[];
    CHECK(download(@"hash", NO), @"An empty response was accepted");
    CHECK(![CodePush isFailedHash:@"hash"], @"An empty response put the update on the failed list");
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

__attribute__((unused)) static void unused_partialWritesKeepTheFileRight(void)
{
    NSData *data = [@"0123456789" dataUsingEncoding:NSUTF8StringEncoding];
    CodePushDownloadHandler *download = handler(4, ^{}, ^(NSError *error) { CHECK(NO, @"Failed: %@", error); });
    [download connection:nil didReceiveData:data];
    NSData *written = ((SlowStream *)download.outputFileStream).written;
    CHECK([written isEqualToData:data], @"Wrote %@", [[NSString alloc] initWithData:written encoding:NSUTF8StringEncoding]);
}

__attribute__((unused)) static void unused_diskThatTakesNothingEndsWithAnError(void)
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
__attribute__((unused)) static void unused_otherLengthDoesNotStopTheApp(void)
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

__attribute__((unused)) static void unused_otherHashIsOnlyLoggedByDefault(void)
{
    serveZip();
    NSString *log = logOf(^{ CHECK(!download(@"other", NO), @"The update was refused"); });
    CHECK([log containsString:hashWarning], @"Nothing in the log: %@", log);
    CHECK(numberOfLinesWithHashes(log) == 1, @"More than one line: %@", log);
    CHECK(![CodePush isFailedHash:@"other"], @"The update is on the failed list");
}

__attribute__((unused)) static void unused_rightHashIsNotInTheLogByDefault(void)
{
    NSString *hash = serveZip();
    NSString *log = logOf(^{ NSError *error = download(hash, NO); CHECK(!error, @"%@", error); });
    CHECK(numberOfLinesWithHashes(log) == 0, @"The log has %@", log);
}

__attribute__((unused)) static void unused_otherHashIsRefusedWithTheOption(void)
{
    serveZip();
    for (id value in @[@YES, @"true"]) {
        setOption(value);
        CHECK(download(@"other", NO), @"The update was accepted");
    }
}

__attribute__((unused)) static void unused_rightHashIsAcceptedWithTheOption(void)
{
    NSString *hash = serveZip();
    setOption(@YES);
    NSString *log = logOf(^{ NSError *error = download(hash, NO); CHECK(!error, @"%@", error); });
    CHECK(![log containsString:hashWarning], @"Warning for a right hash: %@", log);
}

// The server uses the hash of the file for a release that is one file.
__attribute__((unused)) static void unused_singleFileIsComparedWithItsOwnHash(void)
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
__attribute__((unused)) static void unused_progressArrivesDuringTheDownload(void)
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

__attribute__((unused)) static void unused_manyChunksDoNotMakeManyEvents(void)
{
    // With a pause, because the system joins chunks that come at the same time.
    serve(300, 0.001, YES);
    NSDate *start = [NSDate date];
    download(@"hash", YES);
    NSUInteger frames = -start.timeIntervalSinceNow * 60;
    CHECK(progressEvents.count <= frames + 2, @"%lu events in %lu frames", progressEvents.count, frames);
    CHECK([progressEvents.lastObject[@"receivedBytes"] longLongValue] == 30000, @"%@", progressEvents.lastObject);
}

__attribute__((unused)) static void unused_lastProgressArrivesWithoutAKnownLength(void)
{
    serve(1000, 0, NO);
    download(@"hash", YES);
    CHECK([progressEvents.lastObject[@"receivedBytes"] longLongValue] == 100000, @"%@", progressEvents.lastObject);
}

__attribute__((unused)) static void unused_noProgressWhenNobodyAsksForIt(void)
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

__attribute__((unused)) static void unused_timeBeforeTheInstallCountsOnResume(void)
{
    leaveApp();
    pass(1.1);
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    CHECK(reloads == 0, @"Restarted in the background");
    openApp();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_shortTimeInTheBackgroundDoesNotRestart(void)
{
    leaveApp();
    installAfter(@"new", CodePushInstallModeOnNextResume, 5);
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_earlierTimeInTheBackgroundDoesNotCount(void)
{
    leaveApp();
    pass(1.1);
    openApp();
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_installInTheBackgroundRestartsThereAfterTheRestOfTheTime(void)
{
    leaveApp();
    pass(0.7);
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 1);
    CHECK(reloads == 0, @"Restarted too early");
    pass(0.5);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_openingTheAppStopsTheRestartInTheBackground(void)
{
    leaveApp();
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 1);
    openApp();
    pass(1.2);
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_installInTheForegroundDoesNotRestart(void)
{
    leaveApp();
    openApp();
    installAfter(@"new", CodePushInstallModeOnNextSuspend, 0);
    pass(0.3);
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_startInTheBackgroundCountsAsTimeInTheBackground(void)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateBackground);
    }
    pass(1.1);
    installAfter(@"new", CodePushInstallModeOnNextResume, 1);
    openApp();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_nextRestartAfterNextResumeDoesNotRestartOnResume(void)
{
    installAfter(@"first", CodePushInstallModeOnNextResume, 0);
    installAfter(@"second", CodePushInstallModeOnNextRestart, 0);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_durationOfTheLastInstallCounts(void)
{
    installAfter(@"first", CodePushInstallModeOnNextResume, 0);
    installAfter(@"second", CodePushInstallModeOnNextResume, 5);
    leaveApp();
    openApp();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_nextRestartAfterNextSuspendStopsTheRestartInTheBackground(void)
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

__attribute__((unused)) static void unused_updateStaysWhenTheAppEndsAfterItsStartAndRestartInTheBackground(void)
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

__attribute__((unused)) static void unused_updateStaysWhenTheAppEndsAfterTheUserLeftIt(void)
{
    if (launchNumber() == 0) {
        leaveApp();
        restartInTheBackgroundAndEnd(@"good");
    }
    CHECK([runningBundle() isEqualToString:@"good"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:@"good"], @"The good update is on the failed list");
}

__attribute__((unused)) static void unused_updateThatCrashesAfterARestartInTheBackgroundIsRolledBack(void)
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

__attribute__((unused)) static void unused_updateThatCrashesWhenTheUserOpensTheAppIsRolledBack(void)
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

__attribute__((unused)) static void unused_updateThatCrashesOnlyInTheBackgroundIsRolledBack(void)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateActive);
    }
    crashAtEveryStartInTheBackground();
}

__attribute__((unused)) static void unused_updateThatCrashesOnlyInTheBackgroundIsRolledBackWithScenes(void)
{
    if (launchNumber() == 0) {
        setenv("CODEPUSH_TEST_SCENES", "1", 1);
        launchAgain(UIApplicationStateActive);
    }
    CHECK([CodePush hasScenes], @"The app has no scenes");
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

__attribute__((unused)) static void unused_updateStaysWhenTheAppEndsThreeTimesInTheBackground(void)
{
    if (launchNumber() == 0) {
        launchAgain(UIApplicationStateActive);
    }
    endThreeTimesInTheBackground();
}

__attribute__((unused)) static void unused_updateStaysWhenTheAppEndsThreeTimesInTheBackgroundWithScenes(void)
{
    if (launchNumber() == 0) {
        setenv("CODEPUSH_TEST_SCENES", "1", 1);
        launchAgain(UIApplicationStateActive);
    }
    endThreeTimesInTheBackground();
}

// Only a restart in the background counts as interrupted.
__attribute__((unused)) static void unused_updateThatCrashesAfterARestartOnTheScreenIsRolledBackAtOnce(void)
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

#pragma mark - Restart

__attribute__((unused)) static void unused_queuedRestartWithoutAnUpdateIsDone(void)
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

__attribute__((unused)) static void unused_queuedRestartOnlyForAnUpdateIsNotDoneWithoutOne(void)
{
    call(^{
        [module disallow:ignoreResult rejecter:ignoreError];
        [module restartApp:YES resolve:ignoreResult rejecter:ignoreError];
        [module allow:ignoreResult rejecter:ignoreError];
    });
    settle();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_secondQueuedRestartIsDoneWhenTheFirstHasNothingToDo(void)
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

static void restart(BOOL onlyIfUpdateIsPending)
{
    call(^{ [module restartApp:onlyIfUpdateIsPending resolve:ignoreResult rejecter:ignoreError]; });
    settle();
}

__attribute__((unused)) static void unused_restartWaitsForTheFirstScreen(void)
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
__attribute__((unused)) static void unused_restartWithoutAScreenComesFiveSecondsAfterItsRequest(void)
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

__attribute__((unused)) static void unused_laterRestartWithoutAScreenWaitsToo(void)
{
    startWithoutContent(nil);
    waitUntil(^{ return NO; }, MoreThanTheLongestWait);
    restart(NO);
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_restartWithContentDoesNotWait(void)
{
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_moduleMadeAfterTheContentDoesNotWait(void)
{
    [CodePush bundleURL];
    showContent();
    startModule();
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_restartWithABridgeProxyWaits(void)
{
    startWithoutContent((RCTBridge *)[BridgeProxy alloc]);
    restart(NO);
    CHECK(reloads == 0, @"Restarted while the first screen was starting");
    showContent();
    settle();
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_restartInTheOldArchitectureDoesNotWait(void)
{
    startWithoutContent([RCTBridge new]);
    restart(NO);
    CHECK(reloads == 1, @"%d restarts", reloads);
}

__attribute__((unused)) static void unused_waitingRestartCanBeCleared(void)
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

__attribute__((unused)) static void unused_waitingRestartCanBeDisallowed(void)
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

__attribute__((unused)) static void unused_allowRestartDoesNotSkipTheWait(void)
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

__attribute__((unused)) static void unused_manyWaitingRestartsMakeOne(void)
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
__attribute__((unused)) static void unused_reloadBySomeoneElseEndsTheWait(void)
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
__attribute__((unused)) static void unused_oldModuleThatIsInvalidatedLateDoesNotRestart(void)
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
__attribute__((unused)) static void unused_invalidatedModuleDoesNotRestartBeforeTheNewOneExists(void)
{
    startWithoutContent(nil);
    restart(NO);
    call(^{ [module invalidate]; });
    showContent();
    settle();
    CHECK(reloads == 0, @"%d restarts", reloads);
}

// The timer of the old module would restart the app while the update starts, and roll it back.
__attribute__((unused)) static void unused_reloadBySomeoneElseStopsTheSuspendTimer(void)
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

__attribute__((unused)) static void unused_suspendTimerOfAModuleThatIsInvalidatedLateDoesNotRestart(void)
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
__attribute__((unused)) static void unused_suspendTimerOfTheFirstOfTwoHostsRestarts(void)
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

__attribute__((unused)) static void unused_appThatEndsDuringTheWaitStartsTheUpdate(void)
{
    if (launchNumber() == 0) {
        startWithoutContent(nil);
        install(@"new", CodePushInstallModeImmediate);
        restart(NO);
        [NSNotificationCenter.defaultCenter postNotificationName:UIApplicationWillResignActiveNotification object:nil];
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"new"], @"Runs %@", runningBundle());
    CHECK(![pendingUpdate()[@"isRetried"] boolValue], @"The first start of the update counts as the second");
}

#pragma mark - Rollback protection

static void confirm(void)
{
    call(^{ [module notifyApplicationReady:ignoreResult rejecter:ignoreError]; });
}

__attribute__((unused)) static void unused_waitingUpdateKeepsItsRollbackProtection(void)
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
__attribute__((unused)) static void unused_bundleThatRestartsDoesNotConfirmTheUpdate(void)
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

__attribute__((unused)) static void unused_restartWithoutAnUpdateDoesNotStopTheConfirmation(void)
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
__attribute__((unused)) static void unused_waitingUpdateIsNotShownAsPendingAfterTheConfirmation(void)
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

__attribute__((unused)) static void unused_updateThatRunsIsConfirmed(void)
{
    if (launchNumber() == 0) {
        install(@"good", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    confirm();
    CHECK(!pendingUpdate(), @"The update is not confirmed");
}

// The start of an update without a screen is not registered, but the update runs and can confirm.
__attribute__((unused)) static void unused_updateThatRunsWithoutAScreenIsConfirmed(void)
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

__attribute__((unused)) static void unused_rollbackIsReportedOnce(void)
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

__attribute__((unused)) static void unused_rollbackIsReportedWhenTheAppEndedBeforeTheReport(void)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        launchAgain(UIApplicationStateActive);
    }
    NSDictionary *report = nextReport();
    CHECK([failedHash(report) isEqualToString:@"broken"], @"%@", report);
}

__attribute__((unused)) static void unused_rollbackIsReportedWhenTheAppEndedDuringTheReport(void)
{
    rollBackInLaunch2(@"broken");
    if (launchNumber() == 2) {
        nextReport();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([failedHash(nextReport()) isEqualToString:@"broken"], @"The rollback is not reported");
    CHECK(rollbackCount() == 1, @"Counted %d times", rollbackCount());
}

__attribute__((unused)) static void unused_rollbackIsReportedAgainAfterAnErrorWhileTheBinaryRuns(void)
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
__attribute__((unused)) static void unused_firstRunOfAnUpdateIsReportedBeforeAnOldRollback(void)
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

__attribute__((unused)) static void unused_everyRollbackIsReported(void)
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
__attribute__((unused)) static void unused_refusedRollbackReportDoesNotBlockTheReportOfTheBinary(void)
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

__attribute__((unused)) static void unused_refusedRollbackReportDoesNotBlockTheReportOfTheUpdate(void)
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

__attribute__((unused)) static void unused_refusedReportsTakeTurns(void)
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

__attribute__((unused)) static void unused_reportOfTheBinaryStillArrives(void)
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

__attribute__((unused)) static void unused_updateIsProtectedWhenTheAppDiesRightAfterTheSwitch(void)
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
__attribute__((unused)) static void unused_waitingUpdateIsProtectedWhenTheAppDiesRightBeforeTheSwitch(void)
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

__attribute__((unused)) static void unused_nothingIsPendingWhenTheAppDiesBeforeTheFirstSwitch(void)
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

__attribute__((unused)) static void unused_failedInstallKeepsTheRecordOfTheOtherUpdate(void)
{
    install(@"old", CodePushInstallModeOnNextRestart);
    NSDictionary *record = @{ @"hash": @"old", @"isLoading": @YES, @"isInterrupted": @YES, @"isRetried": @YES, @"startsWithoutScreen": @2 };
    [NSUserDefaults.standardUserDefaults setObject:record forKey:@"CODE_PUSH_PENDING_UPDATE"];
    failInstallPackage();
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK([pendingUpdate() isEqualToDictionary:record], @"Pending: %@", pendingUpdate());
}

__attribute__((unused)) static void unused_failedInstallWithoutAnotherUpdateLeavesNoRecord(void)
{
    failInstallPackage();
    install(@"new", CodePushInstallModeOnNextRestart);
    CHECK(!pendingUpdate(), @"Pending: %@", pendingUpdate());
}

__attribute__((unused)) static void unused_updateThatRunsWithoutAScreenIsConfirmedAfterAFailedInstall(void)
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

__attribute__((unused)) static void unused_finishedInstallLeavesAPlainRecord(void)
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

__attribute__((unused)) static void unused_rubbishInStatusFileIsRemoved(void)
{
    testBrokenFile(@"codepush.json", [@"rubbish" dataUsingEncoding:NSUTF8StringEncoding]);
}

__attribute__((unused)) static void unused_statusFileThatIsNotTextIsRemoved(void)
{
    testBrokenFile(@"codepush.json", [NSData dataWithBytes:"\xff\xfe\xfd" length:3]);
}

__attribute__((unused)) static void unused_emptyStatusFileIsRemoved(void)
{
    testBrokenFile(@"codepush.json", [NSData data]);
}

__attribute__((unused)) static void unused_rubbishInPackageFileIsRemoved(void)
{
    testBrokenFile(@"old/app.json", bytes(100));
}

__attribute__((unused)) static void unused_statusFileWithoutAnObjectIsRemoved(void)
{
    testBrokenFile(@"codepush.json", [@"[]" dataUsingEncoding:NSUTF8StringEncoding]);
}

__attribute__((unused)) static void unused_packageFileWithoutAnObjectIsRemoved(void)
{
    testBrokenFile(@"old/app.json", [@"[]" dataUsingEncoding:NSUTF8StringEncoding]);
}

// For example before the first unlock of the phone. The file is good, so the update must stay.
__attribute__((unused)) static void unused_updateStaysWhenItsFileCannotBeReadNow(void)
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

__attribute__((unused)) static void unused_nullHashIsRefused(void) { checkIsRefused(NSNull.null); }
__attribute__((unused)) static void unused_missingHashIsRefused(void) { checkIsRefused(nil); }
__attribute__((unused)) static void unused_emptyHashIsRefused(void) { checkIsRefused(@""); }
__attribute__((unused)) static void unused_numberAsHashIsRefused(void) { checkIsRefused(@1); }
__attribute__((unused)) static void unused_hashOfTheFolderItselfIsRefused(void) { checkIsRefused(@"."); }
__attribute__((unused)) static void unused_hashOfTheFolderAboveIsRefused(void) { checkIsRefused(@".."); }
__attribute__((unused)) static void unused_hashOutsideTheFolderIsRefused(void) { checkIsRefused(@"../other"); }
__attribute__((unused)) static void unused_hashInsideTheRunningUpdateIsRefused(void) { checkIsRefused(@"running/app.jsbundle"); }
// containsString: does not find a slash that a combining character follows.
__attribute__((unused)) static void unused_hashWithASlashAndACombiningCharacterIsRefused(void) { checkIsRefused(@"a/\u0338b"); }
// No file can have a name with it, and NSFileManager throws an exception.
__attribute__((unused)) static void unused_hashWithANulCharacterIsRefused(void) { checkIsRefused([NSString stringWithFormat:@"a%Cb", (unichar)0]); }
__attribute__((unused)) static void unused_hashWithTheNameOfTheStatusFileIsRefused(void) { checkIsRefused(@"codepush.json"); }
__attribute__((unused)) static void unused_hashWithTheNameOfTheDownloadIsRefused(void) { checkIsRefused(@"download.zip"); }
__attribute__((unused)) static void unused_hashWithTheNameOfTheUnzippedFolderIsRefused(void) { checkIsRefused(@"unzipped"); }

// Other servers can use another format than the CLI.
__attribute__((unused)) static void unused_hashInAnotherFormatIsAccepted(void)
{
    serverChunks = @[[@"bundle" dataUsingEncoding:NSUTF8StringEncoding]];
    for (NSString *hash in @[@"v1.2-beta", @"sha256:Ab+c=", @"..new", @"with space"]) {
        NSError *error = download(hash, NO);
        CHECK(!error, @"%@ was refused: %@", hash, error);
        CHECK([NSFileManager.defaultManager fileExistsAtPath:file([hash stringByAppendingPathComponent:@"app.jsbundle"])], @"No bundle for %@", hash);
    }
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
        method_setImplementation(class_getClassMethod(CodePush.class, @selector(hasScenes)), (IMP)hasScenes);
        [NSURLProtocol registerClass:FakeServer.class];
        methodQueue = dispatch_queue_create("CodePush", DISPATCH_QUEUE_SERIAL);
        progressEvents = [NSMutableArray new];

        RCTSharedApplication().applicationState = [NSProcessInfo.processInfo.environment[@"CODEPUSH_TEST_STATE"] integerValue];
        [CodePush bundleURL];
        startModule();
        showContent();
        tests[name]();
        return failures > 0;
    }
}
