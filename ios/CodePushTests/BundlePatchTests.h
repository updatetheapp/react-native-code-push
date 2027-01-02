// An update whose bundle comes as a patch. Part of Tests.m, because it needs the helpers of it.
// BundlePatcherTest.java and CodePushBundlePatchTest.java test the same on Android.
#import "CodePushBundlePatch.h"
#import <sys/stat.h>

#pragma mark - Patches

static NSData *patchStart(NSString *magic, int64_t newSize)
{
    NSMutableData *data = [utf8(magic) mutableCopy];
    uint64_t bits = newSize < 0 ? (uint64_t)-newSize | 1ULL << 63 : newSize;
    [data appendBytes:&bits length:8];
    return data;
}

// Adds zero to the old bytes, so it takes them as they are.
static NSData *step(NSData *patch, int64_t addLength, NSString *copied, int64_t move)
{
    NSMutableData *data = [patch mutableCopy];
    for (NSNumber *number in @[@(addLength), @(copied.length), @(move)]) {
        int64_t value = number.longLongValue;
        uint64_t bits = value < 0 ? (uint64_t)-value | 1ULL << 63 : value;
        [data appendBytes:&bits length:8];
    }
    [data increaseLengthBy:MAX(0, MIN(addLength, 1 << 20))];
    [data appendData:utf8(copied)];
    return data;
}

static NSData *gzip(NSData *data)
{
    writeFile(@"gzip", @"");
    NSString *path = file(@"gzip");
    gzFile out = gzopen(path.fileSystemRepresentation, "wb");
    gzwrite(out, data.bytes, (unsigned)data.length);
    gzclose(out);
    return [NSData dataWithContentsOfFile:path];
}

static NSData *patchThatAppends(NSUInteger oldSize, NSString *text)
{
    return gzip(step(patchStart(@"ENDSLEY/BSDIFF43", oldSize + text.length), oldSize, text, 0));
}

static NSString *const PatchManifest = @"codepush-bundle-patch.json";
static NSString *const PatchRecord = @"bundle-patch-tried";

static NSString *patchRecordFolder(void) { return file(PatchRecord).stringByDeletingLastPathComponent; }
static NSString *oldBundle(void) { return file(@"old.jsbundle"); }
static NSString *patchWorkingFolder(void) { return file(@"working"); }
static NSString *patchContentFolder(void) { return file(@"working/content"); }

static NSDictionary *patchEntry(id version, NSString *base, NSString *url)
{
    return @{ @"version": version, @"baseHash": hexHash(base), @"url": url };
}

static CodePushBundlePatch *findPatchOf(NSString *updateHash, id patches)
{
    return [CodePushBundlePatch patchInList:patches updateHash:updateHash codePushPath:patchRecordFolder()
                                bundlePaths:@[file(@"missing"), oldBundle(), file(@"app.jsbundle")]];
}

static CodePushBundlePatch *findPatch(id patches) { return findPatchOf(@"new", patches); }

static void checkNothingToTry(NSString *name, CodePushBundlePatch *patch, NSString *result)
{
    CHECK(patch && !patch.url, @"%@: a patch to try: %@", name, patch.url);
    CHECK([patch.result isEqualToString:result], @"%@: the result is %@", name, patch.result);
}

static CodePushBundlePatch *startPatchOf(NSString *old)
{
    CodePushBundlePatch *patch = findPatch(@[patchEntry(@1, old, @"http://localhost/p")]);
    CHECK(patch.url, @"No patch found");
    NSError *error = nil;
    CHECK([patch startTryWithMaxSeconds:60 error:&error], @"Not started: %@", error);
    return patch;
}

static NSError *applyPatch(CodePushBundlePatch *patch)
{
    NSError *error = nil;
    BOOL isApplied = [patch applyInFolder:patchContentFolder() workingFolder:patchWorkingFolder() expectedBundleFileName:@"main.jsbundle" error:&error];
    CHECK(isApplied == (error == nil), @"The result and the error do not fit: %@", error);
    return error;
}

static NSString *resultOfFailedApply(CodePushBundlePatch *patch)
{
    NSError *error = applyPatch(patch);
    CHECK(error, @"Accepted");
    CHECK(![CodePushErrorUtils isCodePushError:error], @"Counts as a failed update");
    [patch failed:error];
    return patch.result;
}

