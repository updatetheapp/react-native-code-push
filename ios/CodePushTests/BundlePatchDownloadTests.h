// The whole way of a patch through downloadUpdate. Part of Tests.m, because it needs the helpers of it.
// BundlePatchDownloadTest.java tests the same on Android.

#pragma mark - Downloads with a patch

static NSString *const PatchUrl = @"https://updates.test/patch";

static NSArray<NSData *> *patchAnswer;
static NSInteger patchStatus;
static NSArray<NSData *> *fullAnswer;
static NSInteger fullStatus;
static NSMutableArray<NSString *> *requestedPaths;
static NSDictionary *downloadedPackage;

static Files *newFiles;
static NSString *newHash;

// The files of the update, with a patch and its manifest in the place of the bundle.
static NSData *patchZip(Files *content, NSData *patch)
{
    NSString *folder = file(@"zip-content"), *path = file(@"zip-file");
    NSMutableDictionary *files = [content mutableCopy];
    files[Bundle] = nil;
    files[PatchManifest] = json(@{ @"version": @1, @"bundle": Bundle, @"patch": @"CodePush/main.patch",
                                   @"hash": hexHash(content[Bundle]), @"size": @(content[Bundle].length) });
    files[@"CodePush/main.patch"] = @"";
    for (NSString *name in files) {
        writeFile([@"zip-content" stringByAppendingPathComponent:name], files[name]);
    }
    [patch writeToFile:[folder stringByAppendingPathComponent:@"CodePush/main.patch"] atomically:NO];
    [SSZipArchive createZipFileAtPath:path withContentsOfDirectory:folder];
    NSData *result = [NSData dataWithContentsOfFile:path];
    [NSFileManager.defaultManager removeItemAtPath:folder error:nil];
    [NSFileManager.defaultManager removeItemAtPath:path error:nil];
    return result;
}

static NSData *goodPatch(void)
{
    NSData *patch = patchThatAppends(@"installed".length, @"-2");
    [NSFileManager.defaultManager removeItemAtPath:file(@"gzip") error:nil];
    return patch;
}

// One installed update, no record, and a server that has the new update in full and as a good patch.
static void beginWithPatch(BOOL hasKey)
{
    [NSFileManager.defaultManager removeItemAtPath:patchRecordFolder() error:nil];
    [NSUserDefaults.standardUserDefaults removeObjectForKey:@"CODE_PUSH_FAILED_UPDATES"];
    begin(hasKey);
    newFiles = update(@"installed-2");
    newHash = hashOf(newFiles);
    newFiles = hasKey ? sign(newFiles, ourKey()) : newFiles;
    patchAnswer = @[patchZip(newFiles, goodPatch())];
    fullAnswer = @[zip(newFiles)];
    patchStatus = fullStatus = 200;
    requestedPaths = [NSMutableArray new];
    onRequest = ^(NSURLRequest *request) {
        BOOL isPatch = ![request.URL.path isEqualToString:@"/full"];
        serverStatus = isPatch ? patchStatus : fullStatus;
        serverChunks = isPatch ? patchAnswer : fullAnswer;
        @synchronized (FakeServer.class) {
            [requestedPaths addObject:request.URL.path];
        }
    };
}

static NSArray *patchesFor(NSString *base) { return @[patchEntry(@1, base, PatchUrl)]; }

// What JavaScript hands over.
static NSDictionary *updateWithPatches(NSArray *patches)
{
    NSMutableDictionary *result = [package(newHash) mutableCopy];
    result[@"downloadUrl"] = @"https://updates.test/full";
    result[@"bundlePatches"] = patches;
    return result;
}

static void checkIsOnTheModuleQueue(NSString *name)
{
    const char *label = dispatch_queue_get_label(DISPATCH_CURRENT_QUEUE_LABEL);
    CHECK(strcmp(label, dispatch_queue_get_label(methodQueue)) == 0, @"%@ on the queue %s", name, label);
}

