#import "CodePushBundlePatch.h"
#import "CodePush.h"
#import <CommonCrypto/CommonDigest.h>
#import <zlib.h>

// The format and the limits are described in BundlePatcher.java, which does the same on Android.
static const int64_t MaxSize = 256LL * 1024 * 1024;
static const int MaxSteps = 4 * 1024 * 1024;
enum { BufferSize = 64 * 1024 };

// Another version can mean anything, so it is never used.
static const NSInteger Version = 1;
static const NSUInteger MaxPatches = 32;
static const unsigned long long MaxManifestSize = 64 * 1024;

static NSString * const ManifestFileName = @"codepush-bundle-patch.json";
// Next to the folders of the updates, so no update may have this name as its hash.
static NSString * const TriedFileName = @"bundle-patch-tried";

static NSString *toHex(CC_SHA256_CTX *sha)
{
    unsigned char hash[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256_Final(hash, sha);
    NSMutableString *hex = [NSMutableString string];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        [hex appendFormat:@"%02x", hash[i]];
    }
    return hex;
}

#pragma mark - The patch format

typedef struct {
    FILE *oldFile, *newFile;
    gzFile patch;
    int64_t oldSize;
    CC_SHA256_CTX sha;
    // A part of the old file. Most steps are short and close to the one before.
    int64_t oldPartStart, oldPartLength;
    unsigned char oldPart[BufferSize];
    unsigned char buffer[BufferSize];
} Patcher;

static BOOL readNumber(gzFile patch, int64_t *number)
{
    unsigned char bytes[8];
    if (gzread(patch, bytes, 8) != 8) {
        return NO;
    }
    uint64_t value = 0;
    for (int i = 7; i >= 0; i--) {
        value = value << 8 | bytes[i];
    }
    int64_t size = (int64_t)(value & INT64_MAX);
    *number = value >> 63 ? -size : size;
    return YES;
}

// The caller checked that the old file has these bytes.
static BOOL addOldBytes(Patcher *p, int64_t length, int64_t position)
{
    for (int64_t i = 0; i < length; ) {
        int64_t offset = position + i - p->oldPartStart;
        if (offset < 0 || offset >= p->oldPartLength) {
            p->oldPartStart = position + i;
            p->oldPartLength = MIN(BufferSize, p->oldSize - p->oldPartStart);
            offset = 0;
            if (fseeko(p->oldFile, p->oldPartStart, SEEK_SET) != 0
                || fread(p->oldPart, 1, p->oldPartLength, p->oldFile) != (size_t)p->oldPartLength) {
                return NO;
            }
        }
        int64_t end = MIN(length, i + p->oldPartLength - offset);
        for (; i < end; i++, offset++) {
            p->buffer[i] += p->oldPart[offset];
        }
    }
    return YES;
}

static BOOL writeBytes(Patcher *p, int64_t length, int64_t oldPosition, BOOL isAdded)
{
    while (length > 0) {
        int64_t count = MIN(BufferSize, length);
        if (gzread(p->patch, p->buffer, (unsigned)count) != count
            || (isAdded && !addOldBytes(p, count, oldPosition))
            || fwrite(p->buffer, 1, count, p->newFile) != (size_t)count) {
            return NO;
        }
        CC_SHA256_Update(&p->sha, p->buffer, (CC_LONG)count);
        oldPosition += count;
        length -= count;
    }
    return YES;
}

static BOOL applyPatch(Patcher *p, int64_t newSize)
{
    char magic[16];
    int64_t size;
    if (gzread(p->patch, magic, 16) != 16 || memcmp(magic, "ENDSLEY/BSDIFF43", 16) != 0
        || !readNumber(p->patch, &size) || size != newSize || newSize < 0 || newSize > MaxSize) {
        return NO;
    }

    int64_t oldPosition = 0, left = newSize;
    for (int step = 0; left > 0; step++) {
        int64_t addLength, copyLength, move;
        if (step >= MaxSteps
            || !readNumber(p->patch, &addLength) || !readNumber(p->patch, &copyLength) || !readNumber(p->patch, &move)
            || addLength < 0 || addLength > left
            || copyLength < 0 || copyLength > left - addLength
            || (addLength > 0 && (oldPosition < 0 || oldPosition > p->oldSize - addLength))
            || move < -MaxSize || move > MaxSize) {
            return NO;
        }
        if (!writeBytes(p, addLength, oldPosition, YES) || !writeBytes(p, copyLength, 0, NO)) {
            return NO;
        }
        oldPosition += addLength + move;
        left -= addLength + copyLength;
    }
    return YES;
}

