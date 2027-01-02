#import "CodePush.h"
#include <CommonCrypto/CommonDigest.h>
#import <Security/Security.h>

@implementation CodePushUpdateUtils

NSString * const AssetsFolderName = @"assets";
NSString * const BinaryHashKey = @"CodePushBinaryHash";
NSString * const ManifestFolderPrefix = @"CodePush";
NSString * const BundleJWTFile = @".codepushrelease";

/*
 Ignore list for hashing
 */
NSString * const IgnoreMacOSX= @"__MACOSX/";
NSString * const IgnoreDSStore = @".DS_Store";
NSString * const IgnoreCodePushMetadata = @".codepushrelease";

+ (BOOL)isHashIgnoredFor:(NSString *) relativePath
{
    return [relativePath hasPrefix:IgnoreMacOSX]
    || [relativePath isEqualToString:IgnoreDSStore]
    || [relativePath hasSuffix:[NSString stringWithFormat:@"/%@", IgnoreDSStore]]
    || [relativePath isEqualToString:IgnoreCodePushMetadata]
    || [relativePath hasSuffix:[NSString stringWithFormat:@"/%@", IgnoreCodePushMetadata]];
}

+ (BOOL)isContentHash:(NSString *)packageHash
{
    return [packageHash isKindOfClass:[NSString class]]
        && packageHash.length == CC_SHA256_DIGEST_LENGTH * 2
        && [packageHash rangeOfCharacterFromSet:[[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"] invertedSet]].location == NSNotFound;
}

+ (BOOL)isFileName:(id)fileName insideFolder:(NSString *)folderPath
{
    if (![fileName isKindOfClass:[NSString class]]) {
        return NO;
    }
    NSMutableArray *names = [[fileName pathComponents] mutableCopy];
    [names removeObjectsInArray:@[@"/", @"."]];
    if (names.count == 0 || [names containsObject:@".."]) {
        return NO;
    }

    // A folder in the path can be a link that leads out of the update.
    char folder[PATH_MAX], parent[PATH_MAX];
    NSString *parentPath = [[folderPath stringByAppendingPathComponent:fileName] stringByDeletingLastPathComponent];
    if (!realpath(folderPath.fileSystemRepresentation, folder)) {
        return NO;
    }
    if (!realpath(parentPath.fileSystemRepresentation, parent)) {
        // The parent does not exist, so there is nothing to delete.
        return YES;
    }
    return [[NSString stringWithFormat:@"%s/", parent] hasPrefix:[NSString stringWithFormat:@"%s/", folder]];
}

// The hash leaves some files and folders out, so the signature says nothing about a bundle in there.
+ (BOOL)isBundleSigned:(NSString *)relativeBundlePath
{
    for (NSString *name in relativeBundlePath.pathComponents) {
        if ([self isHashIgnoredFor:name] || [self isHashIgnoredFor:[name stringByAppendingString:@"/"]]) {
            return NO;
        }
    }
    return YES;
}

+ (BOOL)addContentsOfFolderToManifest:(NSString *)folderPath
                           pathPrefix:(NSString *)pathPrefix
                             manifest:(NSMutableArray *)manifest
                                error:(NSError **)error
{
    NSArray *folderFiles = [[NSFileManager defaultManager]
                            contentsOfDirectoryAtPath:folderPath
                            error:error];
    if (!folderFiles) {
        return NO;
    }
    
    for (NSString *fileName in folderFiles) {

        NSString *fullFilePath = [folderPath stringByAppendingPathComponent:fileName];
        NSString *relativePath = [pathPrefix stringByAppendingPathComponent:fileName];
        
        if([self isHashIgnoredFor:relativePath]){
            continue;
        }
        
        BOOL isDir = NO;
        if ([[NSFileManager defaultManager] fileExistsAtPath:fullFilePath
                                                 isDirectory:&isDir] && isDir) {
            BOOL result = [self addContentsOfFolderToManifest:fullFilePath
                                                   pathPrefix:relativePath
                                                     manifest:manifest
                                                        error:error];
            if (!result) {
                return NO;
            }
        } else {
            // Otherwise all files stay in memory until the end.
            @autoreleasepool {
                NSData *fileContents = [NSData dataWithContentsOfFile:fullFilePath];
                NSString *fileContentsHash = [self computeHashForData:fileContents];
                [manifest addObject:[[relativePath stringByAppendingString:@":"] stringByAppendingString:fileContentsHash]];
            }
        }
    }
 
    return YES;
}

+ (void)addFileToManifest:(NSURL *)fileURL
                 manifest:(NSMutableArray *)manifest
{
    if ([[NSFileManager defaultManager] fileExistsAtPath:[fileURL path]]) {
        NSData *fileContents = [NSData dataWithContentsOfURL:fileURL];
        NSString *fileContentsHash = [self computeHashForData:fileContents];
        [manifest addObject:[NSString stringWithFormat:@"%@/%@:%@", [self manifestFolderPrefix], [fileURL lastPathComponent], fileContentsHash]];
    }
}

+ (NSString *)computeFinalHashFromManifest:(NSMutableArray *)manifest
                                     error:(NSError **)error
{
    //sort manifest strings to make sure, that they are completely equal with manifest strings has been generated in cli!
    // The CLI sorts by character code.
    NSArray *sortedManifest = [manifest sortedArrayUsingComparator:^NSComparisonResult(NSString *first, NSString *second) {
        return [first compare:second options:NSLiteralSearch];
    }];
    NSData *manifestData = [NSJSONSerialization dataWithJSONObject:sortedManifest
                                                           options:kNilOptions
                                                             error:error];
    if (!manifestData) {
        return nil;
    }
    
    NSString *manifestString = [[NSString alloc] initWithData:manifestData
                                                     encoding:NSUTF8StringEncoding];
    // The JSON serialization turns path separators into "\/", e.g. "CodePush\/assets\/image.png"
    manifestString = [manifestString stringByReplacingOccurrencesOfString:@"\\/"
                                                               withString:@"/"];
    return [self computeHashForData:[NSData dataWithBytes:manifestString.UTF8String length:[manifestString lengthOfBytesUsingEncoding:NSUTF8StringEncoding]]];
}

+ (NSString *)computeHashForData:(NSData *)inputData
{
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(inputData.bytes, (CC_LONG)inputData.length, digest);
    NSMutableString* inputHash = [NSMutableString stringWithCapacity:CC_SHA256_DIGEST_LENGTH * 2];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        [inputHash appendFormat:@"%02x", digest[i]];
    }
    
    return inputHash;
}

+ (BOOL)copyEntriesInFolder:(NSString *)sourceFolder
                 destFolder:(NSString *)destFolder
                      error:(NSError **)error
{
    NSArray *files = [[NSFileManager defaultManager]
                      contentsOfDirectoryAtPath:sourceFolder
                      error:error];
    if (!files) {
        return NO;
    }
    
    for (NSString *fileName in files) {
        NSString * fullFilePath = [sourceFolder stringByAppendingPathComponent:fileName];
        BOOL isDir = NO;
        if ([[NSFileManager defaultManager] fileExistsAtPath:fullFilePath
                                                 isDirectory:&isDir] && isDir) {
            NSString *nestedDestFolder = [destFolder stringByAppendingPathComponent:fileName];
            BOOL result = [self copyEntriesInFolder:fullFilePath
                                         destFolder:nestedDestFolder
                                              error:error];

            if (!result) {
                return NO;
            }

        } else {
            NSString *destFileName = [destFolder stringByAppendingPathComponent:fileName];
            if ([[NSFileManager defaultManager] fileExistsAtPath:destFileName]) {
                BOOL result = [[NSFileManager defaultManager] removeItemAtPath:destFileName error:error];
                if (!result) {
                    return NO;
                }
            }
            if (![[NSFileManager defaultManager] fileExistsAtPath:destFolder]) {
                BOOL result = [[NSFileManager defaultManager] createDirectoryAtPath:destFolder
                                          withIntermediateDirectories:YES
                                                           attributes:nil
                                                                error:error];
                if (!result) {
                    return NO;
                }
            }
            
            BOOL result = [[NSFileManager defaultManager] copyItemAtPath:fullFilePath toPath:destFileName error:error];
            if (!result) {
                return NO;
            }
        }
    }
    return YES;
}

+ (NSString *)findMainBundleInFolder:(NSString *)folderPath
                    expectedFileName:(NSString *)expectedFileName
                               error:(NSError **)error
{
    NSArray* folderFiles = [[NSFileManager defaultManager]
                            contentsOfDirectoryAtPath:folderPath
                            error:error];
    if (!folderFiles) {
        return nil;
    }
    
    for (NSString *fileName in folderFiles) {
        NSString *fullFilePath = [folderPath stringByAppendingPathComponent:fileName];
        BOOL isDir = NO;
        if ([[NSFileManager defaultManager] fileExistsAtPath:fullFilePath
                                                 isDirectory:&isDir] && isDir) {
            NSString *mainBundlePathInFolder = [self findMainBundleInFolder:fullFilePath
                                                           expectedFileName:expectedFileName
                                                                      error:error];
            if (mainBundlePathInFolder) {
                return [fileName stringByAppendingPathComponent:mainBundlePathInFolder];
            }
        } else if ([fileName isEqualToString:expectedFileName]) {
            return fileName;
        }
    }
    
    return nil;
}

+ (NSString *)assetsFolderName
{
    return AssetsFolderName;
}

+ (NSString *)getHashForBinaryContents:(NSURL *)binaryBundleUrl
                                 error:(NSError **)error
{
    // Get the cached hash from user preferences if it exists.
    NSString *binaryModifiedDate = [self modifiedDateStringOfFileAtURL:binaryBundleUrl];
    NSUserDefaults *preferences = [NSUserDefaults standardUserDefaults];
    NSMutableDictionary *binaryHashDictionary = [preferences objectForKey:BinaryHashKey];
    NSString *binaryHash = nil;
    if (binaryHashDictionary != nil) {
        binaryHash = [binaryHashDictionary objectForKey:binaryModifiedDate];
        if (binaryHash == nil) {
            [preferences removeObjectForKey:BinaryHashKey];
            [preferences synchronize];
        } else {
            return binaryHash;
        }
    }
    
    binaryHashDictionary = [NSMutableDictionary dictionary];
    NSMutableArray *manifest = [NSMutableArray array];
    
    // If the app is using assets, then add
    // them to the generated content manifest.
    NSString *assetsPath = [CodePush bundleAssetsPath];
    if ([[NSFileManager defaultManager] fileExistsAtPath:assetsPath]) {
        
        BOOL result = [self addContentsOfFolderToManifest:assetsPath
                                               pathPrefix:[NSString stringWithFormat:@"%@/%@", [self manifestFolderPrefix], @"assets"]
                                                 manifest:manifest
                                                    error:error];
        if (!result) {
            return nil;
        }
    }
    
    [self addFileToManifest:binaryBundleUrl manifest:manifest];
    [self addFileToManifest:[binaryBundleUrl URLByAppendingPathExtension:@"meta"] manifest:manifest];

    binaryHash = [self computeFinalHashFromManifest:manifest error:error];
    
    // Cache the hash in user preferences. This assumes that the modified date for the
    // JS bundle changes every time a new bundle is generated by the packager.
    [binaryHashDictionary setObject:binaryHash forKey:binaryModifiedDate];
    [preferences setObject:binaryHashDictionary forKey:BinaryHashKey];
    [preferences synchronize];
    return binaryHash;
}

+ (NSString *)manifestFolderPrefix
{
    return ManifestFolderPrefix;
}

+ (NSString *)modifiedDateStringOfFileAtURL:(NSURL *)fileURL
{
    if (fileURL != nil) {
        NSDictionary *fileAttributes = [[NSFileManager defaultManager] attributesOfItemAtPath:[fileURL path] error:nil];
        NSDate *modifiedDate = [fileAttributes objectForKey:NSFileModificationDate];
        return [NSString stringWithFormat:@"%f", [modifiedDate timeIntervalSince1970]];
    } else {
        return nil;
    }
}

+ (BOOL)verifyFolderHash:(NSString *)finalUpdateFolder
                   expectedHash:(NSString *)expectedHash
                          error:(NSError **)error
{
    CPLog(@"Verifying hash for folder path: %@", finalUpdateFolder);
    
    NSString *actualHash = [self computeHashForFolder:finalUpdateFolder expectedHash:expectedHash error:error];
    if (!actualHash) {
        return NO;
    }
    
    CPLog(@"Expected hash: %@, actual hash: %@", expectedHash, actualHash);
    
    return [actualHash isEqualToString:expectedHash];
}

/*
 * iOS writes a letter with an accent, or a Korean one, as several characters. The CLI mostly used the short form. So
 * if the names of the disk give another hash than the expected one, the short form counts too. The content of each
 * file is in both hashes.
 */
+ (NSString *)computeHashForFolder:(NSString *)folderPath
                      expectedHash:(NSString *)expectedHash
                             error:(NSError **)error
{
    NSMutableArray *manifest = [NSMutableArray array];
    if (![self addContentsOfFolderToManifest:folderPath pathPrefix:@"" manifest:manifest error:error]) {
        return nil;
    }
    NSString *hash = [self computeFinalHashFromManifest:manifest error:error];
    if (!hash || [hash isEqualToString:expectedHash]) {
        return hash;
    }

    NSMutableArray *composedManifest = [NSMutableArray arrayWithCapacity:manifest.count];
    for (NSString *entry in manifest) {
        [composedManifest addObject:entry.precomposedStringWithCanonicalMapping];
    }
    NSString *composedHash = [self computeFinalHashFromManifest:composedManifest error:nil];
    return [composedHash isEqualToString:expectedHash] ? composedHash : hash;
}

// remove BEGIN / END tags and line breaks from public key string
+ (NSString *)getKeyValueFromPublicKeyString:(NSString *)publicKeyString
{
    publicKeyString = [publicKeyString stringByReplacingOccurrencesOfString:@"-----BEGIN PUBLIC KEY-----\n"
                                                                 withString:@""];
    publicKeyString = [publicKeyString stringByReplacingOccurrencesOfString:@"-----END PUBLIC KEY-----"
                                                                 withString:@""];
    publicKeyString = [publicKeyString stringByReplacingOccurrencesOfString:@"\n"
                                                                 withString:@""];

    return publicKeyString;
}

+ (NSString *)getSignatureFilePath:(NSString *)updateFolderPath
{
    return [NSString stringWithFormat:@"%@/%@/%@", updateFolderPath, ManifestFolderPrefix, BundleJWTFile];
}

+ (NSString *)getSignatureFor:(NSString *)folderPath
                        error:(NSError **)error
{
    NSString *signatureFilePath = [self getSignatureFilePath:folderPath];
    if ([[NSFileManager defaultManager] fileExistsAtPath:signatureFilePath]) {
        return [NSString stringWithContentsOfFile:signatureFilePath encoding:NSUTF8StringEncoding error:error];
    } else {
        *error = [CodePushErrorUtils errorWithMessage:[NSString stringWithFormat: @"Cannot find signature at %@", signatureFilePath]];
        return nil;
    }
}

// Base64 and its form for URLs. Line breaks, spaces and padding do not count: a key in Info.plist can be indented.
+ (NSData *)dataFromBase64:(NSString *)text
{
    NSCharacterSet *others = [[NSCharacterSet characterSetWithCharactersInString:@"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"] invertedSet];
    text = [text stringByReplacingOccurrencesOfString:@"-" withString:@"+"];
    text = [text stringByReplacingOccurrencesOfString:@"_" withString:@"/"];
    text = [[text componentsSeparatedByCharactersInSet:others] componentsJoinedByString:@""];
    NSUInteger padding = (4 - text.length % 4) % 4;
    return [[NSData alloc] initWithBase64EncodedString:[text stringByPaddingToLength:text.length + padding withString:@"=" startingAtIndex:0] options:0];
}

// "openssl rsa -pubout" writes the RSA key inside a structure that names the algorithm. The system wants only the key.
+ (NSData *)rsaKeyFromPublicKey:(NSData *)publicKey
{
    const uint8_t algorithm[] = { 0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00 };
    // The algorithm follows the tag and the length of the structure, and this length has one to five bytes.
    NSRange range = [publicKey rangeOfData:[NSData dataWithBytes:algorithm length:sizeof(algorithm)]
                                   options:0
                                     range:NSMakeRange(0, MIN(publicKey.length, sizeof(algorithm) + 6))];
    if (range.location == NSNotFound) {
        return publicKey;
    }

    // Then a bit string: the tag 3, the length, a zero and the key. A first byte above 0x80 counts the bytes of the length.
    const uint8_t *bytes = publicKey.bytes;
    NSUInteger position = NSMaxRange(range);
    if (position + 1 >= publicKey.length || bytes[position] != 0x03) {
        return nil;
    }
    uint8_t length = bytes[position + 1];
    position += 2 + (length > 0x80 ? length - 0x80 : 0);
    if (position >= publicKey.length || bytes[position] != 0) {
        return nil;
    }
    return [publicKey subdataWithRange:NSMakeRange(position + 1, publicKey.length - position - 1)];
}

+ (NSDictionary *) verifyAndDecodeJWT:(NSString *)jwt
     withPublicKey:(NSString *)publicKey
             error:(NSError **)error
{
    // The header is not trusted to choose the algorithm. The CLI signs with RS256 only.
    NSArray<NSString *> *parts = [jwt componentsSeparatedByString:@"."];
    NSDictionary *header = parts.count < 3 ? nil : [self dictionaryFromJSON:[self dataFromBase64:parts[0]]];
    if (![header[@"alg"] isEqual:@"RS256"]) {
        *error = [CodePushErrorUtils errorWithMessage:@"The signature is not a JWT with the algorithm RS256."];
        return nil;
    }

    NSData *keyData = [self rsaKeyFromPublicKey:[self dataFromBase64:publicKey]];
    id key = !keyData ? nil : CFBridgingRelease(SecKeyCreateWithData((__bridge CFDataRef)keyData, (__bridge CFDictionaryRef)@{
        (id)kSecAttrKeyType: (id)kSecAttrKeyTypeRSA,
        (id)kSecAttrKeyClass: (id)kSecAttrKeyClassPublic
    }, NULL));
    if (!key) {
        *error = [CodePushErrorUtils errorWithMessage:@"The public key of the app is not an RSA key."];
        return nil;
    }

    NSData *signedText = [[NSString stringWithFormat:@"%@.%@", parts[0], parts[1]] dataUsingEncoding:NSUTF8StringEncoding];
    NSData *signature = [self dataFromBase64:parts[2]];
    if (!signature || !SecKeyVerifySignature((__bridge SecKeyRef)key, kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA256,
                                             (__bridge CFDataRef)signedText, (__bridge CFDataRef)signature, NULL)) {
        *error = [CodePushErrorUtils errorWithMessage:@"The signature was not made with the private key of this app."];
        return nil;
    }

    NSDictionary *payload = [self dictionaryFromJSON:[self dataFromBase64:parts[1]]];
    if (!payload) {
        *error = [CodePushErrorUtils errorWithMessage:@"The signature has no readable content."];
    }
    return payload;
}

+ (NSDictionary *)dictionaryFromJSON:(NSData *)data
{
    id object = !data ? nil : [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    return [object isKindOfClass:[NSDictionary class]] ? object : nil;
}

+ (BOOL)verifyUpdateSignatureFor:(NSString *)folderPath
                    expectedHash:(NSString *)newUpdateHash
                   withPublicKey:(NSString *)publicKeyString
                           error:(NSError **)error
{
    NSLog(@"Verifying signature for folder path: %@", folderPath);
    
    NSString *publicKey = [self getKeyValueFromPublicKeyString: publicKeyString];
    
    NSError *signatureVerificationError;
    NSString *signature = [self getSignatureFor: folderPath
                                          error: &signatureVerificationError];
    if (signatureVerificationError) {
        CPLog(@"The update could not be verified because no signature was found. %@", signatureVerificationError);
        *error = signatureVerificationError;
        return false;
    }
    
    NSError *payloadDecodingError;
    NSDictionary *envelopedPayload = [self verifyAndDecodeJWT:signature withPublicKey:publicKey error:&payloadDecodingError];
    if(payloadDecodingError){
        CPLog(@"The update could not be verified because it was not signed by a trusted party. %@", payloadDecodingError);
        *error = payloadDecodingError;
        return false;
    }
    
    CPLog(@"JWT signature verification succeeded, payload content:  %@", envelopedPayload);
    
    if(![envelopedPayload objectForKey:@"contentHash"]){
        CPLog(@"The update could not be verified because the signature did not specify a content hash.");
        return false;
    }
    
    NSString *contentHash = envelopedPayload[@"contentHash"];
    
    return [contentHash isEqualToString:newUpdateHash];
}

@end