static NSError *downloadWithPatches(NSArray *patches, BOOL notifyProgress)
{
    __block BOOL isDone = NO;
    __block NSError *result;
    downloadedPackage = nil;
    requestedPaths = [NSMutableArray new];
    call(^{
        [module downloadUpdate:updateWithPatches(patches) notifyProgress:notifyProgress
                      resolver:^(id package) { checkIsOnTheModuleQueue(@"The answer"); downloadedPackage = package; isDone = YES; }
                      rejecter:^(NSString *code, NSString *message, NSError *error) { result = error; isDone = YES; }];
    });
    waitUntil(^{ return isDone; }, 20);
    CHECK(isDone, @"The download did not end");
    settle();
    return result;
}

static void checkRequests(NSString *name, NSArray *paths)
{
    CHECK([requestedPaths isEqual:paths], @"%@: requested %@", name, requestedPaths);
}

static void checkNoLeftovers(NSString *name)
{
    NSArray *expected = @[installed, newHash, @"codepush.json", PatchRecord];
    for (NSString *path in [NSFileManager.defaultManager contentsOfDirectoryAtPath:patchRecordFolder() error:nil]) {
        CHECK([expected containsObject:path], @"%@: left %@", name, path);
    }
}

static void checkIsWhole(NSString *name, NSString *result)
{
    id answered = downloadedPackage[@"bundlePatchResult"];
    CHECK(answered == result || [answered isEqual:result], @"%@: the result is %@", name, answered);

    NSMutableDictionary *found = [NSMutableDictionary new];
    for (NSString *path in [NSFileManager.defaultManager enumeratorAtPath:file(newHash)]) {
        // Nil for a folder.
        found[path] = [NSString stringWithContentsOfFile:[file(newHash) stringByAppendingPathComponent:path] encoding:NSUTF8StringEncoding error:nil];
    }
    NSData *metadata = utf8(found[@"app.json"] ?: @"{}");
    found[@"app.json"] = nil;
    CHECK([found isEqual:newFiles], @"%@: the files are %@", name, found);

    NSMutableDictionary *expected = [updateWithPatches(nil) mutableCopy];
    expected[@"bundlePath"] = Bundle;
    NSDictionary *saved = [NSJSONSerialization JSONObjectWithData:metadata options:0 error:nil];
    CHECK([saved isEqual:expected], @"%@: saved %@", name, saved);
    expected[@"bundlePatchResult"] = result;
    CHECK([downloadedPackage isEqual:expected], @"%@: answered %@", name, downloadedPackage);
    checkNoLeftovers(name);
}

static NSString *patchRecord(void)
{
    return [NSString stringWithContentsOfFile:file(PatchRecord) encoding:NSUTF8StringEncoding error:nil];
}

static void checkFullUpdateFollows(NSString *name, NSString *result)
{
    NSError *error = downloadWithPatches(patchesFor(@"installed"), NO);
    CHECK(!error, @"%@: %@", name, error);
    checkRequests(name, @[@"/patch", @"/full"]);
    checkIsWhole(name, result);
    CHECK(![CodePush isFailedHash:newHash], @"%@: on the failed list", name);
    NSString *record = [NSString stringWithFormat:@"%@\n%@", newHash, result];
    CHECK([patchRecord() isEqual:record], @"%@: the record is %@", name, patchRecord());

    // For example after the user removed the updates, or when the install did not happen.
    [NSFileManager.defaultManager removeItemAtPath:file(newHash) error:nil];
    error = downloadWithPatches(patchesFor(@"installed"), NO);
    CHECK(!error, @"%@, again: %@", name, error);
    checkRequests(name, @[@"/full"]);
    checkIsWhole(name, result);
}

TEST(patchGivesTheUpdate)
{
    for (NSNumber *hasKey in @[@NO, @YES]) {
        beginWithPatch(hasKey.boolValue);
        NSError *error = downloadWithPatches(patchesFor(@"installed"), NO);
        CHECK(!error, @"%@", error);
        checkRequests(@"patch", @[@"/patch"]);
        checkIsWhole(@"patch", @"applied");
        CHECK(!patchRecord(), @"There is a record");
    }
}