// What the zip of the server has in it. Every call starts without a record of an earlier try.
static void unzipPatch(NSString *old, NSData *patch, NSString *newBundle, NSDictionary *changes)
{
    for (NSString *path in @[patchWorkingFolder(), file(PatchRecord)]) {
        [NSFileManager.defaultManager removeItemAtPath:path error:nil];
    }
    writeFile(@"old.jsbundle", old);
    NSMutableDictionary *manifest = [@{ @"version": @1, @"bundle": Bundle, @"patch": @"CodePush/main.jsbundle.patch",
                                        @"hash": hexHash(newBundle), @"size": @(newBundle.length) } mutableCopy];
    [manifest addEntriesFromDictionary:changes];
    writeFile([@"working/content" stringByAppendingPathComponent:PatchManifest], json(manifest));
    writeFile(@"working/content/CodePush/main.jsbundle.patch", @"");
    [patch writeToFile:file(@"working/content/CodePush/main.jsbundle.patch") atomically:NO];
}

static NSError *applyPatchOf(NSString *old) { return applyPatch(startPatchOf(old)); }

static NSString *patchedBundle(void)
{
    return [NSString stringWithContentsOfFile:file([@"working/content" stringByAppendingPathComponent:Bundle]) encoding:NSUTF8StringEncoding error:nil];
}

static void checkPatchResult(NSString *name, NSString *result, NSData *patch, NSString *newBundle, NSDictionary *changes)
{
    unzipPatch(@"old", patch, newBundle, changes);
    NSString *actual = resultOfFailedApply(startPatchOf(@"old"));
    CHECK([actual isEqualToString:result], @"%@: the result is %@", name, actual);
    CHECK(!patchedBundle(), @"%@: there is a bundle", name);
}

static void checkPatchRefused(NSString *name, NSData *patch) { checkPatchResult(name, @"patch_refused", patch, @"old", nil); }

// The deflate data of a gzip file.
static NSData *withoutGzipHeader(NSData *gzipped) { return [gzipped subdataWithRange:NSMakeRange(10, gzipped.length - 10)]; }

static NSData *joined(NSArray<NSData *> *parts)
{
    NSMutableData *data = [NSMutableData new];
    for (NSData *part in parts) [data appendData:part];
    return data;
}

#pragma mark - Tests

TEST(withoutPatchesNoBundleIsRead)
{
    NSDictionary *before = disk();
    for (id wrong in @[@"text", @1, NSNull.null, @{}, @[]]) {
        CHECK(!findPatch(wrong), @"Found a patch in %@", wrong);
    }
    CHECK(!findPatch(nil), @"Found a patch in nothing");
    CHECK([disk() isEqual:before], @"Something was written");
}

TEST(patchForABundleOfThisPhoneIsFound)
{
    writeFile(@"old.jsbundle", @"old");
    writeFile(@"app.jsbundle", @"app");
    NSString *url = @"http://localhost/right";
    CHECK([findPatch(@[patchEntry(@1, @"old", url)]).url.absoluteString isEqualToString:url], @"Not found");
    CHECK([findPatch(@[patchEntry(@1, @"app", url)]).url.absoluteString isEqualToString:url], @"Not found for the bundle in the app");
    checkNothingToTry(@"another bundle", findPatch(@[patchEntry(@1, @"other", url)]), @"no_match");
    NSArray *several = @[patchEntry(@2, @"old", @"http://localhost/a"), patchEntry(@1, @"other", @"http://localhost/b"), patchEntry(@1, @"old", url)];
    CHECK([findPatch(several).url.absoluteString isEqualToString:url], @"Not found between others");
}

