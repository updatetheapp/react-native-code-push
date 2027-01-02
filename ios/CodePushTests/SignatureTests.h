// With a public key in the build, only an update with a valid signature may reach the disk of the app.
// Part of Tests.m, in a file of its own because it needs its own zip files and signatures.
#import "SSZipArchive.h"
#import <CommonCrypto/CommonCrypto.h>
#import <Security/Security.h>
#import <zlib.h>

static NSString *const Bundle = @"CodePush/main.jsbundle";
static NSString *const Signature = @"CodePush/.codepushrelease";
static NSString *const OtherHash = @"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

typedef NSDictionary<NSString *, NSString *> Files;

#pragma mark - Keys

static NSString *publicKey;

static NSString *configuredPublicKey(id self, SEL command)
{
    return publicKey;
}

static id newKey(void)
{
    return CFBridgingRelease(SecKeyCreateRandomKey((__bridge CFDictionaryRef)@{
        (id)kSecAttrKeyType: (id)kSecAttrKeyTypeRSA, (id)kSecAttrKeySizeInBits: @2048 }, NULL));
}

static NSString *pem(NSData *der)
{
    return [NSString stringWithFormat:@"-----BEGIN PUBLIC KEY-----\n%@\n-----END PUBLIC KEY-----",
            [der base64EncodedStringWithOptions:NSDataBase64Encoding64CharacterLineLength | NSDataBase64EncodingEndLineWithLineFeed]];
}

// The build gets the public half of this key.
static id ourKey(void)
{
    static id key;
    if (!key) {
        key = newKey();
        id publicHalf = CFBridgingRelease(SecKeyCopyPublicKey((__bridge SecKeyRef)key));
        // The header of an RSA key of 2048 bits, which "openssl rsa -pubout" writes too.
        const uint8_t header[] = { 0x30, 0x82, 0x01, 0x22, 0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00, 0x03, 0x82, 0x01, 0x0f, 0x00 };
        NSMutableData *der = [NSMutableData dataWithBytes:header length:sizeof(header)];
        [der appendData:CFBridgingRelease(SecKeyCopyExternalRepresentation((__bridge SecKeyRef)publicHalf, NULL))];
        publicKey = pem(der);
        method_setImplementation(class_getInstanceMethod(CodePushConfig.class, @selector(publicKey)), (IMP)configuredPublicKey);
    }
    return key;
}

#pragma mark - Updates

static NSData *utf8(NSString *text)
{
    return [text dataUsingEncoding:NSUTF8StringEncoding];
}

static NSString *hexHash(NSString *text)
{
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(utf8(text).bytes, (CC_LONG)utf8(text).length, digest);
    NSMutableString *hex = [NSMutableString new];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        [hex appendFormat:@"%02x", digest[i]];
    }
    return hex;
}

static Files *update(NSString *bundle)
{
    return @{ Bundle: bundle, @"CodePush/assets/logo.png": @"image" };
}

static Files *with(Files *content, Files *more)
{
    NSMutableDictionary *result = [content mutableCopy];
    [result addEntriesFromDictionary:more];
    return result;
}

// The hash as the CLI builds it.
static NSString *hashOf(Files *content)
{
    NSMutableArray *manifest = [NSMutableArray new];
    for (NSString *path in content) {
        if (![path isEqualToString:Signature]) {
            [manifest addObject:[NSString stringWithFormat:@"\"%@:%@\"", path, hexHash(content[path])]];
        }
    }
    [manifest sortUsingSelector:@selector(compare:)];
    return hexHash([NSString stringWithFormat:@"[%@]", [manifest componentsJoinedByString:@","]]);
}

static NSString *base64Url(NSData *data)
{
    NSString *text = [data base64EncodedStringWithOptions:0];
    text = [[text stringByReplacingOccurrencesOfString:@"+" withString:@"-"] stringByReplacingOccurrencesOfString:@"/" withString:@"_"];
    return [text stringByReplacingOccurrencesOfString:@"=" withString:@""];
}

static NSString *claimsOf(NSString *hash)
{
    return [NSString stringWithFormat:@"{\"claimVersion\":\"1.0.0\",\"contentHash\":\"%@\"}", hash];
}

static NSString *jwt(NSString *header, NSString *claims, NSData *(^signature)(NSData *text))
{
    NSString *text = [NSString stringWithFormat:@"%@.%@", base64Url(utf8(header)), base64Url(utf8(claims))];
    return [NSString stringWithFormat:@"%@.%@", text, base64Url(signature(utf8(text)))];
}

static Files *signWith(Files *content, NSString *algorithm, NSData *(^signature)(NSData *text))
{
    NSString *header = [NSString stringWithFormat:@"{\"alg\":\"%@\",\"typ\":\"JWT\"}", algorithm];
    return with(content, @{ Signature: jwt(header, claimsOf(hashOf(content)), signature) });
}

static NSData *(^rs256(id key))(NSData *)
{
    return ^(NSData *text) {
        return (NSData *)CFBridgingRelease(SecKeyCreateSignature((__bridge SecKeyRef)key, kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA256, (__bridge CFDataRef)text, NULL));
    };
}

static Files *sign(Files *content, id key)
{
    return signWith(content, @"RS256", rs256(key));
}

static Files *diff(Files *signedContent, NSString *manifest)
{
    return with(signedContent, @{ @"hotcodepush.json": manifest });
}

static void append(NSMutableData *data, uint32_t value, int length)
{
    value = CFSwapInt32HostToLittle(value);
    [data appendBytes:&value length:length];
}

// A zip file without compression. The links come first, in their order: @[name, target].
static NSData *zipWithLinks(NSArray<NSArray<NSString *> *> *links, Files *content)
{
    NSMutableArray *entries = [links mutableCopy];
    for (NSString *path in [content.allKeys sortedArrayUsingSelector:@selector(compare:)]) {
        [entries addObject:@[path, content[path]]];
    }
    NSMutableData *zip = [NSMutableData new], *directory = [NSMutableData new];
    [entries enumerateObjectsUsingBlock:^(NSArray<NSString *> *entry, NSUInteger index, BOOL *stop) {
        NSData *name = utf8(entry[0]), *body = utf8(entry[1]);
        NSMutableData *common = [NSMutableData new];
        append(common, 20, 2);
        append(common, 0, 4);
        append(common, 0x00210000, 4); // 1 January 1980
        append(common, (uint32_t)crc32(0, body.bytes, (uInt)body.length), 4);
        append(common, (uint32_t)body.length, 4);
        append(common, (uint32_t)body.length, 4);
        append(common, (uint32_t)name.length, 2);
        append(common, 0, 2);

        append(directory, 0x02014b50, 4);
        append(directory, 3 << 8 | 20, 2); // made on Unix
        [directory appendData:common];
        append(directory, 0, 4);
        append(directory, 0, 2);
        append(directory, (uint32_t)(index < links.count ? 0120777 : 0100644) << 16, 4);
        append(directory, (uint32_t)zip.length, 4);
        [directory appendData:name];

        append(zip, 0x04034b50, 4);
        [zip appendData:common];
        [zip appendData:name];
        [zip appendData:body];
    }];
    uint32_t start = (uint32_t)zip.length;
    [zip appendData:directory];
    append(zip, 0x06054b50, 4);
    append(zip, 0, 4);
    append(zip, (uint32_t)entries.count, 2);
    append(zip, (uint32_t)entries.count, 2);
    append(zip, (uint32_t)directory.length, 4);
    append(zip, start, 4);
    append(zip, 0, 2);
    return zip;
}