TEST(firstUpdateOfANewInstallComesAsAPatchToo)
{
    beginWithPatch(NO);
    NSString *binary = [NSString stringWithContentsOfURL:[CodePush binaryBundleURL] encoding:NSUTF8StringEncoding error:nil];
    newFiles = update([binary stringByAppendingString:@"-2"]);
    newHash = hashOf(newFiles);
    patchAnswer = @[patchZip(newFiles, patchThatAppends(binary.length, @"-2"))];
    [NSFileManager.defaultManager removeItemAtPath:patchRecordFolder() error:nil];

    NSError *error = downloadWithPatches(patchesFor(binary), NO);

    CHECK(!error, @"%@", error);
    checkRequests(@"first update", @[@"/patch"]);
    checkIsWhole(@"first update", @"applied");
}

// The server has the files that changed since the installed update.
TEST(diffCanHaveAPatchToo)
{
    beginWithPatch(NO);
    newFiles = with(newFiles, @{ @"CodePush/assets/old.png": @"old" });
    newHash = hashOf(newFiles);
    NSMutableDictionary *changed = [newFiles mutableCopy];
    changed[@"CodePush/assets/old.png"] = nil;
    changed[@"hotcodepush.json"] = @"{\"deletedFiles\":[]}";
    patchAnswer = @[patchZip(changed, goodPatch())];

    NSError *error = downloadWithPatches(patchesFor(@"installed"), NO);

    CHECK(!error, @"%@", error);
    checkRequests(@"diff", @[@"/patch"]);
    checkIsWhole(@"diff", @"applied");
}

static void replaceMethod(Class class, SEL selector, id (^blockFor)(IMP original))
{
    Method method = class_getInstanceMethod(class, selector);
    method_setImplementation(method, imp_implementationWithBlock(blockFor(method_getImplementation(method))));
}

static void whenAPatchIsLookedFor(dispatch_block_t block)
{
    SEL selector = @selector(patchInList:updateHash:codePushPath:bundlePaths:);
    replaceMethod(object_getClass(CodePushBundlePatch.class), selector, ^id(IMP original) {
        return ^id(id self, id patches, id hash, id path, id bundles) {
            block();
            return ((id (*)(id, SEL, id, id, id, id))original)(self, selector, patches, hash, path, bundles);
        };
    });
}

// The same as before there were patches: the same files, requests and fields.
TEST(withoutAListNothingIsNew)
{
    beginWithPatch(NO);
    whenAPatchIsLookedFor(^{ CHECK(NO, @"Looked for a patch"); });
    NSError *error = downloadWithPatches(nil, NO);
    CHECK(!error, @"%@", error);
    checkRequests(@"no list", @[@"/full"]);
    checkIsWhole(@"no list", nil);
    CHECK(!patchRecord(), @"There is a record");
}

TEST(patchForAnotherBundleIsNotLoaded)
{
    beginWithPatch(NO);
    NSError *error = downloadWithPatches(patchesFor(@"other"), NO);
    CHECK(!error, @"%@", error);
    checkRequests(@"no match", @[@"/full"]);
    checkIsWhole(@"no match", @"no_match");
    CHECK(!patchRecord(), @"There is a record");
}

// The path of the installed bundle is only needed for a patch, so a damaged file may not stop the full update.
TEST(damagedStatusFileDoesNotStopTheFullUpdate)
{
    beginWithPatch(NO);
    writeFile(@"codepush.json", @"{");
    NSError *error = downloadWithPatches(patchesFor(@"installed"), NO);
    CHECK(!error, @"%@", error);
    checkRequests(@"damaged", @[@"/full"]);
    checkIsWhole(@"damaged", @"no_match");
}

