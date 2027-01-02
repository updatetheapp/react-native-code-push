#import "CodePushBundlePatch.h"
#import "CodePush.h"
#import <CommonCrypto/CommonDigest.h>
#import <time.h>
#import <zlib.h>

const NSInteger CodePushBundlePatchVersion = 1;
NSString * const CodePushBundlePatchTriedFileName = @"bundle-patch-tried";
const NSTimeInterval CodePushBundlePatchMaxTrySeconds = 2 * 60;
const NSTimeInterval CodePushBundlePatchMaxSecondsWithoutData = 15;

// The format and the limits are described in BundlePatcher.java, which does the same on Android.
static const int64_t MaxSize = 256LL * 1024 * 1024;
static const int MaxSteps = 200 * 1000;
enum { BufferSize = 64 * 1024, GzipHeaderSize = 10, GzipTrailerSize = 8 };

static const NSUInteger MaxPatches = 32;
static const unsigned long long MaxManifestSize = 64 * 1024;
// The manifest is one flat object. The brackets in its texts count too, so this leaves some for file names.
static const int MaxManifestBrackets = 16;

static NSString * const ManifestFileName = @"codepush-bundle-patch.json";

// The results. The server can get them, so the names never change.
static NSString * const Applied = @"applied";
static NSString * const NoMatch = @"no_match";
static NSString * const Interrupted = @"interrupted";
static NSString * const DownloadFailed = @"download_failed";
static NSString * const PatchRefused = @"patch_refused";
static NSString * const HashWrong = @"hash_wrong";
static NSString * const TooSlow = @"too_slow";
static NSString * const UpdateFailed = @"update_failed";
static NSString * const Failed = @"failed";

// Not the domain of CodePushErrorUtils, because that one puts the update on the list of failed updates.
static NSString * const ErrorDomain = @"CodePushBundlePatch";
static NSString * const ErrorResultKey = @"result";

// Without the time in which the phone sleeps, as System.nanoTime() on Android.
static uint64_t nowNanos(void)
{
    return clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
}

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
    FILE *oldFile, *patchFile, *newFile;
    int64_t oldSize;
    uint64_t endNanos;
    CC_SHA256_CTX sha;
    z_stream gzip;
    BOOL isGzipOpen, isGzipAtEnd;
    // A part of the old file. Most steps are short and close to the one before.
    int64_t oldPartStart, oldPartLength;
    unsigned char oldPart[BufferSize];
    unsigned char compressed[BufferSize];
    unsigned char buffer[BufferSize];
} Patcher;

// All functions here return nil, or the result that the try has because of the problem.

// Not gzopen, because that one goes on with everything that follows, and takes files without gzip too. The checksum
// at the end is not used, because the SHA-256 of the new file says more.
static NSString *openGzip(Patcher *p)
{
    unsigned char header[GzipHeaderSize];
    if (fread(header, 1, GzipHeaderSize, p->patchFile) != GzipHeaderSize) {
        return ferror(p->patchFile) ? Failed : PatchRefused;
    }
    if (header[0] != 0x1f || header[1] != 0x8b || header[2] != Z_DEFLATED || header[3] != 0) {
        return PatchRefused;
    }
    p->isGzipOpen = inflateInit2(&p->gzip, -MAX_WBITS) == Z_OK;
    return p->isGzipOpen ? nil : Failed;
}

// Gives fewer bytes only at the end of the gzip data.
static NSString *readUpTo(Patcher *p, void *bytes, int64_t length, int64_t *count)
{
    p->gzip.next_out = bytes;
    p->gzip.avail_out = (uInt)length;
    while (p->gzip.avail_out > 0 && !p->isGzipAtEnd) {
        if (p->gzip.avail_in == 0) {
            p->gzip.next_in = p->compressed;
            p->gzip.avail_in = (uInt)fread(p->compressed, 1, BufferSize, p->patchFile);
            if (p->gzip.avail_in == 0) {
                return ferror(p->patchFile) ? Failed : PatchRefused;
            }
        }
        int status = inflate(&p->gzip, Z_NO_FLUSH);
        if (status == Z_STREAM_END) {
            p->isGzipAtEnd = YES;
        } else if (status != Z_OK) {
            return status == Z_MEM_ERROR ? Failed : PatchRefused;
        }
    }
    *count = length - p->gzip.avail_out;
    return nil;
}

static NSString *readPatch(Patcher *p, void *bytes, int64_t length)
{
    int64_t count = 0;
    NSString *problem = readUpTo(p, bytes, length, &count);
    return problem ?: count == length ? nil : PatchRefused;
}

