// The whole way of a patch through downloadUpdate. Part of Tests.m, because it needs the helpers of it.
// BundlePatchDownloadTest.java tests the same on Android.

#pragma mark - Downloads with a patch

static NSString *const PatchUrl = @"https://updates.test/patch";

static NSArray<NSData *> *patchAnswer;
static NSInteger patchStatus;
static NSTimeInterval patchDelay;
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
    patchDelay = 0;
    requestedPaths = [NSMutableArray new];
    onRequest = ^(NSURLRequest *request) {
        BOOL isPatch = ![request.URL.path isEqualToString:@"/full"];
        serverStatus = isPatch ? patchStatus : fullStatus;
        serverChunks = isPatch ? patchAnswer : fullAnswer;
        serverDelay = isPatch ? patchDelay : 0;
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

static NSError *downloadWithPatches(NSArray *patches, BOOL notifyProgress)
{
    __block BOOL isDone = NO;
    __block NSError *result;
    downloadedPackage = nil;
    requestedPaths = [NSMutableArray new];
    call(^{
        [module downloadUpdate:updateWithPatches(patches) notifyProgress:notifyProgress
                      resolver:^(id package) { downloadedPackage = package; isDone = YES; }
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

TEST(serverThatNeverEndsThePatchCostsOnlyTheLimit)
{
    beginWithPatch(NO);
    SEL selector = @selector(startTryWithMaxSeconds:error:);
    replaceMethod(CodePushBundlePatch.class, selector, ^id(IMP original) {
        return ^BOOL(id self, NSTimeInterval seconds, NSError **error) {
            CHECK(seconds == CodePushBundlePatchMaxTrySeconds, @"%f seconds", seconds);
            return ((BOOL (*)(id, SEL, NSTimeInterval, NSError **))original)(self, selector, 0.3, error);
        };
    });
    // The fake server sends them all before it takes the next request. A download that goes on would fail again for each.
    NSMutableArray *drops = [NSMutableArray new];
    for (NSUInteger i = 0, size = [patchAnswer[0] length] / 12; i < [patchAnswer[0] length]; i += size) {
        [drops addObject:[patchAnswer[0] subdataWithRange:NSMakeRange(i, MIN(size, [patchAnswer[0] length] - i))]];
    }
    patchAnswer = drops;
    patchDelay = 0.1;
    checkFullUpdateFollows(@"slow", @"too_slow");
}

// The system ends a request without an answer after one minute.
TEST(addressOfAPatchThatDoesNotAnswerCostsOneTry)
{
    beginWithPatch(NO);
    __block BOOL isDone = NO;
    call(^{
        [module downloadUpdate:updateWithPatches(@[patchEntry(@1, @"installed", @"https://updates.test/held")]) notifyProgress:NO
                      resolver:^(id package) { downloadedPackage = package; isDone = YES; } rejecter:ignoreError];
    });
    waitUntil(^BOOL { @synchronized (FakeServer.class) { return heldRequests[@"/held"] != nil; } }, 2);
    CHECK([patchRecord() isEqual:newHash], @"The record during the request is %@", patchRecord());
    [heldRequests[@"/held"] performSelector:@selector(breakOff) onThread:serverThread ?: NSThread.mainThread withObject:nil waitUntilDone:NO];
    waitUntil(^{ return isDone; }, 5);
    checkRequests(@"no answer", @[@"/held", @"/full"]);
    checkIsWhole(@"no answer", @"download_failed");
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