TEST(unknownVersionOrIncompletePatchEntryIsSkipped)
{
    writeFile(@"old.jsbundle", @"old");
    NSString *url = @"http://localhost/right";
    for (id version in @[@0, @2, @1.5, @"1", @YES, NSNull.null]) {
        checkNothingToTry([NSString stringWithFormat:@"version %@", version], findPatch(@[patchEntry(version, @"old", url)]), @"no_match");
    }
    // The bridge of React Native has only this type of number.
    CHECK(findPatch(@[patchEntry(@1.0, @"old", url)]).url, @"Not found with a double");
    NSArray *several = @[@"text", NSNull.null, @{}, @{ @"version": @1 }, @{ @"version": @1, @"baseHash": hexHash(@"old") },
        @{ @"version": @1, @"baseHash": hexHash(@"old"), @"url": @1 }, patchEntry(@1, @"old", @""), patchEntry(@1, @"old", url)];
    CHECK([findPatch(several).url.absoluteString isEqualToString:url], @"Not found between incomplete ones");
}

TEST(bundleThatCannotBeReadMeansTheFullUpdate)
{
    writeFile(@"old.jsbundle", @"old");
    CHECK(chmod(oldBundle().fileSystemRepresentation, 0) == 0, @"chmod failed");
    checkNothingToTry(@"no permission", findPatch(@[patchEntry(@1, @"old", @"http://localhost/p")]), @"failed");
}

TEST(patchOfHdiffzGivesTheNewBundle)
{
    // The same patch as in BundlePatcherTest.java.
    NSData *patch = [[NSData alloc] initWithBase64EncodedString:@"H4sIAAAAAAACE3P1cwn2cY3Udwp28XRzMzHez8aAFbxngdDrGFHF50LUNzCMgiEEdkNjkRXKZxoNkqEOlPJSy5V6ofEqBBXkZRjNnYMOJKakpKZoaCpUKxSllpQW5SkYbmIcDZXhAQAmXhbETwcAAA==" options:0];
    NSMutableString *old = [NSMutableString new];
    for (int i = 0; i < 40; i++) {
        [old appendFormat:@"function screen%d() { return title(%d); }\n", i, i * 7];
    }
    unzipPatch(old, patch, @"", @{ @"size": @1727, @"hash": @"fe2d95d1345da01ea6c3ee458ab7485edf48be2fa6a3e93641f4874dbbce7f90" });
    NSError *error = applyPatchOf(old);
    CHECK(!error, @"%@", error);
    CHECK([patchedBundle() containsString:@"title(\"new\")"], @"Another bundle: %@", patchedBundle());
    NSArray *names = [[NSFileManager.defaultManager subpathsAtPath:patchContentFolder()] sortedArrayUsingSelector:@selector(compare:)];
    NSArray *expectedNames = @[@"CodePush", Bundle];
    CHECK([names isEqual:expectedNames], @"More than the bundle: %@", names);

    // Each cut and each changed byte ends with an error or with the right bundle.
    for (NSUInteger i = 0; i < patch.length; i++) {
        NSMutableData *changed = [patch mutableCopy];
        ((unsigned char *)changed.mutableBytes)[i] ^= 0x55;
        for (NSData *data in @[changed, [patch subdataWithRange:NSMakeRange(0, i)]]) {
            unzipPatch(old, data, @"", @{ @"size": @1727, @"hash": @"fe2d95d1345da01ea6c3ee458ab7485edf48be2fa6a3e93641f4874dbbce7f90" });
            CHECK(applyPatchOf(old) || patchedBundle().length == 1727, @"Byte %lu", (unsigned long)i);
        }
    }
}

TEST(oldBytesAreReadAcrossTheBuffers)
{
    NSMutableString *old = [NSMutableString new];
    for (int i = 0; old.length < 300000; i++) {
        [old appendFormat:@"%d,", i];
    }
    NSData *patch = step(patchStart(@"ENDSLEY/BSDIFF43", 270003), 0, @"", 50000);
    patch = step(step(patch, 200000, @"abc", -250000), 70000, @"", 0);
    NSString *expected = [NSString stringWithFormat:@"%@abc%@", [old substringWithRange:NSMakeRange(50000, 200000)], [old substringToIndex:70000]];
    unzipPatch(old, gzip(patch), expected, nil);
    NSError *error = applyPatchOf(old);
    CHECK(!error, @"%@", error);
    CHECK([patchedBundle() isEqualToString:expected], @"Another bundle");
}