TEST(everyFailureOfAPatchEndsInTheFullUpdate)
{
    replaceMethod(CodePushBundlePatch.class, @selector(failed:), ^id(IMP original) {
        return ^(id self, NSError *error) {
            checkIsOnTheModuleQueue(@"The full update starts");
            ((void (*)(id, SEL, NSError *))original)(self, @selector(failed:), error);
        };
    });
    for (NSNumber *hasKey in @[@NO, @YES]) {
        BOOL isSigned = hasKey.boolValue;
        beginWithPatch(isSigned);
        NSMutableData *damaged = [goodPatch() mutableCopy];
        ((uint8_t *)damaged.mutableBytes)[12] ^= 0x55;
        patchAnswer = @[patchZip(newFiles, damaged)];
        checkFullUpdateFollows(@"damaged", @"patch_refused");

        beginWithPatch(isSigned);
        patchAnswer = @[zip(with(newFiles, @{ @"CodePush/more.txt": @"more" }))];
        checkFullUpdateFollows(@"no manifest", @"patch_refused");

        // The hash check is strict, although CodePushVerifyUpdateHash is off.
        beginWithPatch(isSigned);
        patchAnswer = @[patchZip(with(newFiles, @{ @"CodePush/more.txt": @"more" }), goodPatch())];
        checkFullUpdateFollows(@"other files", @"update_failed");

        beginWithPatch(isSigned);
        patchStatus = 404;
        checkFullUpdateFollows(@"404", @"download_failed");

        NSData *whole = patchAnswer[0];
        NSDictionary *bodies = @{ @"no zip": utf8(@"installed-2"), @"web page": utf8(@"<html>"), @"empty": [NSData data],
                                  @"cut off": [whole subdataWithRange:NSMakeRange(0, 60)] };
        for (NSString *name in bodies) {
            beginWithPatch(isSigned);
            patchAnswer = @[bodies[name]];
            checkFullUpdateFollows(name, @"download_failed");
        }
    }
}

TEST(patchWithoutAValidSignatureEndsInTheFullUpdate)
{
    for (NSNumber *isMissing in @[@YES, @NO]) {
        beginWithPatch(YES);
        Files *unsignedFiles = update(@"installed-2");
        patchAnswer = @[patchZip(isMissing.boolValue ? unsignedFiles : sign(unsignedFiles, newKey()), goodPatch())];
        checkFullUpdateFollows(isMissing.boolValue ? @"no signature" : @"foreign key", @"update_failed");
    }
}

// Starts a download whose patch stops after the first half, ends it, and waits for the update.
static void checkHeldPatch(NSString *name, SEL end, NSTimeInterval waitBefore, NSString *result)
{
    NSArray *patches = @[patchEntry(@1, @"installed", @"https://updates.test/held")];
    __block BOOL isDone = NO;
    call(^{
        [module downloadUpdate:updateWithPatches(patches) notifyProgress:NO
                      resolver:^(id package) { CHECK(!isDone, @"%@: a second answer", name); downloadedPackage = package; isDone = YES; }
                      rejecter:^(NSString *code, NSString *message, NSError *error) { CHECK(NO, @"%@: %@", name, error); }];
    });
    waitUntil(^BOOL { @synchronized (FakeServer.class) { return heldRequests[@"/held"] != nil; } }, 2);
    CHECK([patchRecord() isEqual:newHash], @"%@: the record during the request is %@", name, patchRecord());
    waitUntil(^{ return NO; }, waitBefore);
    [heldRequests[@"/held"] performSelector:end onThread:serverThread ?: NSThread.mainThread withObject:nil waitUntilDone:NO];
    waitUntil(^{ return isDone; }, 5);
    // The connection is closed, so nothing that still comes may end the try again.
    [heldRequests[@"/held"] performSelector:end onThread:serverThread ?: NSThread.mainThread withObject:nil waitUntilDone:NO];
    waitUntil(^{ return NO; }, 0.2);
    checkRequests(name, @[@"/held", @"/full"]);
    checkIsWhole(name, result);
}

static void limitTheTry(NSTimeInterval limit)
{
    SEL selector = @selector(startTryWithMaxSeconds:error:);
    replaceMethod(CodePushBundlePatch.class, selector, ^id(IMP original) {
        return ^BOOL(id self, NSTimeInterval seconds, NSError **error) {
            CHECK(seconds == 120, @"%f seconds", seconds);
            return ((BOOL (*)(id, SEL, NSTimeInterval, NSError **))original)(self, selector, limit, error);
        };
    });
}

static int limitsWithoutData = 0;