static NSData *zip(Files *content)
{
    return zipWithLinks(@[], content);
}

#pragma mark - Checks

static NSString *installed;

static void writeFile(NSString *path, NSString *content)
{
    [NSFileManager.defaultManager createDirectoryAtPath:file(path).stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
    [content writeToFile:file(path) atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

static NSString *json(id object)
{
    return [[NSString alloc] initWithData:[NSJSONSerialization dataWithJSONObject:object options:0 error:nil] encoding:NSUTF8StringEncoding];
}

// Runs an update from before, and starts with or without a key.
static void begin(BOOL hasKey)
{
    ourKey();
    static NSString *key;
    key = key ?: publicKey;
    publicKey = hasKey ? key : nil;

    Files *content = with(update(@"installed"), @{ @"CodePush/assets/old.png": @"old" });
    installed = hashOf(content);
    for (NSString *path in content) {
        writeFile([installed stringByAppendingPathComponent:path], content[path]);
    }
    NSMutableDictionary *metadata = [package(installed) mutableCopy];
    metadata[@"bundlePath"] = Bundle;
    writeFile([installed stringByAppendingPathComponent:@"app.json"], json(metadata));
    writeFile(@"codepush.json", json(@{ @"currentPackage": installed }));
}

// Everything on the disk of the library, without following links.
static NSDictionary *disk(void)
{
    NSMutableDictionary *result = [NSMutableDictionary new];
    for (NSString *path in [NSFileManager.defaultManager enumeratorAtPath:[CodePush getApplicationSupportDirectory]]) {
        NSString *fullPath = [[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:path];
        NSString *type = [NSFileManager.defaultManager attributesOfItemAtPath:fullPath error:nil].fileType;
        result[path] = [type isEqualToString:NSFileTypeRegular] ? [NSData dataWithContentsOfFile:fullPath] : type;
    }
    return result;
}

static void checkDisk(NSString *name, NSDictionary *before)
{
    NSDictionary *after = disk();
    NSMutableSet *paths = [NSMutableSet setWithArray:[before.allKeys arrayByAddingObjectsFromArray:after.allKeys]];
    for (NSString *path in paths.copy) {
        if ([before[path] isEqual:after[path]]) {
            [paths removeObject:path];
        }
    }
    CHECK(paths.count == 0, @"%@: changed on the disk: %@", name, paths.allObjects);
    CHECK([runningBundle() isEqualToString:@"installed"], @"%@: runs %@", name, runningBundle());
}

static void checkNotInstalled(NSString *name, NSData *body, NSString *hash, BOOL countsAsFailed)
{
    [NSUserDefaults.standardUserDefaults removeObjectForKey:@"CODE_PUSH_FAILED_UPDATES"];
    NSDictionary *before = disk();
    serverChunks = @[body];
    CHECK(download(hash, NO), @"%@: accepted", name);
    CHECK([CodePush isFailedHash:hash] == countsAsFailed, @"%@: %@", name, countsAsFailed ? @"does not count as failed" : @"counts as failed");
    checkDisk(name, before);
}

static void checkRefused(NSString *name, NSData *body, NSString *hash)
{
    checkNotInstalled(name, body, hash, YES);
}

// The release can be good, so the update can install later.
static void checkDamaged(NSString *name, NSData *body, NSString *hash)
{
    checkNotInstalled(name, body, hash, NO);
}

static void checkAccepted(NSString *name, NSData *body, NSString *hash)
{
    serverChunks = @[body];
    NSError *error = download(hash, NO);
    CHECK(!error, @"%@: %@", name, error);
    if (error) {
        return;
    }
    call(^{ [module installUpdate:package(hash) installMode:CodePushInstallModeOnNextRestart minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError]; });
    CHECK([runningBundle() isEqualToString:@"new"], @"%@: runs %@", name, runningBundle());
}

#pragma mark - Signature

TEST(withoutAKeyUnsignedUpdatesAreStillAccepted)
{
    begin(NO);
    checkAccepted(@"plain bundle", utf8(@"new"), OtherHash);
    begin(NO);
    checkAccepted(@"zip", zip(update(@"new")), hashOf(update(@"new")));
}

TEST(signedUpdateIsAccepted)
{
    begin(YES);
    checkAccepted(@"full", zip(sign(update(@"new"), ourKey())), hashOf(update(@"new")));
}

static NSData *signedBefore(NSString *name)
{
    return [NSData dataWithContentsOfFile:[NSProcessInfo.processInfo.environment[@"CODEPUSH_SIGNED_BEFORE"] stringByAppendingPathComponent:name]];
}

static NSString *signedBeforeText(NSString *name)
{
    return [[NSString alloc] initWithData:signedBefore(name) encoding:NSUTF8StringEncoding];
}

// Keys, signatures and zip files from before a library was updated. The private keys do not exist any more.
static void checkSignedBefore(NSString *bits)
{
    begin(YES);
    publicKey = signedBeforeText([NSString stringWithFormat:@"key-%@.pem", bits]);
    checkAccepted(bits, signedBefore([NSString stringWithFormat:@"ios-%@.zip", bits]), signedBeforeText([NSString stringWithFormat:@"ios-%@.hash", bits]));
}

TEST(updateThatWasSignedBeforeIsAccepted) { checkSignedBefore(@"2048"); }
TEST(updateThatWasSignedBeforeWithALongKeyIsAccepted) { checkSignedBefore(@"4096"); }

TEST(updateThatWasSignedBeforeIsRefusedWithAnotherKey)
{
    begin(YES);
    publicKey = signedBeforeText(@"key-4096.pem");
    checkRefused(@"another key", signedBefore(@"ios-2048.zip"), signedBeforeText(@"ios-2048.hash"));
}

TEST(signedDiffIsAccepted)
{
    begin(YES);
    Files *content = diff(sign(update(@"new"), ourKey()), @"{\"deletedFiles\":[\"CodePush/assets/old.png\"]}");
    checkAccepted(@"diff", zip(content), hashOf(update(@"new")));
}

TEST(diffWithoutDeletedFilesIsAccepted)
{
    begin(YES);
    Files *result = with(update(@"new"), @{ @"CodePush/assets/old.png": @"old" });
    checkAccepted(@"diff", zip(diff(sign(result, ourKey()), @"{}")), hashOf(result));
}

TEST(updateThatIsNotAZipIsRefused)
{
    begin(YES);
    checkRefused(@"plain bundle", utf8(@"evil"), OtherHash);
    NSMutableData *body = [utf8(@"evil();//") mutableCopy];
    [body appendData:zip(sign(update(@"new"), ourKey()))];
    checkRefused(@"zip behind other bytes", body, hashOf(update(@"new")));
}

TEST(updateWithoutAValidSignatureIsRefused)
{
    begin(YES);
    Files *content = update(@"new");
    checkRefused(@"unsigned", zip(content), hashOf(content));
    checkRefused(@"signed with another key", zip(sign(content, newKey())), hashOf(content));
    checkRefused(@"algorithm none", zip(signWith(content, @"none", ^(NSData *text) { return [NSData data]; })), hashOf(content));
    checkRefused(@"signed with the public key as a password", zip(signWith(content, @"HS256", ^(NSData *text) {
        NSMutableData *result = [NSMutableData dataWithLength:CC_SHA256_DIGEST_LENGTH];
        CCHmac(kCCHmacAlgSHA256, utf8(publicKey).bytes, utf8(publicKey).length, text.bytes, text.length, result.mutableBytes);
        return (NSData *)result;
    })), hashOf(content));
}

// The signature comes with the update, so whoever sends the update chooses its text.
TEST(forgedSignatureIsRefused)
{
    begin(YES);
    Files *content = update(@"new");
    NSString *hash = hashOf(content), *header = @"{\"alg\":\"RS256\",\"typ\":\"JWT\"}";
    NSArray<NSString *> *good = [jwt(header, claimsOf(hash), rs256(ourKey())) componentsSeparatedByString:@"."];
    NSArray<NSString *> *ofAnotherUpdate = [jwt(header, claimsOf(OtherHash), rs256(ourKey())) componentsSeparatedByString:@"."];
    NSString *text = [NSString stringWithFormat:@"%@.%@", good[0], good[1]];
    NSString *none = [NSString stringWithFormat:@"%@.%@", base64Url(utf8(@"{\"alg\":\"none\"}")), good[1]];

    NSString *plain = [[good[2] stringByReplacingOccurrencesOfString:@"-" withString:@"+"] stringByReplacingOccurrencesOfString:@"_" withString:@"/"];
    NSMutableData *changed = [[NSMutableData alloc] initWithBase64EncodedString:[plain stringByAppendingString:@"=="] options:0];
    CHECK(changed.length == 256, @"The signature has %lu bytes", (unsigned long)changed.length);
    ((uint8_t *)changed.mutableBytes)[255] ^= 1;

    id foreignKey = newKey();
    NSData *foreignPublicKey = CFBridgingRelease(SecKeyCopyExternalRepresentation((__bridge SecKeyRef)CFBridgingRelease(SecKeyCopyPublicKey((__bridge SecKeyRef)foreignKey)), NULL));
    // The modulus starts after the headers of the sequence and of the number, and the exponent of five bytes is the end.
    NSString *modulus = base64Url([foreignPublicKey subdataWithRange:NSMakeRange(8, foreignPublicKey.length - 13)]);
    NSString *ownKey = [NSString stringWithFormat:@"{\"alg\":\"RS256\",\"jwk\":{\"kty\":\"RSA\",\"e\":\"AQAB\",\"n\":\"%@\"}}", modulus];

    NSData *der = [[NSData alloc] initWithBase64EncodedString:[[publicKey stringByReplacingOccurrencesOfString:@"-----BEGIN PUBLIC KEY-----" withString:@""]
        stringByReplacingOccurrencesOfString:@"-----END PUBLIC KEY-----" withString:@""] options:NSDataBase64DecodingIgnoreUnknownCharacters];
    NSString *withKeyBytes = jwt(@"{\"alg\":\"HS256\"}", claimsOf(hash), ^(NSData *signedText) {
        NSMutableData *result = [NSMutableData dataWithLength:CC_SHA256_DIGEST_LENGTH];
        CCHmac(kCCHmacAlgSHA256, der.bytes, der.length, signedText.bytes, signedText.length, result.mutableBytes);
        return (NSData *)result;
    });

    NSDictionary<NSString *, NSString *> *forged = @{
        @"empty": @"",
        @"no JWT": @"signature",
        @"no signature": text,
        @"algorithm none with a signature": [NSString stringWithFormat:@"%@.%@", none, good[2]],
        @"public key as the secret, bytes": withKeyBytes,
        @"own key in the header": jwt(ownKey, claimsOf(hash), rs256(foreignKey)),
        @"signature of another update": [NSString stringWithFormat:@"%@.%@", text, ofAnotherUpdate[2]],
        @"everything of another update": [ofAnotherUpdate componentsJoinedByString:@"."],
        @"changed signature": [NSString stringWithFormat:@"%@.%@", text, base64Url(changed)],
        @"short signature": [NSString stringWithFormat:@"%@.%@", text, base64Url([changed subdataWithRange:NSMakeRange(0, 10)])],
        @"zeros as the signature": [NSString stringWithFormat:@"%@.%@", text, base64Url([NSMutableData dataWithLength:256])],
        @"a part in front": [NSString stringWithFormat:@"%@.%@.%@", good[0], text, good[2]],
    };
    for (NSString *name in forged) {
        checkRefused(name, zip(with(content, @{ Signature: forged[name] })), hash);
    }
    // The parts are right, so each refusal above has its own reason.
    checkAccepted(@"good", zip(with(content, @{ Signature: [good componentsJoinedByString:@"."] })), hash);
}

// Signed with the key of the app, but not in the form of the CLI.
TEST(signatureWithoutTheHashIsRefused)
{
    begin(YES);
    Files *content = update(@"new");
    for (NSString *claims in @[@"{\"claimVersion\":\"1.0.0\"}", @"{\"contentHash\":\"\"}", @"[]", @"text", @""]) {
        checkRefused(claims, zip(with(content, @{ Signature: jwt(@"{\"alg\":\"RS256\"}", claims, rs256(ourKey())) })), hashOf(content));
    }
}

// A mistake in the key of the build must not open the app for every update.
TEST(publicKeyThatCannotBeReadRefusesEveryUpdate)
{
    begin(YES);
    Files *content = update(@"new");
    NSString *hash = hashOf(content);
    NSData *good = [[NSData alloc] initWithBase64EncodedString:[[publicKey stringByReplacingOccurrencesOfString:@"-----BEGIN PUBLIC KEY-----" withString:@""]
        stringByReplacingOccurrencesOfString:@"-----END PUBLIC KEY-----" withString:@""] options:NSDataBase64DecodingIgnoreUnknownCharacters];
    // The tag of the key itself.
    NSMutableData *changed = [good mutableCopy];
    ((uint8_t *)changed.mutableBytes)[24] = 0;

    // The header of an EC key for the curve P-256, which "openssl ec -pubout" writes too.
    const uint8_t header[] = { 0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00 };
    NSMutableData *ec = [NSMutableData dataWithBytes:header length:sizeof(header)];
    id ecKey = CFBridgingRelease(SecKeyCreateRandomKey((__bridge CFDictionaryRef)@{
        (id)kSecAttrKeyType: (id)kSecAttrKeyTypeECSECPrimeRandom, (id)kSecAttrKeySizeInBits: @256 }, NULL));
    [ec appendData:CFBridgingRelease(SecKeyCopyExternalRepresentation((__bridge SecKeyRef)CFBridgingRelease(SecKeyCopyPublicKey((__bridge SecKeyRef)ecKey)), NULL))];

    NSDictionary<NSString *, NSString *> *keys = @{
        @"cut key": pem([good subdataWithRange:NSMakeRange(0, good.length / 2)]),
        @"key with a changed byte": pem(changed),
        @"EC key": pem(ec),
        @"private key": pem(CFBridgingRelease(SecKeyCopyExternalRepresentation((__bridge SecKeyRef)ourKey(), NULL))),
        @"text": @"the public key",
        @"only the first and the last line": pem([NSData data]),
    };
    NSArray<Files *> *sent = @[content, sign(content, ourKey()), sign(content, newKey())];
    for (NSString *name in keys) {
        publicKey = keys[name];
        for (Files *files in sent) {
            checkRefused(name, zip(files), hash);
        }
    }
}

// The CLI signs with RS256 only.
TEST(anotherAlgorithmIsRefusedAlsoWithTheRightKey)
{
    begin(YES);
    Files *content = update(@"new");
    for (NSArray *names in @[@[@"RS512", @"RS512"], @[@"RS256", @"RS512"], @[@"RS512", @"RS256"], @[@"none", @"RS256"]]) {
        SecKeyAlgorithm used = [names[1] isEqual:@"RS512"] ? kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA512 : kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA256;
        Files *signedContent = signWith(content, names[0], ^(NSData *text) {
            return (NSData *)CFBridgingRelease(SecKeyCreateSignature((__bridge SecKeyRef)ourKey(), used, (__bridge CFDataRef)text, NULL));
        });
        checkRefused([names componentsJoinedByString:@" in the header, signed with "], zip(signedContent), hashOf(content));
    }
}

TEST(changedUpdateIsRefused)
{
    begin(YES);
    Files *content = update(@"new");
    Files *changed = with(sign(content, ourKey()), @{ Bundle: @"evil" });
    checkRefused(@"hash of the signed content", zip(changed), hashOf(content));
    checkRefused(@"hash of the changed content", zip(changed), hashOf(changed));
    checkRefused(@"diff that keeps an old file", zip(diff(sign(content, ourKey()), @"{\"deletedFiles\":[]}")), hashOf(content));
}

// The hash leaves these files out, so the signature says nothing about a bundle in there.
TEST(bundleOutsideTheSignedFilesNeverRuns)
{
    for (NSString *folder in @[@"__MACOSX", @".DS_Store", @".codepushrelease", @"CodePush/.DS_Store", @"CodePush/a/.DS_Store", @"CodePush/a/.codepushrelease"]) {
        begin(YES);
        Files *content = with(sign(update(@"new"), ourKey()), @{ [folder stringByAppendingPathComponent:@"main.jsbundle"]: @"evil" });
        NSString *hash = hashOf(update(@"new"));
        serverChunks = @[zip(content)];
        if (!download(hash, NO)) {
            call(^{ [module installUpdate:package(hash) installMode:CodePushInstallModeOnNextRestart minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError]; });
        }
        CHECK(![runningBundle() isEqualToString:@"evil"], @"The bundle in %@ runs", folder);
    }
}

// The server names the hash, and the hash is the folder. It must not point into an installed update.
TEST(hashThatIsAPathIsRefused)
{
    begin(YES);
    NSString *inside = [installed stringByAppendingPathComponent:@"CodePush"];
    checkRefused(@"zip", zip(@{ @"main.jsbundle": @"evil" }), inside);
    for (NSString *hash in @[inside, @"..", @"", [OtherHash uppercaseString]]) {
        checkRefused(hash, utf8(@"evil"), hash);
    }
}

TEST(linkInAnUpdateIsRefused)
{
    begin(YES);
    Files *content = sign(update(@"new"), ourKey());
    NSString *hash = hashOf(update(@"new"));
    NSArray *chain = @[@[@"a", @"b/.."], @[@"b", @"."]];
    NSString *target = [NSString stringWithFormat:@"a/%@/%@", installed, Bundle];
    checkRefused(@"links through one another", zipWithLinks(chain, with(content, @{ target: @"evil" })), hash);
    checkRefused(@"links to codepush.json", zipWithLinks(chain, with(content, @{ @"a/codepush.json": @"{}" })), hash);
    checkRefused(@"link that the hash leaves out", zipWithLinks(@[@[@"__MACOSX/l", @"x"]], content), hash);
}

TEST(entryOutsideTheFolderDoesNotTouchTheInstalledUpdate)
{
    begin(YES);
    NSString *outside = [NSString stringWithFormat:@"../%@/%@", installed, Bundle];
    checkRefused(@"entry", zip(with(sign(update(@"new"), ourKey()), @{ outside: @"evil" })), hashOf(update(@"new")));
}

// CodePushVerifyUpdateHash accepts these updates in an app without a key. It says nothing about who made them.
TEST(hashOptionDoesNotReplaceTheSignature)
{
    begin(YES);
    setOption(@YES);
    Files *content = update(@"new");
    checkRefused(@"plain bundle", utf8(@"evil"), hexHash(@"evil"));
    checkRefused(@"unsigned", zip(content), hashOf(content));
    checkRefused(@"signed with another key", zip(sign(content, newKey())), hashOf(content));
    checkAccepted(@"signed", zip(sign(content, ourKey())), hashOf(content));
}

// The refusal is an error for JavaScript. It must not stop the app, also not at the next try.
TEST(updateWithoutAHashIsRefused)
{
    begin(YES);
    NSMutableDictionary *withoutHash = [package(OtherHash) mutableCopy];
    [withoutHash removeObjectForKey:@"packageHash"];
    NSMutableDictionary *withNull = [package(OtherHash) mutableCopy];
    withNull[@"packageHash"] = NSNull.null;
    for (NSDictionary *package in @[withoutHash, withNull, withoutHash, withNull]) {
        __block NSError *result;
        call(^{
            [module downloadUpdate:package notifyProgress:NO resolver:ignoreResult
                          rejecter:^(NSString *code, NSString *message, NSError *error) { result = error; }];
        });
        CHECK([CodePushErrorUtils isCodePushError:result], @"Error: %@", result);
    }
    NSArray *failed = [NSUserDefaults.standardUserDefaults arrayForKey:@"CODE_PUSH_FAILED_UPDATES"];
    CHECK(failed.count == 0, @"There is nothing to remember it by: %@", failed);
    CHECK(![NSUserDefaults.standardUserDefaults objectForKey:@"CODE_PUSH_UNREPORTED_ROLLBACKS"], @"There is nothing to report");
}

#pragma mark - What a refused update leaves

// A folder with app.json counts as an update, for example as the target of a rollback.
TEST(refusedUpdateLeavesNoMetadataOfItsOwn)
{
    Files *content = @{ @"evil.js": @"evil", @"app.json": @"{\"bundlePath\":\"evil.js\"}" };
    begin(YES);
    checkRefused(@"with a key", zip(content), OtherHash);
    begin(NO);
    serverChunks = @[zip(content)];
    CHECK(download(OtherHash, NO), @"Accepted without a bundle");
    CHECK(![NSFileManager.defaultManager fileExistsAtPath:file([OtherHash stringByAppendingPathComponent:@"app.json"])], @"app.json is there");
}

static NSMutableDictionary *seen;

static BOOL lookAtTheDisk(id self, SEL command, NSString *folder, NSString *hash, NSString *key, NSError **error)
{
    for (NSString *path in @[Bundle, @"app.json"]) {
        seen[path] = @([NSFileManager.defaultManager fileExistsAtPath:[folder stringByAppendingPathComponent:path]]);
    }
    return NO;
}

// Nobody cleans up when the app ends in the middle of the check.
TEST(noMetadataDuringTheCheck)
{
    method_setImplementation(class_getClassMethod(CodePushUpdateUtils.class, @selector(verifyUpdateSignatureFor:expectedHash:withPublicKey:error:)), (IMP)lookAtTheDisk);
    Files *content = sign(update(@"new"), ourKey());
    for (Files *body in @[with(content, @{ @"app.json": @"{}" }), diff(content, @"{\"deletedFiles\":[\"CodePush/assets/old.png\"]}")]) {
        begin(YES);
        seen = [NSMutableDictionary new];
        checkRefused(@"update", zip(body), hashOf(update(@"new")));
        CHECK([seen isEqual:(@{ Bundle: @YES, @"app.json": @NO })], @"During the check: %@", seen);
    }
}

static NSDictionary *failedUpdate(NSString *hash);

TEST(updateWithAnEmptyBundleIsRefused)
{
    Files *content = with(update(@"new"), @{ Bundle: @"" });
    begin(NO);
    checkRefused(@"without a key", zip(content), hashOf(content));
    CHECK([failedUpdate(hashOf(content))[@"reason"] isEqual:@"not_a_package"], @"%@", failedUpdate(hashOf(content)));
    begin(YES);
    checkRefused(@"with a key", zip(sign(content, ourKey())), hashOf(content));
    CHECK([failedUpdate(hashOf(content))[@"reason"] isEqual:@"not_a_package"], @"%@", failedUpdate(hashOf(content)));
}

// Calls the block when the n-th folder is made whose path has the text in it.
static void atTheFolder(int n, NSString *text, dispatch_block_t change, dispatch_block_t download)
{
    SEL selector = @selector(createDirectoryAtPath:withIntermediateDirectories:attributes:error:);
    Method method = class_getInstanceMethod(NSFileManager.class, selector);
    BOOL (*original)(id, SEL, NSString *, BOOL, id, NSError **) = (void *)method_getImplementation(method);
    __block int folders = 0;
    method_setImplementation(method, imp_implementationWithBlock(^BOOL(NSFileManager *self, NSString *path, BOOL intermediates, id attributes, NSError **error) {
        if ([path containsString:text] && ++folders == n) {
            change();
        }
        return original(self, selector, path, intermediates, attributes, error);
    }));
    download();
    method_setImplementation(method, (IMP)original);
    CHECK(folders >= n, @"Only %d folders", folders);
}

static Files *updateWithEightFolders(void)
{
    NSMutableDictionary *images = [NSMutableDictionary dictionary];
    for (int i = 0; i < 8; i++) {
        images[[NSString stringWithFormat:@"CodePush/assets/%d/%d.png", i, i]] = @"image";
    }
    return with(update(@"new"), images);
}

// Native code of the app can call clearUpdates, or remove the files itself, at any time. The unzip makes the folder again and goes on.
TEST(updateIsNotInstalledWhenItsFilesAreRemovedDuringTheUnzip)
{
    Files *content = updateWithEightFolders();
    NSString *hash = hashOf(content);
    for (int i = 0; i < 24; i++) {
        BOOL hasKey = i & 1, isClear = i / 2 % 3 == 1, isOneFolder = i / 2 % 3 == 2;
        begin(hasKey);
        serverChunks = @[zip(hasKey ? sign(content, ourKey()) : content)];
        atTheFolder(2 + i / 6, @"/unzipped", ^{
            if (isClear) {
                [CodePush clearUpdates];
                return;
            }
            for (NSString *name in [NSFileManager.defaultManager contentsOfDirectoryAtPath:file(@"new-update") error:nil]) {
                NSString *folder = [@"new-update" stringByAppendingPathComponent:name];
                [NSFileManager.defaultManager removeItemAtPath:file(isOneFolder ? [folder stringByAppendingPathComponent:@"unzipped"] : folder) error:nil];
            }
        }, ^{
            NSError *error = download(hash, NO);
            CHECK(error, @"%d: accepted", i);
            CHECK(![CodePush isFailedHash:hash], @"%d: on the failed list", i);
            CHECK(!exists(hash) && !exists(isClear ? @"" : @"new-update"), @"%d: files are left", i);
        });
        checkAccepted([NSString stringWithFormat:@"%d, the next try", i], serverChunks[0], hash);
        call(^{ [CodePush clearUpdates]; });
    }
}

// The files are complete and then gone, so the checks find an update without a bundle.
TEST(updateIsNotBlockedWhenItsFilesAreRemovedBeforeTheChecks)
{
    SEL selector = @selector(findMainBundleInFolder:expectedFileName:error:);
    Method method = class_getClassMethod(CodePushUpdateUtils.class, selector);
    for (NSNumber *hasKey in @[@NO, @YES]) {
        begin(hasKey.boolValue);
        Files *content = update(@"new");
        NSString *hash = hashOf(content);
        serverChunks = @[zip(hasKey.boolValue ? sign(content, ourKey()) : content)];
        NSString *(*original)(id, SEL, NSString *, NSString *, NSError **) = (void *)method_getImplementation(method);
        method_setImplementation(method, imp_implementationWithBlock(^NSString *(id self, NSString *folder, NSString *name, NSError **error) {
            [CodePush clearUpdates];
            return nil; // What it finds, when the folder goes away while it looks.
        }));
        NSError *error = download(hash, NO);
        method_setImplementation(method, (IMP)original);
        CHECK(error && ![CodePushErrorUtils isCodePushError:error], @"Key %@: %@", hasKey, error);
        CHECK(![CodePush isFailedHash:hash], @"Key %@: on the failed list", hasKey);
        checkAccepted([NSString stringWithFormat:@"Key %@, the next try", hasKey], serverChunks[0], hash);
    }
}

// To remove a folder takes time. It can be half done when the last files of the update arrive there.
TEST(updateIsNotInstalledWhenItsFilesAreRemovedDuringTheCopy)
{
    begin(NO);
    Files *content = updateWithEightFolders();
    NSString *hash = hashOf(content);
    serverChunks = @[zip(content)];
    __block BOOL isRemoved = NO;
    atTheFolder(4, @"/update/CodePush/assets/", ^{
        for (NSString *name in [NSFileManager.defaultManager contentsOfDirectoryAtPath:file(@"new-update") error:nil]) {
            NSString *folder = [file(@"new-update") stringByAppendingPathComponent:name];
            for (NSString *path in [NSFileManager.defaultManager enumeratorAtPath:folder]) {
                if ([path containsString:@"assets/"] && [path hasSuffix:@".png"] && ![path hasPrefix:@"unzipped"] && !isRemoved) {
                    isRemoved = [NSFileManager.defaultManager removeItemAtPath:[folder stringByAppendingPathComponent:path] error:nil];
                }
            }
            [NSFileManager.defaultManager removeItemAtPath:[folder stringByAppendingPathComponent:@"in-use"] error:nil];
        }
    }, ^{
        NSError *error = download(hash, NO);
        CHECK(isRemoved, @"No file was removed");
        CHECK(error, @"An update with a file missing was accepted");
        CHECK(!exists(hash), @"An update with a file missing is on the disk");
        CHECK(![CodePush isFailedHash:hash], @"On the failed list");
    });
    checkAccepted(@"The next try", serverChunks[0], hash);
}

// Otherwise a download could write into a folder that is half gone, and the removal would stop there.
TEST(clearUpdatesTakesAllFilesAwayAtOnce)
{
    begin(NO);
    Method method = class_getInstanceMethod(NSFileManager.class, @selector(removeItemAtPath:error:));
    BOOL (*original)(id, SEL, NSString *, NSError **) = (void *)method_getImplementation(method);
    __block int removals = 0;
    method_setImplementation(method, imp_implementationWithBlock(^BOOL(id self, NSString *path, NSError **error) {
        removals++;
        CHECK(!exists(@""), @"The updates are still there when %@ is removed", path.lastPathComponent);
        return original(self, @selector(removeItemAtPath:error:), path, error);
    }));
    [CodePush clearUpdates];
    method_setImplementation(method, (IMP)original);
    CHECK(removals == 1, @"%d removals", removals);
}

// Mostly there is no free space, so the update can install later.
TEST(updateThatCannotBeUnzippedIsNotAFailedUpdate)
{
    begin(YES);
    // The second header of a file is damaged, so there is one file on the disk when it stops.
    NSMutableData *body = [zip(sign(update(@"new"), ourKey())) mutableCopy];
    NSRange second = [body rangeOfData:utf8(@"PK\x03\x04") options:0 range:NSMakeRange(4, body.length - 4)];
    [body replaceBytesInRange:second withBytes:"XXXX"];
    checkDamaged(@"damaged zip", body, hashOf(update(@"new")));
}

TEST(refusedUpdateDoesNotChangeTheWaitingUpdate)
{
    if (launchNumber() == 0) {
        begin(YES);
        install(@"waiting", CodePushInstallModeOnNextRestart);
        NSDictionary *record = pendingUpdate(), *before = disk();
        serverChunks = @[zip(update(@"new"))];
        CHECK(download(hashOf(update(@"new")), NO), @"The unsigned update was accepted");
        CHECK([pendingUpdate() isEqual:record], @"Pending: %@", pendingUpdate());
        CHECK([disk() isEqual:before], @"The disk changed");
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        CHECK([runningBundle() isEqualToString:@"waiting"], @"Runs %@", runningBundle());
        launchAgain(UIApplicationStateActive);
    }
    CHECK([runningBundle() isEqualToString:@"installed"], @"After the crash runs %@", runningBundle());
    CHECK([CodePush isFailedHash:@"waiting"], @"The crash does not count as failed");
    CHECK([CodePush isFailedHash:hashOf(update(@"new"))], @"The refusal does not count as failed");
}

// An update with a valid signature that cannot be installed is not a failed update.
TEST(signedUpdateThatCannotBeInstalledBringsTheWaitingUpdateBack)
{
    begin(YES);
    install(@"waiting", CodePushInstallModeOnNextRestart);
    NSDictionary *record = pendingUpdate();
    NSString *hash = hashOf(update(@"new"));
    serverChunks = @[zip(sign(update(@"new"), ourKey()))];
    NSError *error = download(hash, NO);
    CHECK(!error, @"The signed update was refused: %@", error);
    failInstallPackage();
    call(^{ [module installUpdate:package(hash) installMode:CodePushInstallModeOnNextRestart minimumBackgroundDuration:0 resolver:ignoreResult rejecter:ignoreError]; });
    CHECK([pendingUpdate() isEqual:record], @"Pending: %@", pendingUpdate());
    CHECK([runningBundle() isEqualToString:@"waiting"], @"Runs %@", runningBundle());
    CHECK(![CodePush isFailedHash:hash], @"The update counts as failed");
}

#pragma mark - Manifest of a diff update

TEST(diffCannotDeleteOutsideItsOwnFolder)
{
    for (NSNumber *hasKey in @[@YES, @NO]) {
        begin(hasKey.boolValue);
        for (id name in @[[NSString stringWithFormat:@"../%@/app.json", installed], [@"CodePush/../../" stringByAppendingString:installed], @"../codepush.json", @"", @5]) {
            NSString *manifest = json(@{ @"deletedFiles": @[@"CodePush/assets/old.png", name] });
            checkRefused([name description], zip(diff(sign(update(@"new"), ourKey()), manifest)), hashOf(update(@"new")));
        }
    }
}

TEST(diffCannotDeleteThroughALink)
{
    begin(NO);
    NSString *outside = [[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:@"other"];
    [NSFileManager.defaultManager createDirectoryAtPath:outside withIntermediateDirectories:YES attributes:nil error:nil];
    [@"x" writeToFile:[outside stringByAppendingPathComponent:@"file"] atomically:YES encoding:NSUTF8StringEncoding error:nil];
    [NSFileManager.defaultManager createSymbolicLinkAtPath:file([installed stringByAppendingPathComponent:@"CodePush/link"]) withDestinationPath:@"../../../other" error:nil];
    checkRefused(@"link", zip(diff(update(@"new"), @"{\"deletedFiles\":[\"CodePush/link/file\"]}")), hashOf(update(@"new")));
}

// The manifest is not signed. An exception here would stop an app at every start.
TEST(manifestOfAWrongTypeIsRefused)
{
    for (NSNumber *hasKey in @[@YES, @NO]) {
        begin(hasKey.boolValue);
        for (NSString *manifest in @[@"{\"deletedFiles\":null}", @"{\"deletedFiles\":5}", @"{\"deletedFiles\":\"a\"}", @"{\"deletedFiles\":{\"a\":1}}", @"[]", @"[\"a\"]"]) {
            checkRefused([NSString stringWithFormat:@"'%@', key %@", manifest, hasKey], zip(diff(sign(update(@"new"), ourKey()), manifest)), hashOf(update(@"new")));
        }
    }
}

// A damaged download can pass the unzip. A single value counts as damaged too, because NSJSONSerialization does not read it.
TEST(manifestThatCannotBeReadIsNotAFailedUpdate)
{
    for (NSNumber *hasKey in @[@YES, @NO]) {
        begin(hasKey.boolValue);
        for (NSString *manifest in @[@"", @"{", @"{\"deletedFiles\":[\"Code\0\0\0\0", @"null", @"5", @"\"a\""]) {
            checkDamaged([NSString stringWithFormat:@"'%@', key %@", manifest, hasKey], zip(diff(sign(update(@"new"), ourKey()), manifest)), hashOf(update(@"new")));
        }
    }
}

#pragma mark - Update with only the changed files

// The changed files fit to "second", which starts the download and goes away before the files are there.
TEST(changedFilesThatArriveAfterARollbackDoNotBlockTheUpdate)
{
    begin(NO);
    install(@"second", CodePushInstallModeOnNextRestart);
    [CodePush registerStartOfPendingUpdate];
    Files *changedFiles = diff(update(@"new"), @"{\"deletedFiles\":[\"app.jsbundle\"]}");
    NSString *hash = hashOf(update(@"new"));
    serverChunks = @[zip(changedFiles)];

    HeldDownload *held = [HeldDownload of:hash path:@"/held"];
    [CodePush rollbackPackage];
    NSDictionary *before = disk();
    [held end:@selector(finish)];
    CHECK(held.error, @"The changed files were put on top of another version");
    CHECK(![CodePush isFailedHash:hash], @"The good update is on the failed list");
    NSMutableDictionary *after = [disk() mutableCopy];
    [after removeObjectsForKeys:before.allKeys];
    CHECK(after.count == 0, @"Left on the disk: %@", after.allKeys);

    NSError *error = download(hash, NO);
    CHECK([CodePush isFailedHash:hash] && error, @"Changed files that do not fit must still be refused");
}

TEST(changedFilesThatArriveWithoutARestartAreAccepted)
{
    begin(NO);
    install(@"second", CodePushInstallModeOnNextRestart);
    serverChunks = @[zip(diff(update(@"new"), @"{\"deletedFiles\":[\"app.jsbundle\"]}"))];
    HeldDownload *held = [HeldDownload of:hashOf(update(@"new")) path:@"/held"];
    [held end:@selector(finish)];
    CHECK(!held.error, @"%@", held.error);
}

#pragma mark - Files of a refused update

static BOOL isOnDisk(NSString *name)
{
    return [NSFileManager.defaultManager fileExistsAtPath:file(name)];
}

TEST(refusedUpdateWithoutAKeyLeavesNothing)
{
    begin(NO);
    setOption(@YES);
    checkRefused(@"zip with another hash", zip(update(@"new")), OtherHash);
    checkRefused(@"file with another hash", utf8(@"new"), OtherHash);
    checkRefused(@"changed files with another hash", zip(diff(update(@"new"), @"{}")), OtherHash);
    checkRefused(@"zip without a bundle", zip(@{ @"readme": @"x" }), OtherHash);
}

// Versions before 9.1.0 left the folder there. The list of failed updates has its name.
TEST(filesThatAnEarlierVersionLeftOfARefusedUpdateAreRemoved)
{
    if (launchNumber() == 0) {
        begin(NO);
        for (NSString *name in @[OtherHash, @"downloaded"]) {
            writeFile([name stringByAppendingPathComponent:@"CodePush/main.jsbundle"], @"x");
        }
        [CodePush saveFailedUpdate:package(OtherHash) failureReason:@"crashed"];
        [CodePush saveFailedUpdate:package(@"..") failureReason:@"crashed"];
        launchAgain(UIApplicationStateActive);
    }
    CHECK(!isOnDisk(OtherHash), @"The refused update is still there");
    CHECK(isOnDisk(@"downloaded") && isOnDisk(installed ?: @"codepush.json"), @"Too much was removed");
}

// With rollbackRetryOptions an update can run although it is on the list.
TEST(failedUpdateThatIsInstalledAgainKeepsItsFiles)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        confirm();
        install(@"second", CodePushInstallModeOnNextRestart);
        [CodePush saveFailedUpdate:package(@"first") failureReason:@"crashed"];
        [CodePush saveFailedUpdate:package(@"second") failureReason:@"crashed"];
        launchAgain(UIApplicationStateActive);
    }
    CHECK(isOnDisk(@"first/app.jsbundle"), @"The update to go back to is gone");
    CHECK([runningBundle() isEqualToString:@"second"], @"Runs %@", runningBundle());
}

// Before the first unlock of the phone nobody knows which update is installed.
TEST(nothingIsRemovedWhenTheStatusFileCannotBeRead)
{
    if (launchNumber() == 0) {
        install(@"first", CodePushInstallModeOnNextRestart);
        [CodePush saveFailedUpdate:package(@"first") failureReason:@"crashed"];
        [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0 } ofItemAtPath:file(@"codepush.json") error:nil];
        launchAgain(UIApplicationStateActive);
    }
    [NSFileManager.defaultManager setAttributes:@{ NSFilePosixPermissions: @0644 } ofItemAtPath:file(@"codepush.json") error:nil];
    CHECK([runningBundle() isEqualToString:@"first"], @"Runs %@", runningBundle());
}

#pragma mark - Why an update failed

static NSDictionary *failedUpdate(NSString *hash)
{
    __block NSDictionary *answer = @{ @"reason": @"the method did not answer" };
    call(^{ [module getFailedUpdate:hash resolve:^(id result) { answer = result; } reject:ignoreError]; });
    return answer;
}

static BOOL canClear(NSString *hash)
{
    __block id answer;
    call(^{ [module clearFailedUpdate:hash resolve:^(id result) { answer = result; } reject:ignoreError]; });
    CHECK([answer isKindOfClass:NSNumber.class], @"The answer is %@", answer);
    return [answer boolValue];
}

static void checkReason(NSString *reason, NSData *body, NSString *hash)
{
    checkRefused(reason, body, hash);
    NSDictionary *failure = failedUpdate(hash);
    CHECK([failure[@"reason"] isEqual:reason], @"%@ instead of %@", failure, reason);
    CHECK(failure.count == 3 && [failure[@"time"] doubleValue] > 1e12, @"Answer: %@", failure);
    BOOL isSignature = [reason hasPrefix:@"signature"];
    CHECK(canClear(hash) == !isSignature && [CodePush isFailedHash:hash] == isSignature, @"%@ after the try to clear it: %@", reason, failedUpdate(hash));
}

TEST(phoneKeepsTheReasonOfARefusalWithAKey)
{
    begin(YES);
    Files *content = update(@"new");
    checkReason(@"signature_missing", zip(content), hashOf(content));
    checkReason(@"signature_missing", utf8(@"new"), OtherHash);
    checkReason(@"signature_missing", zip(sign(content, ourKey())), @"not-a-content-hash");
    checkReason(@"signature_wrong", zip(sign(content, newKey())), hashOf(content));
    checkReason(@"signature_wrong", zip(with(content, @{ Signature: @"rubbish" })), hashOf(content));
    checkReason(@"hash_wrong", zip(sign(content, ourKey())), OtherHash);
    checkReason(@"not_a_package", zipWithLinks(@[@[@"CodePush/link", @"/"]], sign(content, ourKey())), hashOf(content));
}

TEST(phoneKeepsTheReasonOfARefusalWithoutAKey)
{
    begin(NO);
    setOption(@YES);
    checkReason(@"hash_wrong", zip(update(@"new")), OtherHash);
    checkReason(@"hash_wrong", utf8(@"new"), OtherHash);
    checkReason(@"not_a_package", zip(@{ @"readme": @"x" }), OtherHash);
    checkReason(@"not_a_package", zip(diff(update(@"new"), @"[]")), OtherHash);
}

#pragma mark - The report of a refused update

// The same as on Android: the next start reports it like a rollback, and one phone reports it once.
static void checkReportOfRefusal(NSString *reason, BOOL hasKey, NSData *body, NSString *hash)
{
    if (launchNumber() == 0) {
        reportArrives(nextReport()); // The report of the store version.
        begin(hasKey);
        checkRefused(reason, body, hash);
        launchAgain(UIApplicationStateActive);
    }

    if (launchNumber() < 3) {
        NSDictionary *report = nextReport();
        CHECK([failedHash(report) isEqualToString:hash], @"Launch %d: %@", launchNumber(), report);
        CHECK([report[@"package"][@"failedReason"] isEqual:reason], @"Report: %@", report);
        CHECK([report[@"package"][@"label"] isEqual:@"v1"] && [report[@"package"][@"deploymentKey"] isEqual:@"key"] && [report[@"package"][@"appVersion"] isEqual:@"1.0.0"], @"Report: %@", report);
        CHECK(!nextReport(), @"Reported again while the first report is on its way");
        if (launchNumber() == 1) {
            // The app ends before the server answers.
            launchAgain(UIApplicationStateActive);
        }

        reportFails(report); // Offline.
        report = nextReport(); // When the app becomes active again.
        CHECK([failedHash(report) isEqualToString:hash], @"Not tried again: %@", report);
        reportArrives(report);
        CHECK(!nextReport(), @"Reported again after it arrived");
        CHECK(rollbackCount() == 0, @"A refusal is not a rollback for rollbackRetryOptions");

        // With ignoreFailedUpdates: false it comes again.
        begin(hasKey);
        serverChunks = @[body];
        CHECK(download(hash, NO) && [failedUpdate(hash)[@"count"] isEqual:@2], @"%@", failedUpdate(hash));
        launchAgain(UIApplicationStateActive);
    }
    CHECK(!nextReport(), @"Reported again after the second refusal");
}

TEST(updateWithoutASignatureIsReported)
{
    checkReportOfRefusal(@"signature_missing", YES, zip(update(@"new")), hashOf(update(@"new")));
}

TEST(updateWithAWrongSignatureIsReported)
{
    checkReportOfRefusal(@"signature_wrong", YES, zip(sign(update(@"new"), newKey())), hashOf(update(@"new")));
}

TEST(updateWithAWrongHashIsReported)
{
    checkReportOfRefusal(@"hash_wrong", YES, zip(sign(update(@"new"), ourKey())), OtherHash);
}

TEST(updateWithoutABundleIsReported)
{
    checkReportOfRefusal(@"not_a_package", NO, zip(@{ @"readme": @"x" }), OtherHash);
}

TEST(refusalAfterClearFailedUpdateIsReportedAgain)
{
    begin(NO);
    NSData *body = zip(@{ @"readme": @"x" });
    for (int i = 0; i < 2; i++) {
        serverChunks = @[body];
        CHECK(download(OtherHash, NO), @"Accepted");
        NSDictionary *report = nextReport();
        CHECK([failedHash(report) isEqualToString:OtherHash], @"Refusal %d: %@", i, report);
        reportArrives(report);
        CHECK(canClear(OtherHash), @"Still on the list");
    }
}

TEST(downloadThatBreaksIsNotReported)
{
    begin(YES);
    NSString *hash = hashOf(update(@"new"));
    NSData *body = zip(sign(update(@"new"), ourKey()));
    checkDamaged(@"cut", [body subdataWithRange:NSMakeRange(0, body.length / 2)], hash);
    serverStatus = 500;
    checkDamaged(@"error of the server", body, hash);
    CHECK(!failedHash(nextReport()), @"Reported");
}

TEST(reasonIsInTheLogOfTheNextStart)
{
    NSString *hash = hashOf(update(@"new"));
    if (launchNumber() == 0) {
        begin(YES);
        checkRefused(@"unsigned", zip(update(@"new")), hash);
        launchAgain(UIApplicationStateActive);
    }
    __block id isFailed;
    NSString *log = logOf(^{ call(^{ [module isFailedUpdate:hash resolve:^(id result) { isFailed = result; } reject:ignoreError]; }); });
    CHECK([isFailed isEqual:@YES], @"The answer for JavaScript is %@", isFailed);
    CHECK([log containsString:@"refused"] && [log containsString:@"no signature"], @"Log: %@", log);
}

// The reason of a rollback, after the first start of the update ended in "end".
static void checkReasonOfRollback(NSString *reason, void (^end)(void))
{
    if (launchNumber() == 0) {
        install(@"update", CodePushInstallModeOnNextRestart);
        launchAgain(UIApplicationStateActive);
    }
    if (launchNumber() == 1) {
        end();
        launchAgain(UIApplicationStateActive);
    }
    CHECK([CodePush isFailedHash:@"update"] && [failedUpdate(@"update")[@"reason"] isEqual:reason], @"%@ instead of %@", failedUpdate(@"update"), reason);
    NSString *log = logOf(^{ call(^{ [module isFailedUpdate:@"update" resolve:ignoreResult reject:ignoreError]; }); });
    CHECK([log containsString:@"rolled back"] && ![log containsString:@"refused"], @"Log: %@", log);
    CHECK(canClear(@"update") && ![CodePush isFailedHash:@"update"] && !failedUpdate(@"update"), @"It is still on the list");
}

TEST(updateWithAFatalErrorCrashed)
{
    checkReasonOfRollback(@"crashed", ^{ failInJavaScript(RCTLogLevelFatal); });
}

TEST(updateWithAHandledFatalErrorCrashed)
{
    checkReasonOfRollback(@"crashed", ^{ RCTSetFatalHandler(^(NSError *error) {}); failInJavaScript(RCTLogLevelFatal); });
}

TEST(updateThatEndedWithoutAnErrorDidNotStart)
{
    checkReasonOfRollback(@"no_start", ^{});
}

TEST(entryOfAnEarlierVersionHasNoReason)
{
    begin(NO);
    [NSUserDefaults.standardUserDefaults setObject:@[package(@"old")] forKey:@"CODE_PUSH_FAILED_UPDATES"];
    CHECK([CodePush isFailedHash:@"old"], @"The update is no longer blocked");
    NSDictionary *expected = @{ @"reason": NSNull.null, @"time": NSNull.null, @"count": @1 };
    CHECK([failedUpdate(@"old") isEqual:expected], @"Answer: %@", failedUpdate(@"old"));
    CHECK(!failedUpdate(@"unknown") && !failedUpdate(nil), @"There is an answer for an update that did not fail");
    CHECK(!canClear(@"unknown") && !canClear(nil), @"An update that did not fail was cleared");
    [CodePush saveFailedUpdate:package(@"old") failureReason:@"crashed"];
    CHECK([failedUpdate(@"old")[@"count"] isEqual:@2], @"Answer: %@", failedUpdate(@"old"));
}

TEST(updateThatIsOnTheListTwiceCanBeCleared)
{
    begin(NO);
    NSMutableDictionary *second = [package(@"old") mutableCopy];
    second[@"label"] = @"v2";
    [NSUserDefaults.standardUserDefaults setObject:@[@"onlyAHash", package(@"old"), package(@"other"), second] forKey:@"CODE_PUSH_FAILED_UPDATES"];
    CHECK(canClear(@"old") && ![CodePush isFailedHash:@"old"], @"It is still blocked");
    CHECK([CodePush isFailedHash:@"other"], @"Another update is off the list");
}

// An update can be loaded again, see rollbackRetryOptions in JavaScript. The last end counts.
TEST(lastReasonCounts)
{
    begin(NO);
    setOption(@YES);
    [CodePush saveFailedUpdate:with(package(OtherHash), @{ @"failureReason": @"from the server", @"failureCount": @7 }) failureReason:@"crashed"];
    CHECK([failedUpdate(OtherHash)[@"reason"] isEqual:@"crashed"] && [failedUpdate(OtherHash)[@"count"] isEqual:@1], @"After the rollback: %@", failedUpdate(OtherHash));
    serverChunks = @[utf8(@"new")];
    CHECK(download(OtherHash, NO), @"Accepted");
    CHECK([failedUpdate(OtherHash)[@"reason"] isEqual:@"hash_wrong"] && [failedUpdate(OtherHash)[@"count"] isEqual:@2], @"After the refusal: %@", failedUpdate(OtherHash));
    CHECK([NSUserDefaults.standardUserDefaults arrayForKey:@"CODE_PUSH_FAILED_UPDATES"].count == 1, @"It is on the list twice");
}