// The SHA-256 of the new file, or nil. The caller compares it, because a patch on the wrong old file gives a
// wrong new file and no error.
static NSString *patchFile(NSString *oldPath, NSString *patchPath, NSString *newPath, int64_t newSize)
{
    Patcher *p = calloc(1, sizeof(Patcher));
    if (!p) {
        return nil;
    }
    CC_SHA256_Init(&p->sha);
    p->oldFile = fopen(oldPath.fileSystemRepresentation, "rb");
    p->patch = gzopen(patchPath.fileSystemRepresentation, "rb");
    p->newFile = fopen(newPath.fileSystemRepresentation, "wb");

    BOOL isPatched = NO;
    if (p->oldFile && p->patch && p->newFile && fseeko(p->oldFile, 0, SEEK_END) == 0) {
        p->oldSize = ftello(p->oldFile);
        isPatched = applyPatch(p, newSize);
    }
    if (p->oldFile) fclose(p->oldFile);
    if (p->patch) gzclose(p->patch);
    // Writes the last bytes, so it can fail without free space.
    if (p->newFile && fclose(p->newFile) != 0) isPatched = NO;

    NSString *hash = isPatched ? toHex(&p->sha) : nil;
    free(p);
    return hash;
}

#pragma mark -

static NSString *hashOfFile(NSString *path)
{
    FILE *file = fopen(path.fileSystemRepresentation, "rb");
    unsigned char *buffer = malloc(BufferSize);
    NSString *hash = nil;
    if (file && buffer) {
        CC_SHA256_CTX sha;
        CC_SHA256_Init(&sha);
        size_t count;
        while ((count = fread(buffer, 1, BufferSize, file)) > 0) {
            CC_SHA256_Update(&sha, buffer, (CC_LONG)count);
        }
        hash = ferror(file) ? nil : toHex(&sha);
    }
    free(buffer);
    if (file) fclose(file);
    return hash;
}

@implementation CodePushBundlePatch {
    NSString *_updateHash;
    NSString *_triedFilePath;
    NSString *_basePath;
}

+ (CodePushBundlePatch *)patchForUpdate:(NSDictionary *)updatePackage
                           codePushPath:(NSString *)codePushPath
                            bundlePaths:(NSArray<NSString *> *)bundlePaths
{
    NSArray *patches = updatePackage[@"bundlePatches"];
    NSString *updateHash = updatePackage[@"packageHash"];
    if (![patches isKindOfClass:[NSArray class]] || ![updateHash isKindOfClass:[NSString class]]) {
        return nil;
    }
    NSString *triedFilePath = [codePushPath stringByAppendingPathComponent:TriedFileName];
    NSString *triedHash = [NSString stringWithContentsOfFile:triedFilePath encoding:NSUTF8StringEncoding error:nil];
    if ([triedHash isEqualToString:updateHash]) {
        CPLog(@"The patch of this update was tried before. Using the full update.");
        return nil;
    }

    NSMutableDictionary<NSString *, NSString *> *pathsByHash = nil;
    for (NSDictionary *patch in [patches subarrayWithRange:NSMakeRange(0, MIN(patches.count, MaxPatches))]) {
        // Nothing from the server has to be of the right type.
        if (![patch isKindOfClass:[NSDictionary class]]
            || ![patch[@"version"] isEqual:@(Version)]
            || ![patch[@"baseHash"] isKindOfClass:[NSString class]]
            || ![patch[@"url"] isKindOfClass:[NSString class]]) {
            continue;
        }
        if (!pathsByHash) {
            pathsByHash = [NSMutableDictionary new];
            for (NSString *path in bundlePaths) {
                NSString *hash = hashOfFile(path);
                if (hash) pathsByHash[hash] = path;
            }
        }
        NSString *basePath = pathsByHash[patch[@"baseHash"]];
        NSURL *url = [NSURL URLWithString:patch[@"url"]];
        if (basePath && url) {
            CodePushBundlePatch *result = [CodePushBundlePatch new];
            result->_url = url;
            result->_updateHash = updateHash;
            result->_triedFilePath = triedFilePath;
            result->_basePath = basePath;
            return result;
        }
    }
    return nil;
}