static void limitTheTimeWithoutData(NSTimeInterval limit)
{
    SEL selector = @selector(setMaxSecondsWithoutData:);
    replaceMethod(CodePushDownloadHandler.class, selector, ^id(IMP original) {
        return ^(id self, NSTimeInterval seconds) {
            CHECK(seconds == 15, @"%f seconds", seconds);
            limitsWithoutData++;
            ((void (*)(id, SEL, NSTimeInterval))original)(self, selector, limit);
        };
    });
}

TEST(serverThatNeverEndsThePatchCostsOnlyTheLimit)
{
    beginWithPatch(NO);
    limitTheTry(0.3);
    checkHeldPatch(@"slow", @selector(drip), 0.4, @"too_slow");
}

TEST(limitOfTheTryAlsoCountsWithoutData)
{
    beginWithPatch(NO);
    limitTheTry(0.3);
    checkHeldPatch(@"silent", @selector(staySilent), 0, @"too_slow");
}

// Only for the patch. The full update keeps the minute of the system.
TEST(patchWithoutDataEndsEarly)
{
    beginWithPatch(NO);
    limitTheTimeWithoutData(0.3);
    checkHeldPatch(@"silent", @selector(staySilent), 0, @"download_failed");
    CHECK(limitsWithoutData == 1, @"%d limits", limitsWithoutData);
}

// The system keeps the first 512 bytes back, and its own limit starts again with each of them.
TEST(firstBytesThatTheSystemKeepsBackDoNotCountAsData)
{
    beginWithPatch(NO);
    limitTheTimeWithoutData(0.5);
    patchAnswer = @[bytes(10)];
    NSTimer *drips = [NSTimer scheduledTimerWithTimeInterval:0.1 repeats:YES block:^(NSTimer *timer) {
        [heldRequests[@"/held"] performSelector:@selector(dripSlowly) onThread:serverThread withObject:nil waitUntilDone:NO];
    }];
    checkHeldPatch(@"drips", @selector(staySilent), 0, @"download_failed");
    [drips invalidate];
}

static NSArray<NSData *> *split(NSData *whole, int parts)
{
    NSMutableArray *result = [NSMutableArray new];
    NSUInteger size = whole.length / parts;
    for (int i = 0; i < parts; i++) {
        [result addObject:[whole subdataWithRange:NSMakeRange(i * size, i == parts - 1 ? whole.length - i * size : size)]];
    }
    return result;
}

TEST(slowPatchWithDataIsNotEnded)
{
    beginWithPatch(NO);
    limitTheTimeWithoutData(1);
    serverHeaders = @{ @"Content-Type": @"application/zip" };
    patchAnswer = split(patchAnswer[0], 4);
    serverDelay = 0.4;
    CHECK(!downloadWithPatches(patchesFor(@"installed"), NO), @"Refused");
    checkRequests(@"slow", @[@"/patch"]);
    checkIsWhole(@"slow", @"applied");
}

#pragma mark The installed version changes during the try

typedef NS_ENUM(NSInteger, Try) { NoList, PatchBreaks, PatchIsGood };