TEST(damagedPatchIsRefused)
{
    NSData *start = patchStart(@"ENDSLEY/BSDIFF43", 3);
    NSDictionary<NSString *, NSData *> *patches = @{
        @"another format": step(patchStart(@"ENDSLEY/BSDIFF44", 3), 3, @"", 0),
        @"another size": step(patchStart(@"ENDSLEY/BSDIFF43", 4), 3, @"", 0),
        @"longer than the new file": step(start, 4, @"", 0),
        @"copies more than the new file": step(start, 1, @"xyz", 0),
        @"negative length": step(start, -1, @"old", 0),
        @"behind the old file": step(step(start, 0, @"", 1), 3, @"", 0),
        @"before the old file": step(step(start, 0, @"", -1), 3, @"", 0),
        @"far behind the old file": step(step(start, 0, @"", INT64_MAX), 3, @"", 0),
        @"without its end": step(start, 1, @"", 0),
        @"only the start": start,
        @"nothing": [NSData data],
    };
    for (NSString *name in patches) {
        checkPatchRefused(name, gzip(patches[name]));
    }
    checkPatchRefused(@"not gzip", utf8(@"text"));
    // With the hash of the longer file that it would give.
    checkPatchResult(@"negative length, then more", @"patch_refused", gzip(step(step(start, -1, @"old", 1), 0, @"x", 0)), @"oldx", @{ @"size": @3 });
    unzipPatch(@"longer", gzip(step(start, 6, @"", 0)), @"longer", @{ @"size": @3 });
    CHECK([resultOfFailedApply(startPatchOf(@"longer")) isEqualToString:@"patch_refused"], @"Took more than the size");
    checkPatchResult(@"another result", @"hash_wrong", patchThatAppends(3, @"-2"), @"old-3", nil);
}

// The patch itself is right in each of these.
TEST(patchWithAnotherGzipFormIsRefused)
{
    NSData *plain = step(patchStart(@"ENDSLEY/BSDIFF43", 5), 3, @"-2", 0);
    NSData *right = gzip(plain);
    unzipPatch(@"old", right, @"old-2", nil);
    CHECK(!applyPatchOf(@"old"), @"The right one is refused");

    NSMutableData *withName = [[right subdataWithRange:NSMakeRange(0, 10)] mutableCopy];
    ((unsigned char *)withName.mutableBytes)[3] = 8;
    NSMutableData *withFlag = [right mutableCopy];
    ((unsigned char *)withFlag.mutableBytes)[3] = 1;
    NSUInteger half = plain.length / 2;
    NSDictionary<NSString *, NSData *> *patches = @{
        @"without gzip": plain,
        @"with a name": joined(@[withName, [NSData dataWithBytes:"name" length:5], withoutGzipHeader(right)]),
        @"with a flag that adds nothing": withFlag,
        @"two members": joined(@[gzip([plain subdataWithRange:NSMakeRange(0, half)]), gzip([plain subdataWithRange:NSMakeRange(half, plain.length - half)])]),
        @"an empty member before": joined(@[gzip([NSData data]), right]),
        @"an empty member after": joined(@[right, gzip([NSData data])]),
        @"text after": joined(@[right, utf8(@"x")]),
        @"more in the patch": gzip(joined(@[plain, utf8(@"x")])),
        @"half a trailer": [right subdataWithRange:NSMakeRange(0, right.length - 4)],
        @"only the header": [right subdataWithRange:NSMakeRange(0, 10)],
    };
    for (NSString *name in patches) {
        checkPatchResult(name, @"patch_refused", patches[name], @"old-2", nil);
    }
}

TEST(patchWithTooManyStepsIsRefused)
{
    // The steps before the last one write nothing.
    for (NSNumber *steps in @[@200000, @200001]) {
        NSMutableData *patch = [patchStart(@"ENDSLEY/BSDIFF43", 3) mutableCopy];
        [patch increaseLengthBy:24 * (steps.intValue - 1)];
        unzipPatch(@"old", gzip(step(patch, 3, @"", 0)), @"old", nil);
        NSError *error = applyPatchOf(@"old");
        CHECK((error == nil) == (steps.intValue == 200000), @"%@ steps: %@", steps, error);
    }
}