static NSString *checkEndOfPatch(Patcher *p)
{
    unsigned char next;
    int64_t count = 0;
    NSString *problem = readUpTo(p, &next, 1, &count);
    if (problem) {
        return problem;
    }
    if (fseeko(p->patchFile, 0, SEEK_END) != 0) {
        return Failed;
    }
    BOOL isWholeFile = GzipHeaderSize + (int64_t)p->gzip.total_in + GzipTrailerSize == ftello(p->patchFile);
    return count == 0 && isWholeFile ? nil : PatchRefused;
}

static NSString *readNumber(Patcher *p, int64_t *number)
{
    unsigned char bytes[8];
    NSString *problem = readPatch(p, bytes, 8);
    if (problem) {
        return problem;
    }
    uint64_t value = 0;
    for (int i = 7; i >= 0; i--) {
        value = value << 8 | bytes[i];
    }
    int64_t size = (int64_t)(value & INT64_MAX);
    *number = value >> 63 ? -size : size;
    return nil;
}

// The caller checked that the old file has these bytes.
static NSString *addOldBytes(Patcher *p, int64_t length, int64_t position)
{
    for (int64_t i = 0; i < length; ) {
        int64_t offset = position + i - p->oldPartStart;
        if (offset < 0 || offset >= p->oldPartLength) {
            p->oldPartStart = position + i;
            p->oldPartLength = MIN(BufferSize, p->oldSize - p->oldPartStart);
            offset = 0;
            if (fseeko(p->oldFile, p->oldPartStart, SEEK_SET) != 0
                || fread(p->oldPart, 1, p->oldPartLength, p->oldFile) != (size_t)p->oldPartLength) {
                return Failed;
            }
        }
        int64_t end = MIN(length, i + p->oldPartLength - offset);
        for (; i < end; i++, offset++) {
            p->buffer[i] += p->oldPart[offset];
        }
    }
    return nil;
}

static NSString *writeBytes(Patcher *p, int64_t length, int64_t oldPosition, BOOL isAdded)
{
    while (length > 0) {
        int64_t count = MIN(BufferSize, length);
        NSString *problem = readPatch(p, p->buffer, count) ?: isAdded ? addOldBytes(p, count, oldPosition) : nil;
        if (problem) {
            return problem;
        }
        if (fwrite(p->buffer, 1, count, p->newFile) != (size_t)count) {
            return Failed;
        }
        CC_SHA256_Update(&p->sha, p->buffer, (CC_LONG)count);
        oldPosition += count;
        length -= count;
    }
    return nil;
}

static NSString *applyPatch(Patcher *p, int64_t newSize)
{
    char magic[16];
    int64_t size = 0;
    NSString *problem = openGzip(p) ?: readPatch(p, magic, 16) ?: readNumber(p, &size);
    if (problem) {
        return problem;
    }
    if (memcmp(magic, "ENDSLEY/BSDIFF43", 16) != 0 || size != newSize || newSize < 0 || newSize > MaxSize) {
        return PatchRefused;
    }

    int64_t oldPosition = 0, left = newSize;
    for (int step = 0; left > 0; step++) {
        if (nowNanos() >= p->endNanos) {
            return TooSlow;
        }
        int64_t addLength = 0, copyLength = 0, move = 0;
        problem = readNumber(p, &addLength) ?: readNumber(p, &copyLength) ?: readNumber(p, &move);
        if (problem) {
            return problem;
        }
        if (step >= MaxSteps
            || addLength < 0 || addLength > left
            || copyLength < 0 || copyLength > left - addLength
            || (addLength > 0 && (oldPosition < 0 || oldPosition > p->oldSize - addLength))
            || move < -MaxSize || move > MaxSize) {
            return PatchRefused;
        }
        problem = writeBytes(p, addLength, oldPosition, YES) ?: writeBytes(p, copyLength, 0, NO);
        if (problem) {
            return problem;
        }
        oldPosition += addLength + move;
        left -= addLength + copyLength;
    }
    return checkEndOfPatch(p);
}