// The first request stops in the middle, then the change comes. Gives the error of the download.
static NSError *downloadDuring(dispatch_block_t change, Try try, BOOL isDiff)
{
    beginWithPatch(NO);
    heldRequests = nil;
    if (isDiff) {
        newFiles = with(update(@"installed-2"), @{ @"CodePush/assets/old.png": @"old" });
        newHash = hashOf(newFiles);
        fullAnswer = @[zip(@{ Bundle: @"installed-2", @"hotcodepush.json": @"{\"deletedFiles\":[]}" })];
        NSMutableDictionary *changed = [with(newFiles, @{ @"hotcodepush.json": @"{\"deletedFiles\":[]}" }) mutableCopy];
        changed[@"CodePush/assets/old.png"] = nil;
        patchAnswer = @[patchZip(changed, goodPatch())];
    }
    // A real app has its assets next to its bundle.
    [NSFileManager.defaultManager createDirectoryAtPath:[CodePush bundleAssetsPath] withIntermediateDirectories:YES attributes:nil error:nil];
    void (^route)(NSURLRequest *) = onRequest;
    onRequest = ^(NSURLRequest *request) {
        route(request);
        serverChunks = [request.URL.query isEqualToString:@"patch"] ? patchAnswer : fullAnswer;
    };
    NSMutableDictionary *update = [updateWithPatches(@[patchEntry(@1, @"installed", @"https://updates.test/held?patch")]) mutableCopy];
    if (try == NoList) {
        update[@"bundlePatches"] = nil;
        update[@"downloadUrl"] = @"https://updates.test/held";
    }
    __block BOOL isDone = NO;
    __block NSError *result = nil;
    call(^{
        [module downloadUpdate:update notifyProgress:NO
                      resolver:^(id package) { downloadedPackage = package; isDone = YES; }
                      rejecter:^(NSString *code, NSString *message, NSError *error) { result = error; isDone = YES; }];
    });
    waitUntil(^BOOL { @synchronized (FakeServer.class) { return heldRequests[@"/held"] != nil; } }, 5);
    change();
    [heldRequests[@"/held"] performSelector:try == PatchBreaks ? @selector(breakOff) : @selector(finish) onThread:serverThread withObject:nil waitUntilDone:NO];
    waitUntil(^{ return isDone; }, 5);
    CHECK(isDone, @"The download did not end");
    settle();
    return result;
}

static void checkIsAnOrdinaryError(NSString *name, NSError *error)
{
    CHECK(error && ![error.domain isEqualToString:@"CodePushBundlePatch"], @"%@: %@", name, error);
    CHECK(![CodePush isFailedHash:newHash], @"%@: the good update is on the failed list", name);
    CHECK(!exists(newHash), @"%@: the update is there", name);
}

static void checkBaseThatChanges(NSString *name, dispatch_block_t change)
{
    for (NSNumber *try in @[@(NoList), @(PatchBreaks)]) {
        NSString *row = [NSString stringWithFormat:@"%@, try %@", name, try];
        checkIsAnOrdinaryError(row, downloadDuring(change, try.integerValue, YES));
        checkRequests(row, try.integerValue == NoList ? @[@"/held"] : @[@"/held", @"/full"]);

        // All files of the update are there, so the installed one does not matter.
        NSError *error = downloadDuring(change, try.integerValue, NO);
        CHECK(!error && exists(newHash), @"%@, all files: %@", row, error);
    }
}

TEST(anotherUpdateIsInstalledDuringTheTry)
{
    checkBaseThatChanges(@"install", ^{ install(@"other", CodePushInstallModeOnNextRestart); });
}

TEST(rollbackDuringTheTry)
{
    checkBaseThatChanges(@"rollback", ^{ call(^{ [CodePush rollbackPackage]; }); });
}

// The full update would have the changed files for the old version too. The same as on Android.
TEST(patchThatFindsAnotherInstalledVersionEndsTheDownload)
{
    checkIsAnOrdinaryError(@"install", downloadDuring(^{ install(@"other", CodePushInstallModeOnNextRestart); }, PatchIsGood, YES));
    checkRequests(@"install", @[@"/held"]);
    NSString *record = [NSString stringWithContentsOfFile:[patchRecordFolder() stringByAppendingPathComponent:@"bundle-patch-tried"] encoding:NSUTF8StringEncoding error:nil];
    CHECK([record isEqualToString:[newHash stringByAppendingString:@"\nupdate_failed"]], @"%@", record);
}

static void checkNothingIsLeft(NSString *name)
{
    NSArray *left = [NSFileManager.defaultManager contentsOfDirectoryAtPath:patchRecordFolder() error:nil];
    CHECK(left.count == 0, @"%@: left %@", name, left);
}

TEST(clearUpdatesEndsTheWholeDownload)
{
    for (NSNumber *isDiff in @[@YES, @NO]) {
        for (NSNumber *try in @[@(NoList), @(PatchBreaks), @(PatchIsGood)]) {
            NSString *row = [NSString stringWithFormat:@"clear, diff %@, try %@", isDiff, try];
            NSError *error = downloadDuring(^{ call(^{ [CodePush clearUpdates]; }); }, try.integerValue, isDiff.boolValue);
            checkIsAnOrdinaryError(row, error);
            checkRequests(row, @[@"/held"]);
            checkNothingIsLeft(row);
        }
    }
}