TEST(wrongPatchManifestIsRefused)
{
    NSArray<NSArray *> *changes = @[@[@"version", @2], @[@"version", NSNull.null], @[@"version", @"1"], @[@"version", @1.5], @[@"version", @YES],
        @[@"size", NSNull.null], @[@"size", @4], @[@"size", @"5"], @[@"size", @5.5], @[@"size", @-5], @[@"size", @1e30],
        @[@"bundle", NSNull.null], @[@"bundle", @"CodePush/App"], @[@"bundle", @"../main.jsbundle"], @[@"bundle", @1],
        @[@"patch", NSNull.null], @[@"patch", @"../../old.jsbundle"], @[@"patch", @"CodePush/missing"], @[@"patch", @"CodePush"]];
    for (NSArray *change in changes) {
        checkPatchResult([change componentsJoinedByString:@"="], @"patch_refused", patchThatAppends(3, @"-2"), @"old-2", @{ change[0]: change[1] });
    }
    for (id hash in @[NSNull.null, @"", @1]) {
        checkPatchResult(@"hash", @"hash_wrong", patchThatAppends(3, @"-2"), @"old-2", @{ @"hash": hash });
    }
    for (NSString *content in @[@"{\"version\":1", @"[]", @""]) {
        unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
        writeFile([@"working/content" stringByAppendingPathComponent:PatchManifest], content);
        NSString *result = resultOfFailedApply(startPatchOf(@"old"));
        CHECK([result isEqualToString:@"patch_refused"], @"The manifest %@ gives %@", content, result);
    }
}

// Each of these has all the right fields.
TEST(patchManifestWithMoreThanAFewLevelsIsRefused)
{
    for (NSNumber *levels in @[@20, @400, @30000]) {
        id lists = @[];
        NSString *open = [@"" stringByPaddingToLength:levels.intValue withString:@"[" startingAtIndex:0];
        NSString *close = [@"" stringByPaddingToLength:levels.intValue withString:@"]" startingAtIndex:0];
        unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", @{ @"more": lists });
        NSString *path = [@"working/content" stringByAppendingPathComponent:PatchManifest];
        NSString *content = [NSString stringWithContentsOfFile:file(path) encoding:NSUTF8StringEncoding error:nil];
        NSString *nested = [content stringByReplacingOccurrencesOfString:@"[]" withString:[open stringByAppendingString:close]];
        CHECK(nested.length > content.length, @"Nothing was nested in %@", content);
        writeFile(path, nested);
        NSString *result = resultOfFailedApply(startPatchOf(@"old"));
        CHECK([result isEqualToString:@"patch_refused"], @"%@ levels: %@", levels, result);
    }
}

TEST(updateWithABundleAndAPatchIsRefused)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    writeFile([@"working/content" stringByAppendingPathComponent:Bundle], @"other");
    NSString *result = resultOfFailedApply(startPatchOf(@"old"));
    CHECK([result isEqualToString:@"patch_refused"], @"The result is %@", result);
    CHECK([patchedBundle() isEqualToString:@"other"], @"The bundle is %@", patchedBundle());
}

TEST(baseThatChangedAfterTheCheckIsRefused)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = startPatchOf(@"old");
    NSDictionary *results = @{ @"OLD": @"hash_wrong", @"o": @"patch_refused", @"": @"patch_refused" };
    for (NSString *content in results) {
        writeFile(@"old.jsbundle", content);
        NSString *result = resultOfFailedApply(patch);
        CHECK([result isEqualToString:results[content]], @"%@: the result is %@", content, result);
    }
    [NSFileManager.defaultManager removeItemAtPath:oldBundle() error:nil];
    NSString *result = resultOfFailedApply(patch);
    CHECK([result isEqualToString:@"failed"], @"Without a base the result is %@", result);
}

// The process can end at any moment from the request on.
TEST(tryOfAPatchIsRecordedWhenItStarts)
{
    writeFile(@"old.jsbundle", @"old");
    NSArray *patches = @[patchEntry(@1, @"old", @"http://localhost/p")];
    CodePushBundlePatch *patch = findPatch(patches);
    CHECK(findPatch(patches).url, @"Recorded before the start");
    CHECK([patch startTryWithMaxSeconds:60 error:nil], @"Not started");
    checkNothingToTry(@"the next start", findPatch(patches), @"interrupted");
    CHECK(findPatchOf(@"next", patches).url, @"Not tried for another update");
}