- (BOOL)applyInFolder:(NSString *)unzippedFolder
        workingFolder:(NSString *)workingFolder
expectedBundleFileName:(NSString *)expectedBundleFileName
                error:(NSError **)error
{
    NSString *problem = [self problemWhenAppliedInFolder:unzippedFolder
                                           workingFolder:workingFolder
                                  expectedBundleFileName:expectedBundleFileName];
    if (problem && error) {
        // Not a CodePush error, because that one puts the update on the list of failed updates.
        *error = [NSError errorWithDomain:NSCocoaErrorDomain
                                     code:NSFileReadCorruptFileError
                                 userInfo:@{ NSLocalizedDescriptionKey: problem }];
    }
    return problem == nil;
}

- (NSString *)problemWhenAppliedInFolder:(NSString *)unzippedFolder
                           workingFolder:(NSString *)workingFolder
                  expectedBundleFileName:(NSString *)expectedBundleFileName
{
    // First of all. When the process ends in here, for example without memory, the next start must not do the
    // same again. So each update has one try, also when the patch is only damaged.
    if (![_updateHash writeToFile:_triedFilePath atomically:YES encoding:NSUTF8StringEncoding error:nil]) {
        return @"Unable to write the record of the tried patch.";
    }

    NSFileManager *files = [NSFileManager defaultManager];
    NSString *manifestPath = [unzippedFolder stringByAppendingPathComponent:ManifestFileName];
    NSDictionary *attributes = [files attributesOfItemAtPath:manifestPath error:nil];
    NSData *data = attributes && attributes.fileSize <= MaxManifestSize ? [NSData dataWithContentsOfFile:manifestPath] : nil;
    NSDictionary *manifest = data ? [NSJSONSerialization JSONObjectWithData:data options:kNilOptions error:nil] : nil;
    if (![manifest isKindOfClass:[NSDictionary class]]
        || ![manifest[@"version"] isEqual:@(Version)]
        || ![manifest[@"size"] isKindOfClass:[NSNumber class]]
        || ![CodePushUpdateUtils isFileName:manifest[@"bundle"] insideFolder:unzippedFolder]
        || ![CodePushUpdateUtils isFileName:manifest[@"patch"] insideFolder:unzippedFolder]
        || ![[manifest[@"bundle"] lastPathComponent] isEqualToString:expectedBundleFileName]) {
        return [NSString stringWithFormat:@"The update has no usable %@.", ManifestFileName];
    }

    NSString *bundlePath = [unzippedFolder stringByAppendingPathComponent:manifest[@"bundle"]];
    NSString *patchPath = [unzippedFolder stringByAppendingPathComponent:manifest[@"patch"]];
    NSString *newBundlePath = [workingFolder stringByAppendingPathComponent:@"patched.bundle"];
    NSString *newHash = patchFile(_basePath, patchPath, newBundlePath, [manifest[@"size"] longLongValue]);
    if (!newHash) {
        return @"The patch is damaged or cannot be applied.";
    }
    if (![newHash isEqual:manifest[@"hash"]]) {
        return @"The patch gave another bundle than the one of the update.";
    }

    // The move fails when the update has a bundle too.
    if (![files moveItemAtPath:newBundlePath toPath:bundlePath error:nil]
        || ![files removeItemAtPath:patchPath error:nil]
        || ![files removeItemAtPath:manifestPath error:nil]) {
        return @"Unable to replace the patch by the bundle.";
    }
    return nil;
}

@end