TEST(clearUpdatesWhileAPatchIsLookedForEndsTheDownload)
{
    beginWithPatch(NO);
    whenAPatchIsLookedFor(^{ [CodePush clearUpdates]; });
    for (NSString *base in @[@"installed", @"other"]) {
        checkIsAnOrdinaryError(base, downloadWithPatches(patchesFor(base), NO));
        checkRequests(base, @[]);
        checkNothingIsLeft(base);
        beginWithPatch(NO);
    }
}

// The system ends a request without an answer after one minute.
TEST(addressOfAPatchThatDoesNotAnswerCostsOneTry)
{
    beginWithPatch(NO);
    checkHeldPatch(@"no answer", @selector(breakOff), 0, @"download_failed");
}

TEST(afterAProcessThatEndedInTheTryTheFullUpdateIsLoaded)
{
    beginWithPatch(NO);
    writeFile(PatchRecord, newHash);
    NSError *error = downloadWithPatches(patchesFor(@"installed"), NO);
    CHECK(!error, @"%@", error);
    checkRequests(@"interrupted", @[@"/full"]);
    checkIsWhole(@"interrupted", @"interrupted");
}

TEST(whenBothDownloadsFailTheNextOneStillKnowsTheResult)
{
    beginWithPatch(NO);
    patchStatus = fullStatus = 503;
    CHECK(downloadWithPatches(patchesFor(@"installed"), NO), @"Accepted");
    checkRequests(@"both fail", @[@"/patch", @"/full"]);
    CHECK(![CodePush isFailedHash:newHash], @"On the failed list");
    checkNoLeftovers(@"both fail");
    patchStatus = fullStatus = 200;
    CHECK(!downloadWithPatches(patchesFor(@"installed"), NO), @"Refused");
    checkRequests(@"the next one", @[@"/full"]);
    checkIsWhole(@"the next one", @"download_failed");
}

TEST(listOfPatchesIsNotSavedWithARefusedUpdate)
{
    beginWithPatch(NO);
    patchAnswer = fullAnswer = @[zip(@{ @"other.txt": @"other" })];
    CHECK(downloadWithPatches(patchesFor(@"installed"), NO), @"Accepted");
    CHECK([CodePush isFailedHash:newHash], @"Not on the failed list");
    NSString *saved = NSUserDefaults.standardUserDefaults.dictionaryRepresentation.description;
    CHECK([saved containsString:newHash] && ![saved containsString:@"undlePatch"], @"The list was saved");
}

// An app can take the completed event for the end of the download.
TEST(completedEventComesOnlyWhenThePatchWasUsed)
{
    for (NSNumber *isGood in @[@YES, @NO]) {
        beginWithPatch(NO);
        if (!isGood.boolValue) {
            patchAnswer = @[zip(@{ @"other.txt": @"other" })];
        }
        void (^route)(NSURLRequest *) = onRequest;
        onRequest = ^(NSURLRequest *request) {
            route(request);
            serverHeaders = @{ @"Content-Length": [NSString stringWithFormat:@"%lu", (unsigned long)[serverChunks[0] length]] };
        };
        progressEvents = [NSMutableArray new];
        CHECK(!downloadWithPatches(patchesFor(@"installed"), YES), @"Refused");
        NSMutableArray *completed = [NSMutableArray new];
        for (NSDictionary *event in progressEvents) {
            if ([event[@"totalBytes"] isEqual:event[@"receivedBytes"]]) {
                [completed addObject:event[@"totalBytes"]];
            }
        }
        NSArray *expected = @[@([(isGood.boolValue ? patchAnswer : fullAnswer)[0] length])];
        CHECK([completed isEqual:expected], @"good %@: completed %@ and not %@", isGood, completed, expected);
    }
}