TEST(afterAFailedPatchTheNextDownloadKnowsTheResult)
{
    unzipPatch(@"old", utf8(@"damaged"), @"old-2", nil);
    CHECK([resultOfFailedApply(startPatchOf(@"old")) isEqualToString:@"patch_refused"], @"Another result");
    NSArray *patches = @[patchEntry(@1, @"old", @"http://localhost/p")];
    checkNothingToTry(@"the next download", findPatch(patches), @"patch_refused");
    CHECK(findPatchOf(@"next", patches).url, @"Not tried for another update");
}

TEST(afterASuccessfulPatchNoRecordStays)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = startPatchOf(@"old");
    CHECK(!applyPatch(patch), @"Refused");
    [patch succeeded];
    CHECK([patch.result isEqualToString:@"applied"], @"The result is %@", patch.result);
    CHECK(![NSFileManager.defaultManager fileExistsAtPath:file(PatchRecord)], @"There is a record");
}

// Two downloads can run at the same time. Without its record a broken patch would be tried again.
TEST(successfulPatchKeepsTheRecordOfAnotherUpdate)
{
    writeFile(@"old.jsbundle", @"old");
    NSArray *patches = @[patchEntry(@1, @"old", @"http://localhost/p")];
    CodePushBundlePatch *patch = startPatchOf(@"old");
    CHECK([findPatchOf(@"next", patches) startTryWithMaxSeconds:60 error:nil], @"Not started");
    [patch succeeded];
    CHECK([patch.result isEqualToString:@"applied"], @"The result is %@", patch.result);
    checkNothingToTry(@"the other update", findPatchOf(@"next", patches), @"interrupted");
}

TEST(resultOfAPatchSaysWhereAnErrorCameFrom)
{
    NSError *problem = [NSError errorWithDomain:NSURLErrorDomain code:1 userInfo:nil];
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = findPatch(@[patchEntry(@1, @"old", @"http://localhost/p")]);
    [patch failed:problem];
    CHECK([patch.result isEqualToString:@"failed"], @"Before the request: %@", patch.result);

    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    patch = startPatchOf(@"old");
    [patch failed:problem];
    CHECK([patch.result isEqualToString:@"download_failed"], @"During the download: %@", patch.result);

    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    patch = startPatchOf(@"old");
    CHECK(!applyPatch(patch), @"Refused");
    [patch failed:problem];
    CHECK([patch.result isEqualToString:@"update_failed"], @"In the checks of the update: %@", patch.result);
}

TEST(tryOfAPatchEndsWithItsTime)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = startPatchOf(@"old");
    NSError *error = nil;
    CHECK([patch checkTime:&error] && !error, @"Too slow at once: %@", error);
    CHECK([patch startTryWithMaxSeconds:0 error:nil], @"Not started");
    CHECK(![patch checkTime:&error] && error, @"The time did not end");
    [patch failed:error];
    CHECK([patch.result isEqualToString:@"too_slow"], @"In the download: %@", patch.result);
    CHECK([patch startTryWithMaxSeconds:0 error:nil], @"Not started");
    CHECK([resultOfFailedApply(patch) isEqualToString:@"too_slow"], @"In the work: %@", patch.result);
}

TEST(withoutARecordNoPatchIsTried)
{
    writeFile(@"old.jsbundle", @"old");
    NSArray *patches = @[patchEntry(@1, @"old", @"http://localhost/p")];
    CodePushBundlePatch *patch = findPatch(patches);
    // A folder with content in the place of the record makes the write fail, like a disk without free space.
    writeFile([PatchRecord stringByAppendingPathComponent:@"x"], @"");
    NSError *error = nil;
    CHECK(![patch startTryWithMaxSeconds:60 error:&error] && error, @"Started");
    [patch failed:error];
    CHECK([patch.result isEqualToString:@"failed"], @"The result is %@", patch.result);
    checkNothingToTry(@"a record that cannot be read", findPatch(patches), @"failed");
}