// The caller compares the SHA-256 of the new file, because a patch on the wrong old file gives a wrong new file and
// no error.
static NSString *patchFile(NSString *oldPath, NSString *patchPath, NSString *newPath, int64_t newSize, uint64_t endNanos, NSString **newHash)
{
    Patcher *p = calloc(1, sizeof(Patcher));
    if (!p) {
        return Failed;
    }
    CC_SHA256_Init(&p->sha);
    p->endNanos = endNanos;
    p->oldFile = fopen(oldPath.fileSystemRepresentation, "rb");
    p->patchFile = fopen(patchPath.fileSystemRepresentation, "rb");
    p->newFile = fopen(newPath.fileSystemRepresentation, "wb");

    NSString *problem = Failed;
    if (p->oldFile && p->patchFile && p->newFile && fseeko(p->oldFile, 0, SEEK_END) == 0) {
        p->oldSize = ftello(p->oldFile);
        problem = applyPatch(p, newSize);
    }
    if (p->isGzipOpen) inflateEnd(&p->gzip);
    if (p->oldFile) fclose(p->oldFile);
    if (p->patchFile) fclose(p->patchFile);
    // Writes the last bytes, so it can fail without free space.
    if (p->newFile && fclose(p->newFile) != 0) problem = problem ?: Failed;

    *newHash = problem ? nil : toHex(&p->sha);
    free(p);
    return problem;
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

static BOOL isFile(NSString *path)
{
    BOOL isFolder = NO;
    return [[NSFileManager defaultManager] fileExistsAtPath:path isDirectory:&isFolder] && !isFolder;
}

// Nothing from the server has to be of the right type. The same types as on Android.
static NSString *text(id value)
{
    return [value isKindOfClass:[NSString class]] ? value : @"";
}

static int64_t wholeNumber(id value)
{
    // true is a number too.
    if (![value isKindOfClass:[NSNumber class]] || CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID()) {
        return -1;
    }
    double number = [value doubleValue];
    return number >= 0 && number <= INT32_MAX && number == (int64_t)number ? (int64_t)number : -1;
}

static NSError *errorWithResult(NSString *result, NSString *message)
{
    return [NSError errorWithDomain:ErrorDomain code:0 userInfo:@{ NSLocalizedDescriptionKey: message, ErrorResultKey: result }];
}

@implementation CodePushBundlePatch {
    NSString *_updateHash;
    NSString *_triedFilePath;
    NSString *_basePath;
    uint64_t _endNanos;
    // What an error means from here on, when it does not say it itself.
    NSString *_resultOfError;
}

+ (CodePushBundlePatch *)patchInList:(id)patches
                          updateHash:(NSString *)updateHash
                        codePushPath:(NSString *)codePushPath
                         bundlePaths:(NSArray<NSString *> *)bundlePaths
{
    if (![patches isKindOfClass:[NSArray class]] || [patches count] == 0) {
        return nil;
    }
    CodePushBundlePatch *patch = [CodePushBundlePatch new];
    patch->_updateHash = updateHash;
    patch->_triedFilePath = [codePushPath stringByAppendingPathComponent:CodePushBundlePatchTriedFileName];
    patch->_resultOfError = Failed;

    patch->_result = [patch resultOfEarlierTry];
    if (patch->_result) {
        CPLog(@"The patch of this update was tried before (%@). Using the full update.", patch->_result);
        return patch;
    }
    patch->_result = [patch problemWhenChosenFromList:patches bundlePaths:bundlePaths];
    return patch;
}

// The file has the hash of the update, and its result when the process did not end before.
- (NSString *)resultOfEarlierTry
{
    if (![[NSFileManager defaultManager] fileExistsAtPath:_triedFilePath]) {
        return nil;
    }
    NSString *content = [NSString stringWithContentsOfFile:_triedFilePath encoding:NSUTF8StringEncoding error:nil];
    if (!content) {
        return Failed;
    }
    NSArray<NSString *> *lines = [content componentsSeparatedByString:@"\n"];
    if (![lines[0] isEqualToString:_updateHash]) {
        return nil;
    }
    return lines.count > 1 && lines[1].length > 0 ? lines[1] : Interrupted;
}

- (NSString *)problemWhenChosenFromList:(NSArray *)patches bundlePaths:(NSArray<NSString *> *)bundlePaths
{
    NSMutableDictionary<NSString *, NSString *> *hashes = [NSMutableDictionary new];
    for (NSDictionary *patch in [patches subarrayWithRange:NSMakeRange(0, MIN(patches.count, MaxPatches))]) {
        if (![patch isKindOfClass:[NSDictionary class]] || wholeNumber(patch[@"version"]) != CodePushBundlePatchVersion) {
            continue;
        }
        NSString *baseHash = text(patch[@"baseHash"]);
        NSURL *url = text(patch[@"url"]).length > 0 ? [NSURL URLWithString:patch[@"url"]] : nil;
        if (baseHash.length == 0 || !url) {
            continue;
        }
        for (NSString *path in bundlePaths) {
            if (!hashes[path]) {
                NSString *hash = isFile(path) ? hashOfFile(path) : @"";
                if (!hash) {
                    CPLog(@"Unable to read %@.", path);
                    return Failed;
                }
                hashes[path] = hash;
            }
            if ([baseHash isEqualToString:hashes[path]]) {
                _url = url;
                _basePath = path;
                return nil;
            }
        }
    }
    return NoMatch;
}

- (BOOL)startTryWithMaxSeconds:(NSTimeInterval)maxSeconds error:(NSError **)error
{
    _endNanos = nowNanos() + (uint64_t)(maxSeconds * NSEC_PER_SEC);
    if (![_updateHash writeToFile:_triedFilePath atomically:YES encoding:NSUTF8StringEncoding error:error]) {
        return NO;
    }
    _resultOfError = DownloadFailed;
    return YES;
}

- (BOOL)checkTime:(NSError **)error
{
    if (nowNanos() < _endNanos) {
        return YES;
    }
    if (error) *error = errorWithResult(TooSlow, @"The patch took too long.");
    return NO;
}

- (BOOL)applyInFolder:(NSString *)unzippedFolder
        workingFolder:(NSString *)workingFolder
expectedBundleFileName:(NSString *)expectedBundleFileName
                error:(NSError **)error
{
    NSString *message = nil;
    NSString *problem = [self problemWhenAppliedInFolder:unzippedFolder
                                           workingFolder:workingFolder
                                  expectedBundleFileName:expectedBundleFileName
                                                 message:&message];
    if (problem) {
        if (error) *error = errorWithResult(problem, message);
        return NO;
    }
    _resultOfError = UpdateFailed;
    return YES;
}

- (NSString *)problemWhenAppliedInFolder:(NSString *)unzippedFolder
                           workingFolder:(NSString *)workingFolder
                  expectedBundleFileName:(NSString *)expectedBundleFileName
                                 message:(NSString **)message
{
    NSFileManager *files = [NSFileManager defaultManager];
    NSString *manifestPath = [unzippedFolder stringByAppendingPathComponent:ManifestFileName];
    NSDictionary *manifest = [self readManifest:manifestPath];
    *message = [NSString stringWithFormat:@"The update has no usable %@.", ManifestFileName];
    if (wholeNumber(manifest[@"version"]) != CodePushBundlePatchVersion
        || ![CodePushUpdateUtils isFileName:manifest[@"bundle"] insideFolder:unzippedFolder]
        || ![CodePushUpdateUtils isFileName:manifest[@"patch"] insideFolder:unzippedFolder]
        || ![[manifest[@"bundle"] lastPathComponent] isEqualToString:expectedBundleFileName]) {
        return PatchRefused;
    }
    NSString *bundlePath = [unzippedFolder stringByAppendingPathComponent:manifest[@"bundle"]];
    NSString *patchPath = [unzippedFolder stringByAppendingPathComponent:manifest[@"patch"]];
    if ([files fileExistsAtPath:bundlePath] || !isFile(patchPath)) {
        return PatchRefused;
    }

    NSString *newBundlePath = [workingFolder stringByAppendingPathComponent:@"patched.bundle"];
    NSString *newHash = nil;
    NSString *problem = patchFile(_basePath, patchPath, newBundlePath, wholeNumber(manifest[@"size"]), _endNanos, &newHash);
    if (problem) {
        *message = @"The patch is damaged or cannot be applied.";
        return problem;
    }
    if (![newHash isEqualToString:text(manifest[@"hash"])]) {
        *message = @"The patch gave another bundle than the one of the update.";
        return HashWrong;
    }

    if (![files moveItemAtPath:newBundlePath toPath:bundlePath error:nil]
        || ![files removeItemAtPath:patchPath error:nil]
        || ![files removeItemAtPath:manifestPath error:nil]) {
        *message = @"Unable to replace the patch by the bundle.";
        return Failed;
    }
    return nil;
}

- (NSDictionary *)readManifest:(NSString *)path
{
    NSDictionary *attributes = isFile(path) ? [[NSFileManager defaultManager] attributesOfItemAtPath:path error:nil] : nil;
    NSData *data = attributes && attributes.fileSize <= MaxManifestSize ? [NSData dataWithContentsOfFile:path] : nil;
    const char *bytes = data.bytes;
    int brackets = 0;
    for (NSUInteger i = 0; i < data.length; i++) {
        brackets += bytes[i] == '[' || bytes[i] == '{';
    }
    if (!data || brackets > MaxManifestBrackets) {
        return nil;
    }
    id manifest = [NSJSONSerialization JSONObjectWithData:data options:kNilOptions error:nil];
    return [manifest isKindOfClass:[NSDictionary class]] ? manifest : nil;
}

- (void)succeeded
{
    _result = Applied;
    // Another download can have written its own record in the meantime.
    NSString *record = [NSString stringWithContentsOfFile:_triedFilePath encoding:NSUTF8StringEncoding error:nil];
    if ([[record componentsSeparatedByString:@"\n"].firstObject isEqualToString:_updateHash]) {
        [[NSFileManager defaultManager] removeItemAtPath:_triedFilePath error:nil];
    }
}

- (void)failed:(NSError *)error
{
    _result = [error.domain isEqualToString:ErrorDomain] ? error.userInfo[ErrorResultKey] : _resultOfError;
    CPLog(@"The update could not be installed with its patch (%@). Using the full update. %@", _result, error);
    // The next download tells the result too, because this one can still fail.
    [[NSString stringWithFormat:@"%@\n%@", _updateHash, _result] writeToFile:_triedFilePath atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

@end