// Android does the same.
TEST(progressStartsAgainOnceAfterAFailedPatch)
{
    for (NSNumber *isLarger in @[@YES, @NO]) {
        beginWithPatch(NO);
        Files *other = with(newFiles, @{ @"CodePush/more.txt": isLarger.boolValue ? NSUUID.UUID.UUIDString : @"" });
        patchAnswer = @[patchZip(other, goodPatch())];
        long long patchSize = patchAnswer[0].length, fullSize = fullAnswer[0].length;
        patchAnswer = split(patchAnswer[0], 4);
        fullAnswer = split(fullAnswer[0], 4);
        serverDelay = 0.03;
        void (^route)(NSURLRequest *) = onRequest;
        onRequest = ^(NSURLRequest *request) {
            route(request);
            long long size = [request.URL.path isEqualToString:@"/full"] ? fullSize : patchSize;
            serverHeaders = @{ @"Content-Type": @"application/zip", @"Content-Length": @(size).stringValue };
        };
        progressEvents = [NSMutableArray new];
        CHECK(!downloadWithPatches(patchesFor(@"installed"), YES), @"Refused");
        CHECK([downloadedPackage[@"bundlePatchResult"] isEqual:@"update_failed"], @"%@", downloadedPackage);

        int starts = 1, completed = 0;
        NSDictionary *last = nil;
        for (NSDictionary *event in progressEvents) {
            BOOL isBack = [event[@"receivedBytes"] longLongValue] < [last[@"receivedBytes"] longLongValue];
            BOOL isNewTotal = last && ![event[@"totalBytes"] isEqual:last[@"totalBytes"]];
            CHECK(!isBack || isNewTotal, @"%@", progressEvents);
            starts += isNewTotal;
            completed += [event[@"receivedBytes"] isEqual:event[@"totalBytes"]];
            last = event;
        }
        CHECK(starts == 2 && completed == 1, @"%d starts, %d completed: %@", starts, completed, progressEvents);
        CHECK([last[@"receivedBytes"] longLongValue] == fullSize && [last[@"totalBytes"] longLongValue] == fullSize, @"%@", last);
    }
}

// The module is used only from its queue.
TEST(downloadStartsOnTheQueueOfTheModuleAfterTheLook)
{
    beginWithPatch(NO);
    __block int starts = 0;
    SEL selector = @selector(download:);
    replaceMethod(CodePushDownloadHandler.class, selector, ^id(IMP original) {
        return ^(id self, NSString *url) {
            starts++;
            checkIsOnTheModuleQueue(url);
            ((void (*)(id, SEL, NSString *))original)(self, selector, url);
        };
    });
    for (NSString *base in @[@"installed", @"other"]) {
        CHECK(!downloadWithPatches(patchesFor(base), NO), @"Refused");
    }
    CHECK(starts == 2, @"%d downloads", starts);
}

// Whole bundles are read and written, and other calls of JavaScript must not wait for it.
TEST(queueOfTheModuleStaysFreeDuringThePatch)
{
    beginWithPatch(NO);
    __block int looks = 0;
    dispatch_block_t checkQueue = ^{
        looks++;
        dispatch_semaphore_t ran = dispatch_semaphore_create(0);
        dispatch_async(methodQueue, ^{ dispatch_semaphore_signal(ran); });
        CHECK(dispatch_semaphore_wait(ran, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0, @"The queue is blocked at look %d", looks);
    };
    whenAPatchIsLookedFor(checkQueue);
    SEL selector = @selector(applyInFolder:workingFolder:expectedBundleFileName:error:);
    replaceMethod(CodePushBundlePatch.class, selector, ^id(IMP original) {
        return ^BOOL(id self, id folder, id working, id name, NSError **error) {
            checkQueue();
            return ((BOOL (*)(id, SEL, id, id, id, NSError **))original)(self, selector, folder, working, name, error);
        };
    });
    CHECK(!downloadWithPatches(patchesFor(@"installed"), NO), @"Refused");
    checkIsWhole(@"queue", @"applied");
    CHECK(looks == 2, @"%d looks", looks);
}

TEST(javaScriptLearnsTheVersionOfThePatches)
{
    NSDictionary *constants = [module performSelector:@selector(constantsToExport)];
    CHECK([constants[@"codePushBundlePatchVersion"] isEqual:@1], @"%@", constants);
}
