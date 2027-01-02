// An update whose bundle comes as a patch. Part of Tests.m, because it needs the helpers of it.
// BundlePatcherTest.java and CodePushBundlePatchTest.java test the same on Android.
#import "CodePushBundlePatch.h"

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

static CodePushBundlePatch *findPatch(id patches)
{
    return [CodePushBundlePatch patchForUpdate:@{ @"packageHash": @"new", @"bundlePatches": patches }
                                  codePushPath:patchRecordFolder()
                                   bundlePaths:@[file(@"missing"), oldBundle()]];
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

static NSError *applyPatchOf(NSString *old)
{
    NSError *error = nil;
    CodePushBundlePatch *patch = findPatch(@[patchEntry(@1, old, @"http://localhost/p")]);
    CHECK(patch, @"No patch found");
    BOOL isApplied = [patch applyInFolder:patchContentFolder() workingFolder:patchWorkingFolder() expectedBundleFileName:@"main.jsbundle" error:&error];
    CHECK(isApplied == (error == nil), @"The result and the error do not fit: %@", error);
    return error;
}

static NSString *patchedBundle(void)
{
    return [NSString stringWithContentsOfFile:file([@"working/content" stringByAppendingPathComponent:Bundle]) encoding:NSUTF8StringEncoding error:nil];
}

static void checkPatchRefused(NSString *name, NSString *old, NSData *patch, NSString *newBundle, NSDictionary *changes)
{
    unzipPatch(old, patch, newBundle, changes);
    NSError *error = applyPatchOf(old);
    CHECK(error, @"%@: accepted", name);
    CHECK(![CodePushErrorUtils isCodePushError:error], @"%@: counts as a failed update", name);
    CHECK(!patchedBundle(), @"%@: there is a bundle", name);
}

#pragma mark - Tests

TEST(withoutPatchesNoBundleIsRead)
{
    NSDictionary *before = disk();
    CHECK(![CodePushBundlePatch patchForUpdate:@{ @"packageHash": @"new" } codePushPath:@"/missing" bundlePaths:nil], @"Found a patch");
    for (id wrong in @[@"text", @1, NSNull.null, @{}, @[], @[@"text", NSNull.null, @{}, @{ @"version": @1 }]]) {
        CHECK(!findPatch(wrong), @"Found a patch in %@", wrong);
    }
    CHECK([disk() isEqual:before], @"Something was written");
}

TEST(patchForABundleOfThisPhoneIsFound)
{
    writeFile(@"old.jsbundle", @"old");
    NSString *url = @"http://localhost/right";
    CHECK([findPatch(@[patchEntry(@1, @"old", url)]).url.absoluteString isEqualToString:url], @"Not found");
    CHECK(!findPatch(@[patchEntry(@1, @"other", url)]), @"Found a patch for another bundle");
    CHECK(!findPatch(@[patchEntry(@2, @"old", url)]), @"Used an unknown version");
    CHECK(!findPatch(@[patchEntry(@"1", @"old", url)]), @"Used a version that is a text");
    NSArray *several = @[patchEntry(@2, @"old", @"http://localhost/a"), patchEntry(@1, @"other", @"http://localhost/b"), patchEntry(@1, @"old", url)];
    CHECK([findPatch(several).url.absoluteString isEqualToString:url], @"Not found between others");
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
        @"another size": step(patchStart(@"ENDSLEY/BSDIFF43", 4), 3, @"x", 0),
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
        checkPatchRefused(name, @"old", gzip(patches[name]), @"old", nil);
    }
    checkPatchRefused(@"not gzip", @"old", utf8(@"text"), @"old", nil);
    // Without a limit this patch has 5 million steps that write nothing, in a few kilobytes.
    NSMutableData *endless = [start mutableCopy];
    [endless increaseLengthBy:24 * 5000000];
    checkPatchRefused(@"empty steps", @"old", gzip(endless), @"old", nil);
    checkPatchRefused(@"another result", @"old", patchThatAppends(3, @"-2"), @"old-3", nil);
}

TEST(wrongPatchManifestIsRefused)
{
    NSArray<NSArray *> *changes = @[@[@"version", @2], @[@"version", NSNull.null], @[@"size", NSNull.null], @[@"size", @4], @[@"size", @-1],
        @[@"size", @1e30], @[@"hash", NSNull.null], @[@"bundle", NSNull.null], @[@"bundle", @"CodePush/App"], @[@"bundle", @"../main.jsbundle"],
        @[@"bundle", @1], @[@"patch", NSNull.null], @[@"patch", @"../../old.jsbundle"], @[@"patch", @"CodePush/missing"]];
    for (NSArray *change in changes) {
        checkPatchRefused([change componentsJoinedByString:@"="], @"old", patchThatAppends(3, @"-2"), @"old-2", @{ change[0]: change[1] });
    }
    for (NSString *content in @[@"{\"version\":1", @"[]", @""]) {
        unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
        writeFile([@"working/content" stringByAppendingPathComponent:PatchManifest], content);
        CHECK(applyPatchOf(@"old"), @"Accepted the manifest %@", content);
    }
}

TEST(updateWithABundleAndAPatchIsRefused)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    writeFile([@"working/content" stringByAppendingPathComponent:Bundle], @"other");
    CHECK(applyPatchOf(@"old"), @"Accepted");
}

TEST(baseThatChangedAfterTheCheckIsRefused)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = findPatch(@[patchEntry(@1, @"old", @"http://localhost/p")]);
    for (NSString *content in @[@"OLD", @"o", @""]) {
        writeFile(@"old.jsbundle", content);
        CHECK(![patch applyInFolder:patchContentFolder() workingFolder:patchWorkingFolder() expectedBundleFileName:@"main.jsbundle" error:nil], @"Accepted %@", content);
    }
    [NSFileManager.defaultManager removeItemAtPath:oldBundle() error:nil];
    CHECK(![patch applyInFolder:patchContentFolder() workingFolder:patchWorkingFolder() expectedBundleFileName:@"main.jsbundle" error:nil], @"Accepted without a base");
}

// The process can end while a patch is applied. The next start must not do the same again.
TEST(patchOfAnUpdateIsTriedOnce)
{
    unzipPatch(@"old", utf8(@"damaged"), @"old-2", nil);
    CHECK(applyPatchOf(@"old"), @"Accepted");
    NSArray *patches = @[patchEntry(@1, @"old", @"http://localhost/p")];
    CHECK(!findPatch(patches), @"Tried again");
    NSDictionary *next = @{ @"packageHash": @"next", @"bundlePatches": patches };
    CHECK([CodePushBundlePatch patchForUpdate:next codePushPath:patchRecordFolder() bundlePaths:@[oldBundle()]], @"Not tried for another update");
}

TEST(withoutARecordNoPatchIsTried)
{
    unzipPatch(@"old", patchThatAppends(3, @"-2"), @"old-2", nil);
    CodePushBundlePatch *patch = findPatch(@[patchEntry(@1, @"old", @"http://localhost/p")]);
    // A folder with content in the place of the record makes the write fail, like a disk without free space.
    writeFile([PatchRecord stringByAppendingPathComponent:@"x"], @"");
    CHECK(![patch applyInFolder:patchContentFolder() workingFolder:patchWorkingFolder() expectedBundleFileName:@"main.jsbundle" error:nil], @"Accepted");
    CHECK(![NSFileManager.defaultManager fileExistsAtPath:file(@"working/patched.bundle")], @"The work began");
}
