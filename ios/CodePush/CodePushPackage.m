#import "CodePush.h"
#import "CodePushBundlePatch.h"
#import <fcntl.h>
#import <sys/stat.h>
#import <sys/stdio.h>
#if __has_include(<SSZipArchive/SSZipArchive.h>)
#import <SSZipArchive/SSZipArchive.h>
#else
#import "SSZipArchive.h"
#endif

/*
 * Stops at the first symbolic link in a zip file, before it is created. SSZipArchive checks each link alone,
 * so links that lead through one another reach the installed update while the files are still being unzipped.
 */
@interface CodePushLinkGuard : NSObject <SSZipArchiveDelegate>
@property (nonatomic) BOOL foundLink;
@end

@implementation CodePushLinkGuard

- (BOOL)zipArchiveShouldUnzipFileAtIndex:(NSInteger)fileIndex
                              totalFiles:(NSInteger)totalFiles
                             archivePath:(NSString *)archivePath
                                fileInfo:(unz_file_info)fileInfo
{
    // The upper half has the file mode of Unix.
    if (((fileInfo.external_fa >> 16) & S_IFMT) == S_IFLNK) {
        self.foundLink = YES;
    }
    return !self.foundLink;
}

@end

@implementation CodePushPackage

#pragma mark - Private constants

static NSString *const DiffManifestFileName = @"hotcodepush.json";
static NSString *const DownloadFileName = @"download.zip";
static NSString *const DownloadsFolderName = @"new-update";
static NSString *const NewUpdateFolderName = @"update";
// In the folder of a running download. Without it someone removed the folder, and what is in there now came later and
// is not the whole update.
static NSString *const InUseFileName = @"in-use";
static NSString *const InstalledVersionChanged = @"The installed version changed during the download, so the changed files do not fit to it.";
static NSString *const RelativeBundlePathKey = @"bundlePath";
static NSString *const StatusFile = @"codepush.json";
static NSString *const UpdateBundleFileName = @"app.jsbundle";
static NSString *const UpdateMetadataFileName = @"app.json";
static NSString *const UnzippedFolderName = @"unzipped";

#pragma mark - Public methods

+ (void)clearUpdates
{
    // First away with one call, so that a download that goes on right now cannot install a part of its files.
    NSString *unusedPath = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSUUID UUID].UUIDString];
    @synchronized (self) {
        if (rename([self getCodePushPath].fileSystemRepresentation, unusedPath.fileSystemRepresentation) != 0) {
            [[NSFileManager defaultManager] removeItemAtPath:[self getCodePushPath] error:nil];
        }
    }
    [[NSFileManager defaultManager] removeItemAtPath:unusedPath error:nil];
}

+ (void)downloadAndReplaceCurrentBundle:(NSString *)remoteBundleUrl
{
    NSURL *urlRequest = [NSURL URLWithString:remoteBundleUrl];
    NSError *error = nil;
    NSString *downloadedBundle = [NSString stringWithContentsOfURL:urlRequest
                                                          encoding:NSUTF8StringEncoding
                                                             error:&error];
    
    if (error) {
        CPLog(@"Error downloading from URL %@", remoteBundleUrl);
    } else {
        NSString *currentPackageBundlePath = [self getCurrentPackageBundlePath:&error];
        [downloadedBundle writeToFile:currentPackageBundlePath
                           atomically:YES
                             encoding:NSUTF8StringEncoding
                                error:&error];
    }
}

/*
 * The hash becomes the name of a folder next to the other updates, and an old folder with this name is
 * replaced after the download. So it must be one name, and none that the library uses there itself.
 * Every other format is allowed, because not all servers use the hash of the CLI.
 */
+ (BOOL)isUsablePackageHash:(id)packageHash
{
    return [packageHash isKindOfClass:[NSString class]]
        // Not containsString:, because that one does not find a slash that a combining character follows.
        && [packageHash rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:@"/\0"]].location == NSNotFound
        && ![@[@"", @".", @"..", StatusFile, DownloadFileName, DownloadsFolderName, UnzippedFolderName,
              CodePushBundlePatchTriedFileName] containsObject:packageHash];
}

+ (void)downloadPackage:(NSDictionary *)updatePackage
          bundlePatches:(id)bundlePatches
 expectedBundleFileName:(NSString *)expectedBundleFileName
              publicKey:(NSString *)publicKey
         operationQueue:(dispatch_queue_t)operationQueue
       progressCallback:(void (^)(long long, long long))progressCallback
           doneCallback:(void (^)(NSString *patchResult))doneCallback
           failCallback:(void (^)(NSError *err))failCallback
{
    NSString *newUpdateHash = updatePackage[@"packageHash"];

    if (publicKey != nil) {
        // The hash comes from the server and names the folder, so it must not lead into another update.
        if (![CodePushUpdateUtils isContentHash:newUpdateHash]) {
            NSString *message = [NSString stringWithFormat:@"The update was refused. Public key was provided but \"%@\" is not the hash of a signed update.", newUpdateHash];
            CPLog(@"%@", message);
            return failCallback([CodePushErrorUtils errorWithMessage:message failureReason:CodePushFailureWrongHash]);
        }
    }

    if (![self isUsablePackageHash:newUpdateHash]) {
        // Not a CodePush error, because that one puts the update on the list of failed updates.
        NSString *errorMessage = [NSString stringWithFormat:@"The update has no usable packageHash: %@", newUpdateHash];
        return failCallback([NSError errorWithDomain:NSCocoaErrorDomain
                                                code:NSFileWriteInvalidFileNameError
                                            userInfo:@{ NSLocalizedDescriptionKey: errorMessage }]);
    }

    // A restart of the library does not stop a download, and the new JavaScript can start the next one. So each
    // download has a folder of its own. A patch and the full update after it use the same one, because clearUpdates
    // ends the download by removing it.
    NSString *downloadFolderPath = [self getNewDownloadFolderPath];

    // Nothing of an update that failed stays on the disk.
    void (^reportFailure)(NSError *err) = failCallback;
    failCallback = ^(NSError *err) {
        BOOL isRemoved = ![self isDownloadFolderInUse:downloadFolderPath];
        if (isRemoved && [CodePushErrorUtils isCodePushError:err]) {
            // The files that are missing make the update look wrong, but it is not.
            err = [self errorOfRemovedDownload];
        }
        [self removeDownloadFolder:downloadFolderPath];
        if (isRemoved) {
            // The unzip can have made this folder again. The next download makes it without a backup in iCloud. This
            // does nothing if the folder is not empty.
            rmdir([self getCodePushPath].fileSystemRepresentation);
        }
        reportFailure(err);
    };

    // The server sends the files that changed since this version, also when a failed patch comes before them.
    NSString *hashAtStart = [self getCurrentPackageHash:nil];

    NSError *error;
    if (![[NSFileManager defaultManager] fileExistsAtPath:[self getCodePushPath]]) {
        [[NSFileManager defaultManager] createDirectoryAtPath:[self getCodePushPath]
                                  withIntermediateDirectories:YES
                                                   attributes:nil
                                                        error:&error];
                                                        
        // Ensure that none of the CodePush updates we store on disk are
        // ever included in the end users iTunes and/or iCloud backups
        NSURL *codePushURL = [NSURL fileURLWithPath:[self getCodePushPath]];
        [codePushURL setResourceValue:@YES forKey:NSURLIsExcludedFromBackupKey error:nil];
    }
    
    if (error || ![self createDownloadFolder:downloadFolderPath error:&error]) {
        return failCallback(error);
    }

    void (^downloadFullUpdate)(NSString *) = ^(NSString *patchResult) {
        [self downloadPackage:updatePackage
                    fromPatch:nil
                     inFolder:downloadFolderPath
                  hashAtStart:hashAtStart
       expectedBundleFileName:expectedBundleFileName
                    publicKey:publicKey
               operationQueue:operationQueue
             progressCallback:progressCallback
                 doneCallback:^{ doneCallback(patchResult); }
                 failCallback:failCallback];
    };
    if (!bundlePatches) {
        return downloadFullUpdate(nil);
    }

    NSMutableArray<NSString *> *bundlePaths = [NSMutableArray new];
    for (NSString *path in @[[self getCurrentPackageBundlePath:nil] ?: @"", [CodePush binaryBundleURL].path ?: @""]) {
        if (path.length > 0) {
            [bundlePaths addObject:path];
        }
    }
    // This reads whole bundles, and other calls of JavaScript must not wait for it.
    dispatch_async([self backgroundQueue], ^{
        CodePushBundlePatch *patch = [CodePushBundlePatch patchInList:bundlePatches
                                                           updateHash:newUpdateHash
                                                         codePushPath:[self getCodePushPath]
                                                          bundlePaths:bundlePaths];
        dispatch_async(operationQueue, ^{
            if (![self isDownloadFolderInUse:downloadFolderPath]) {
                return failCallback([self errorOfRemovedDownload]);
            }
            if (!patch.url) {
                return downloadFullUpdate(patch.result);
            }
            // An app can take the completed event for the end of the download, but the full update can still follow.
            __block dispatch_block_t completedEvent = nil;
            [self downloadPackage:updatePackage
                        fromPatch:patch
                         inFolder:downloadFolderPath
                      hashAtStart:hashAtStart
           expectedBundleFileName:expectedBundleFileName
                        publicKey:publicKey
                   operationQueue:operationQueue
                 progressCallback:^(long long expectedContentLength, long long receivedContentLength) {
                     if (expectedContentLength == receivedContentLength) {
                         completedEvent = ^{ progressCallback(expectedContentLength, receivedContentLength); };
                     } else {
                         progressCallback(expectedContentLength, receivedContentLength);
                     }
                 }
                     doneCallback:^{
                         dispatch_async(operationQueue, ^{
                             [patch succeeded];
                             if (completedEvent) {
                                 completedEvent();
                             }
                             doneCallback(patch.result);
                         });
                     }
                     failCallback:^(NSError *err) {
                         dispatch_async(operationQueue, ^{
                             if (![self isDownloadFolderInUse:downloadFolderPath]) {
                                 return failCallback([self errorOfRemovedDownload]);
                             }
                             // Also when the update was refused. Only the full update can say that the update itself is wrong.
                             [patch failed:err];
                             if ([err.localizedDescription isEqualToString:InstalledVersionChanged]) {
                                 return failCallback(err);
                             }
                             NSError *error = nil;
                             if (![self emptyDownloadFolder:downloadFolderPath error:&error]) {
                                 return failCallback(error);
                             }
                             downloadFullUpdate(patch.result);
                         });
                     }];
        });
    });
}

+ (dispatch_queue_t)backgroundQueue
{
    return dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0);
}

/*
 * With a patch the update comes from the address of the patch, and the work after the download runs on a background
 * queue. The callbacks then come on any queue. The caller removes the folder when this fails.
 */
+ (void)downloadPackage:(NSDictionary *)updatePackage
              fromPatch:(CodePushBundlePatch *)patch
               inFolder:(NSString *)downloadFolderPath
            hashAtStart:(NSString *)hashAtStart
 expectedBundleFileName:(NSString *)expectedBundleFileName
              publicKey:(NSString *)publicKey
         operationQueue:(dispatch_queue_t)operationQueue
       progressCallback:(void (^)(long long, long long))progressCallback
           doneCallback:(void (^)(void))doneCallback
           failCallback:(void (^)(NSError *err))failCallback
{
    NSString *newUpdateHash = updatePackage[@"packageHash"];

    // An update with this hash can already be there, also as the one to go back to. It stays until the new one
    // is complete and checked.
    NSString *newUpdateFolderPath = [downloadFolderPath stringByAppendingPathComponent:NewUpdateFolderName];
    NSString *newUpdateMetadataPath = [newUpdateFolderPath stringByAppendingPathComponent:UpdateMetadataFileName];
    NSError *error;

    if (patch && ![patch startTryWithMaxSeconds:CodePushBundlePatchMaxTrySeconds error:&error]) {
        return failCallback(error);
    }
    
    NSString *downloadFilePath = [downloadFolderPath stringByAppendingPathComponent:DownloadFileName];
    NSString *bundleFilePath = [newUpdateFolderPath stringByAppendingPathComponent:UpdateBundleFileName];
    
    CodePushDownloadHandler *downloadHandler = [[CodePushDownloadHandler alloc]
                                                init:downloadFilePath
                                                operationQueue:operationQueue
                                                progressCallback:progressCallback
                                                doneCallback:^(BOOL isZip) {
                                                    NSError *error = nil;
                                                    NSString * unzippedFolderPath = [downloadFolderPath stringByAppendingPathComponent:UnzippedFolderName];
                                                    NSMutableDictionary * mutableUpdatePackage = [updatePackage mutableCopy];
                                                    if (isZip) {
                                                        NSError *nonFailingError = nil;
                                                        CodePushLinkGuard *linkGuard = publicKey != nil ? [CodePushLinkGuard new] : nil;
                                                        mkdir(unzippedFolderPath.fileSystemRepresentation, 0755);
                                                        ino_t folderAtStart = [self numberOfFolder:unzippedFolderPath];
                                                        BOOL isUnzipped = [SSZipArchive unzipFileAtPath:downloadFilePath
                                                                                          toDestination:unzippedFolderPath
                                                                                               delegate:linkGuard];
                                                        [[NSFileManager defaultManager] removeItemAtPath:downloadFilePath
                                                                                                   error:&nonFailingError];
                                                        if (nonFailingError) {
                                                            CPLog(@"Error deleting downloaded file: %@", nonFailingError);
                                                            nonFailingError = nil;
                                                        }
                                                        if (linkGuard.foundLink) {
                                                            NSString *message = @"The update was refused. Public key was provided but the update has a symbolic link.";
                                                            CPLog(@"%@", message);
                                                            failCallback([CodePushErrorUtils errorWithMessage:message]);
                                                            return;
                                                        }
                                                        if (!isUnzipped) {
                                                            // Mostly no free space. Not a CodePush error, because the update can install later.
                                                            failCallback([NSError errorWithDomain:NSCocoaErrorDomain
                                                                                             code:NSFileWriteUnknownError
                                                                                         userInfo:@{ NSLocalizedDescriptionKey: @"Unable to unzip the update." }]);
                                                            return;
                                                        }
                                                        
                                                        if (!folderAtStart || [self numberOfFolder:unzippedFolderPath] != folderAtStart) {
                                                            // The unzip made the folder again, without the files from before.
                                                            failCallback([self errorOfRemovedDownload]);
                                                            return;
                                                        }
                                                        
                                                        if (patch && ![patch applyInFolder:unzippedFolderPath
                                                                             workingFolder:downloadFolderPath
                                                                    expectedBundleFileName:expectedBundleFileName
                                                                                     error:&error]) {
                                                            failCallback(error);
                                                            return;
                                                        }

                                                        NSString *diffManifestFilePath = [unzippedFolderPath stringByAppendingPathComponent:DiffManifestFileName];
                                                        BOOL isDiffUpdate = [[NSFileManager defaultManager] fileExistsAtPath:diffManifestFilePath];
                                                        
                                                        if (isDiffUpdate) {
                                                            // Copy the current package to the new package.
                                                            NSString *currentPackageFolderPath = [self getCurrentPackageFolderPath:&error];
                                                            if (error) {
                                                                failCallback(error);
                                                                return;
                                                            }
                                                            
                                                            if (currentPackageFolderPath == nil) {
                                                                // Currently running the binary version, copy files from the bundled resources
                                                                NSString *newUpdateCodePushPath = [newUpdateFolderPath stringByAppendingPathComponent:[CodePushUpdateUtils manifestFolderPrefix]];
                                                                [[NSFileManager defaultManager] createDirectoryAtPath:newUpdateCodePushPath
                                                                                          withIntermediateDirectories:YES
                                                                                                           attributes:nil
                                                                                                                error:&error];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                                
                                                                [[NSFileManager defaultManager] copyItemAtPath:[CodePush bundleAssetsPath]
                                                                                                        toPath:[newUpdateCodePushPath stringByAppendingPathComponent:[CodePushUpdateUtils assetsFolderName]]
                                                                                                         error:&error];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                                
                                                                [[NSFileManager defaultManager] copyItemAtPath:[[CodePush binaryBundleURL] path]
                                                                                                        toPath:[newUpdateCodePushPath stringByAppendingPathComponent:[[CodePush binaryBundleURL] lastPathComponent]]
                                                                                                         error:&error];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                            } else {
                                                                [[NSFileManager defaultManager] copyItemAtPath:currentPackageFolderPath
                                                                                                        toPath:newUpdateFolderPath
                                                                                                         error:&error];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                            }
                                                            
                                                            // After the copy, because a rollback can also come during it.
                                                            NSString *hashNow = [self getCurrentPackageHash:&error];
                                                            if (error) {
                                                                failCallback(error);
                                                                return;
                                                            }
                                                            if (hashNow != hashAtStart && ![hashNow isEqualToString:hashAtStart]) {
                                                                // Not a CodePush error, because the update is good and can install later.
                                                                failCallback([NSError errorWithDomain:NSCocoaErrorDomain
                                                                                                 code:NSFileReadUnknownError
                                                                                             userInfo:@{ NSLocalizedDescriptionKey: InstalledVersionChanged }]);
                                                                return;
                                                            }

                                                            // Delete files mentioned in the manifest.
                                                            NSString *manifestContent = [NSString stringWithContentsOfFile:diffManifestFilePath
                                                                                                                  encoding:NSUTF8StringEncoding
                                                                                                                     error:&error];
                                                            if (error) {
                                                                failCallback(error);
                                                                return;
                                                            }
                                                            
                                                            NSData *data = [manifestContent dataUsingEncoding:NSUTF8StringEncoding];
                                                            id manifestJSON = [NSJSONSerialization JSONObjectWithData:data
                                                                                                             options:kNilOptions
                                                                                                               error:&error];
                                                            if (!manifestJSON) {
                                                                // Mostly a damaged download. Not a CodePush error, because the update can install later.
                                                                failCallback(error);
                                                                return;
                                                            }
                                                            // The manifest is not signed, so nothing in it has to be of the right type.
                                                            BOOL isManifest = [manifestJSON isKindOfClass:[NSDictionary class]];
                                                            NSArray *deletedFiles = isManifest ? manifestJSON[@"deletedFiles"] : nil;
                                                            NSString *refusal = nil;
                                                            if (!isManifest || (deletedFiles != nil && ![deletedFiles isKindOfClass:[NSArray class]])) {
                                                                refusal = [NSString stringWithFormat:@"The update was refused. Its %@ is not valid.", DiffManifestFileName];
                                                            } else {
                                                                // Check all names first, so that a refused update has deleted nothing.
                                                                for (id deletedFileName in deletedFiles) {
                                                                    if (![CodePushUpdateUtils isFileName:deletedFileName insideFolder:newUpdateFolderPath]) {
                                                                        refusal = [NSString stringWithFormat:@"The update was refused. It has a path outside its folder: %@", deletedFileName];
                                                                        break;
                                                                    }
                                                                }
                                                            }
                                                            if (refusal) {
                                                                CPLog(@"%@", refusal);
                                                                failCallback([CodePushErrorUtils errorWithMessage:refusal]);
                                                                return;
                                                            }
                                                            for (NSString *deletedFileName in deletedFiles) {
                                                                NSString *absoluteDeletedFilePath = [newUpdateFolderPath stringByAppendingPathComponent:deletedFileName];
                                                                if ([[NSFileManager defaultManager] fileExistsAtPath:absoluteDeletedFilePath]) {
                                                                    [[NSFileManager defaultManager] removeItemAtPath:absoluteDeletedFilePath
                                                                                                               error:&error];
                                                                    if (error) {
                                                                        failCallback(error);
                                                                        return;
                                                                    }
                                                                }
                                                            }
                                                            
                                                            [[NSFileManager defaultManager] removeItemAtPath:diffManifestFilePath
                                                                                                       error:&error];
                                                            if (error) {
                                                                failCallback(error);
                                                                return;
                                                            }
                                                        }
                                                        
                                                        // A folder with metadata counts as an update. So remove what the update brought.
                                                        // Its own metadata is written after all checks. A diff update started as a copy of
                                                        // the running update, so until here it had the metadata of that one, with the
                                                        // content of that one.
                                                        for (NSString *folderPath in @[unzippedFolderPath, newUpdateFolderPath]) {
                                                            NSString *metadataPath = [folderPath stringByAppendingPathComponent:UpdateMetadataFileName];
                                                            if ([[NSFileManager defaultManager] fileExistsAtPath:metadataPath]) {
                                                                [[NSFileManager defaultManager] removeItemAtPath:metadataPath
                                                                                                           error:&error];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                            }
                                                        }

                                                        [CodePushUpdateUtils copyEntriesInFolder:unzippedFolderPath
                                                                                      destFolder:newUpdateFolderPath
                                                                                           error:&error];
                                                        if (error) {
                                                            failCallback(error);
                                                            return;
                                                        }
                                                        
                                                        [[NSFileManager defaultManager] removeItemAtPath:unzippedFolderPath
                                                                                                   error:&nonFailingError];
                                                        if (nonFailingError) {
                                                            CPLog(@"Error deleting downloaded file: %@", nonFailingError);
                                                            nonFailingError = nil;
                                                        }
                                                        
                                                        NSString *relativeBundlePath = [CodePushUpdateUtils findMainBundleInFolder:newUpdateFolderPath
                                                                                                                  expectedFileName:expectedBundleFileName
                                                                                                                             error:&error];
                                                        
                                                        if (error) {
                                                            failCallback(error);
                                                            return;
                                                        }
                                                        
                                                        if (relativeBundlePath) {
                                                            [mutableUpdatePackage setValue:relativeBundlePath forKey:RelativeBundlePathKey];
                                                        } else {
                                                            NSString *errorMessage = [NSString stringWithFormat:@"Update is invalid - A JS bundle file named \"%@\" could not be found within the downloaded contents. Please ensure that your app is syncing with the correct deployment and that you are releasing your CodePush updates using the exact same JS bundle file name that was shipped with your app's binary.", expectedBundleFileName];
                                                            
                                                            error = [CodePushErrorUtils errorWithMessage:errorMessage];
                                                            
                                                            failCallback(error);
                                                            return;
                                                        }

                                                        // It would end the app at its first start.
                                                        NSString *newBundlePath = [newUpdateFolderPath stringByAppendingPathComponent:relativeBundlePath];
                                                        NSDictionary *bundleAttributes = [[NSFileManager defaultManager] attributesOfItemAtPath:newBundlePath error:nil];
                                                        if (bundleAttributes && bundleAttributes.fileSize == 0) {
                                                            failCallback([CodePushErrorUtils errorWithMessage:@"The update was refused. Its JS bundle is empty."]);
                                                            return;
                                                        }
                                                        
                                                        CPLog((isDiffUpdate) ? @"Applying diff update." : @"Applying full update.");
                                                        
                                                        BOOL isSignatureVerificationEnabled = (publicKey != nil);
                                                        
                                                        NSString *signatureFilePath = [CodePushUpdateUtils getSignatureFilePath:newUpdateFolderPath];
                                                        BOOL isSignatureAppearedInBundle = [[NSFileManager defaultManager] fileExistsAtPath:signatureFilePath];
                                                        
                                                        if (isSignatureVerificationEnabled) {
                                                            if (isSignatureAppearedInBundle) {
                                                                if (![CodePushUpdateUtils verifyFolderHash:newUpdateFolderPath
                                                                                              expectedHash:newUpdateHash
                                                                                                     error:&error]) {
                                                                    CPLog(@"The update contents failed the data integrity check.");
                                                                    if (!error) {
                                                                        error = [CodePushErrorUtils errorWithMessage:@"The update contents failed the data integrity check." failureReason:CodePushFailureWrongHash];
                                                                    }
                                                                    
                                                                    failCallback(error);
                                                                    return;
                                                                } else {
                                                                    CPLog(@"The update contents succeeded the data integrity check.");
                                                                }
                                                                BOOL isSignatureValid = [CodePushUpdateUtils verifyUpdateSignatureFor:newUpdateFolderPath
                                                                                                                         expectedHash:newUpdateHash
                                                                                                                        withPublicKey:publicKey
                                                                                                                                error:&error];
                                                                if (!isSignatureValid) {
                                                                    // Always a CodePush error, so that the update counts as failed and is not downloaded again.
                                                                    CPLog(@"The update contents failed code signing check.");
                                                                    failCallback([CodePushErrorUtils errorWithMessage:@"The update contents failed code signing check." failureReason:CodePushFailureWrongSignature]);
                                                                    return;
                                                                } else if (![CodePushUpdateUtils isBundleSigned:relativeBundlePath]) {
                                                                    NSString *message = [NSString stringWithFormat:@"The update was refused. The JS bundle \"%@\" is not covered by the signature.", relativeBundlePath];
                                                                    CPLog(@"%@", message);
                                                                    failCallback([CodePushErrorUtils errorWithMessage:message failureReason:CodePushFailureWrongSignature]);
                                                                    return;
                                                                } else {
                                                                    CPLog(@"The update contents succeeded the code signing check.");
                                                                }
                                                            } else {
                                                                error = [CodePushErrorUtils errorWithMessage:
                                                                         @"Error! Public key was provided but there is no JWT signature within app bundle to verify " \
                                                                         "Possible reasons, why that might happen: \n" \
                                                                         "1. You've been released CodePush bundle update using version of CodePush CLI that is not support code signing.\n" \
                                                                         "2. You've been released CodePush bundle update without providing --privateKeyPath option."
                                                                                   failureReason:CodePushFailureNoSignature];
                                                                failCallback(error);
                                                                return;
                                                            }
                                                            
                                                        } else {
                                                            BOOL needToVerifyHash;
                                                            if (isSignatureAppearedInBundle) {
                                                                CPLog(@"Warning! JWT signature exists in codepush update but code integrity check couldn't be performed" \
                                                                      " because there is no public key configured. " \
                                                                      "Please ensure that public key is properly configured within your application.");
                                                                needToVerifyHash = true;
                                                            } else {
                                                                // A server that makes patches knows the hash of the content. The full update is still there.
                                                                needToVerifyHash = isDiffUpdate || patch != nil;
                                                            }
                                                            if(needToVerifyHash){
                                                                if (![CodePushUpdateUtils verifyFolderHash:newUpdateFolderPath
                                                                                              expectedHash:newUpdateHash
                                                                                                     error:&error]) {
                                                                    CPLog(@"The update contents failed the data integrity check.");
                                                                    if (!error) {
                                                                        error = [CodePushErrorUtils errorWithMessage:@"The update contents failed the data integrity check." failureReason:CodePushFailureWrongHash];
                                                                    }
                                                                    
                                                                    failCallback(error);
                                                                    return;
                                                                } else {
                                                                    CPLog(@"The update contents succeeded the data integrity check.");
                                                                }
                                                            } else {
                                                                NSString *folderHash = [CodePushUpdateUtils computeHashForFolder:newUpdateFolderPath expectedHash:newUpdateHash error:nil];
                                                                BOOL isHashRight = [folderHash isEqualToString:newUpdateHash];
                                                                error = [self errorForFullUpdateWithRightHash:isHashRight];
                                                                if (error) {
                                                                    failCallback(error);
                                                                    return;
                                                                }
                                                            }
                                                        }
                                                    } else if (patch) {
                                                        failCallback([NSError errorWithDomain:NSCocoaErrorDomain
                                                                                         code:NSFileReadCorruptFileError
                                                                                     userInfo:@{ NSLocalizedDescriptionKey: @"Received no zip file for the patch." }]);
                                                        return;
                                                    } else if (publicKey != nil) {
                                                        [[NSFileManager defaultManager] removeItemAtPath:downloadFilePath error:nil];
                                                        NSString *message = @"The update was refused. Public key was provided but the update is not a zip file, so it has no signature to verify.";
                                                        CPLog(@"%@", message);
                                                        failCallback([CodePushErrorUtils errorWithMessage:message failureReason:CodePushFailureNoSignature]);
                                                        return;
                                                    } else {
                                                        [[NSFileManager defaultManager] createDirectoryAtPath:newUpdateFolderPath
                                                                                  withIntermediateDirectories:YES
                                                                                                   attributes:nil
                                                                                                        error:&error];
                                                        [[NSFileManager defaultManager] moveItemAtPath:downloadFilePath
                                                                                                toPath:bundleFilePath
                                                                                                 error:&error];
                                                        if (error) {
                                                            failCallback(error);
                                                            return;
                                                        }

                                                        // The hash of a release that is one file is the hash of this file.
                                                        NSData *file = [NSData dataWithContentsOfFile:bundleFilePath];
                                                        BOOL isHashRight = [[CodePushUpdateUtils computeHashForData:file] isEqualToString:newUpdateHash];
                                                        error = [self errorForFullUpdateWithRightHash:isHashRight];
                                                        if (error) {
                                                            failCallback(error);
                                                            return;
                                                        }
                                                    }
                                                    
                                                    NSData *updateSerializedData = [NSJSONSerialization dataWithJSONObject:mutableUpdatePackage
                                                                                                                   options:0
                                                                                                                     error:&error];
                                                    NSString *packageJsonString = [[NSString alloc] initWithData:updateSerializedData
                                                                                                        encoding:NSUTF8StringEncoding];
                                                    
                                                    [packageJsonString writeToFile:newUpdateMetadataPath
                                                                        atomically:YES
                                                                          encoding:NSUTF8StringEncoding
                                                                             error:&error];
                                                    if (error || ![self moveUpdateOfDownload:downloadFolderPath toPackageFolder:[self getPackageFolderPath:newUpdateHash] error:&error]) {
                                                        failCallback(error);
                                                    } else {
                                                        [self removeDownloadFolder:downloadFolderPath];
                                                        doneCallback();
                                                    }
                                                }
                                                
                                                failCallback:failCallback];
    
    if (patch) {
        downloadHandler.doneQueue = [self backgroundQueue];
        downloadHandler.maxSecondsWithoutData = CodePushBundlePatchMaxSecondsWithoutData;
        downloadHandler.canContinue = ^BOOL(NSError **reason) { return [patch checkTime:reason]; };
    }
    [downloadHandler download:patch ? patch.url.absoluteString : updatePackage[@"downloadUrl"]];
}

/*
 * Some servers and older versions of the CLI compute another hash for a full update. So another hash is
 * an error only if the app asks for it.
 */
+ (NSError *)errorForFullUpdateWithRightHash:(BOOL)isHashRight
{
    if (isHashRight) {
        return nil;
    }
    if ([CodePushConfig current].verifiesUpdateHash) {
        CPLog(@"The update contents failed the data integrity check.");
        return [CodePushErrorUtils errorWithMessage:@"The update contents failed the data integrity check." failureReason:CodePushFailureWrongHash];
    }
    CPLog(@"The hash of the update does not match its content. The update is installed, because CodePushVerifyUpdateHash is off.");
    return nil;
}

+ (NSString *)getCodePushPath
{
    NSString* codePushPath = [[CodePush getApplicationSupportDirectory] stringByAppendingPathComponent:@"CodePush"];
    if ([CodePush isUsingTestConfiguration]) {
        codePushPath = [codePushPath stringByAppendingPathComponent:@"TestPackages"];
    }
    
    return codePushPath;
}

+ (NSDictionary *)getCurrentPackage:(NSError **)error
{
    NSString *packageHash = [CodePushPackage getCurrentPackageHash:error];
    if (!packageHash) {
        return nil;
    }

    return [CodePushPackage getPackage:packageHash error:error];
}

+ (NSString *)getCurrentPackageBundlePath:(NSError **)error
{
    NSString *packageFolder = [self getCurrentPackageFolderPath:error];
    
    if (!packageFolder) {
        return nil;
    }
    
    NSDictionary *currentPackage = [self getCurrentPackage:error];
    
    if (!currentPackage) {
        return nil;
    }
    
    NSString *relativeBundlePath = [currentPackage objectForKey:RelativeBundlePathKey];
    if (relativeBundlePath) {
        return [packageFolder stringByAppendingPathComponent:relativeBundlePath];
    } else {
        return [packageFolder stringByAppendingPathComponent:UpdateBundleFileName];
    }
}

+ (NSString *)getCurrentPackageHash:(NSError **)error
{
    NSDictionary *info = [self getCurrentPackageInfo:error];
    if (!info) {
        return nil;
    }
    
    return info[@"currentPackage"];
}

+ (NSString *)getCurrentPackageFolderPath:(NSError **)error
{
    NSDictionary *info = [self getCurrentPackageInfo:error];
    
    if (!info) {
        return nil;
    }
    
    NSString *packageHash = info[@"currentPackage"];
    
    if (!packageHash) {
        return nil;
    }
    
    return [self getPackageFolderPath:packageHash];
}

+ (NSMutableDictionary *)getCurrentPackageInfo:(NSError **)error
{
    NSString *statusFilePath = [self getStatusFilePath];
    if (![[NSFileManager defaultManager] fileExistsAtPath:statusFilePath]) {
        return [NSMutableDictionary dictionary];
    }
    
    NSString *content = [NSString stringWithContentsOfFile:statusFilePath
                                                  encoding:NSUTF8StringEncoding
                                                     error:error];
    if (!content) {
        return nil;
    }
    
    NSData *data = [content dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary* json = [self parseJsonObject:data error:error];
    if (!json) {
        return nil;
    }
    
    return [json mutableCopy];
}

+ (NSDictionary *)getPackage:(NSString *)packageHash
                       error:(NSError **)error
{
    NSString *updateDirectoryPath = [self getPackageFolderPath:packageHash];
    NSString *updateMetadataFilePath = [updateDirectoryPath stringByAppendingPathComponent:UpdateMetadataFileName];
    
    if (![[NSFileManager defaultManager] fileExistsAtPath:updateMetadataFilePath]) {
        return nil;
    }
    
    NSString *updateMetadataString = [NSString stringWithContentsOfFile:updateMetadataFilePath
                                                               encoding:NSUTF8StringEncoding
                                                                  error:error];
    if (!updateMetadataString) {
        return nil;
    }
    
    NSData *updateMetadata = [updateMetadataString dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary *package = [self parseJsonObject:updateMetadata error:error];
    return [self removeNullFields:package];
}

/*
 * Valid JSON that is not an object, for example [], is a broken file too.
 */
+ (NSDictionary *)parseJsonObject:(NSData *)data
                            error:(NSError **)error
{
    id json = [NSJSONSerialization JSONObjectWithData:data
                                              options:kNilOptions
                                                error:error];
    if (json && ![json isKindOfClass:[NSDictionary class]]) {
        if (error) {
            *error = [NSError errorWithDomain:NSCocoaErrorDomain
                                         code:NSFileReadCorruptFileError
                                     userInfo:nil];
        }
        return nil;
    }
    return json;
}

/*
 * The server can send null for a field, for example the description. NSUserDefaults
 * throws an exception for it, and the other code expects a string or nothing.
 */
+ (NSDictionary *)removeNullFields:(NSDictionary *)package
{
    NSMutableDictionary *result = [package mutableCopy];
    [result removeObjectsForKeys:[package allKeysForObject:[NSNull null]]];
    return result;
}

+ (NSString *)getPackageFolderPath:(NSString *)packageHash
{
    return [[self getCodePushPath] stringByAppendingPathComponent:packageHash];
}

+ (NSDictionary *)getPreviousPackage:(NSError **)error
{
    NSString *packageHash = [self getPreviousPackageHash:error];
    if (!packageHash) {
        return nil;
    }
    
    return [CodePushPackage getPackage:packageHash error:error];
}

+ (NSString *)getPreviousPackageHash:(NSError **)error
{
    NSDictionary *info = [self getCurrentPackageInfo:error];
    if (!info) {
        return nil;
    }
    
    return info[@"previousPackage"];
}

+ (NSString *)getDownloadsFolderPath
{
    return [[self getCodePushPath] stringByAppendingPathComponent:DownloadsFolderName];
}

// The downloads of this launch of the app have this at the start of their names.
+ (NSString *)getLaunchId
{
    static NSString *launchId;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ launchId = [NSUUID UUID].UUIDString; });
    return launchId;
}

+ (NSString *)getNewDownloadFolderPath
{
    NSString *name = [NSString stringWithFormat:@"%@-%@", [self getLaunchId], [NSUUID UUID].UUIDString];
    return [[self getDownloadsFolderPath] stringByAppendingPathComponent:name];
}

// The folder of all downloads goes away with the last download, and not while another one puts its folder there.
+ (BOOL)createDownloadFolder:(NSString *)path
                       error:(NSError **)error
{
    @synchronized (self) {
        return [[NSFileManager defaultManager] createDirectoryAtPath:path withIntermediateDirectories:YES attributes:nil error:error] &&
               [[NSData data] writeToFile:[path stringByAppendingPathComponent:InUseFileName] options:0 error:error];
    }
}

+ (void)removeDownloadFolder:(NSString *)path
{
    [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
    @synchronized (self) {
        rmdir([self getDownloadsFolderPath].fileSystemRepresentation); // Does nothing if it is not empty.
    }
}

// For the full update after a failed patch. The folder stays in use.
+ (BOOL)emptyDownloadFolder:(NSString *)path
                      error:(NSError **)error
{
    for (NSString *name in [[NSFileManager defaultManager] contentsOfDirectoryAtPath:path error:nil]) {
        if (![name isEqualToString:InUseFileName] &&
            ![[NSFileManager defaultManager] removeItemAtPath:[path stringByAppendingPathComponent:name] error:error]) {
            return NO;
        }
    }
    return YES;
}

+ (BOOL)isDownloadFolderInUse:(NSString *)path
{
    return [[NSFileManager defaultManager] fileExistsAtPath:[path stringByAppendingPathComponent:InUseFileName]];
}

// A folder that is removed and made again has another number. 0 if there is no folder.
+ (ino_t)numberOfFolder:(NSString *)path
{
    struct stat info;
    return stat(path.fileSystemRepresentation, &info) == 0 ? info.st_ino : 0;
}

// Not a CodePush error, because the update is good and can install later.
+ (NSError *)errorOfRemovedDownload
{
    return [NSError errorWithDomain:NSCocoaErrorDomain
                               code:NSFileNoSuchFileError
                           userInfo:@{ NSLocalizedDescriptionKey: @"The files of the update were removed during the download." }];
}

+ (BOOL)moveUpdateOfDownload:(NSString *)downloadFolderPath
             toPackageFolder:(NSString *)folderPath
                       error:(NSError **)error
{
    // The same lock as in clearUpdates.
    @synchronized (self) {
        if (![self isDownloadFolderInUse:downloadFolderPath]) {
            *error = [self errorOfRemovedDownload];
            return NO;
        }
        return [self moveFolder:[downloadFolderPath stringByAppendingPathComponent:NewUpdateFolderName] toPackageFolder:folderPath error:error];
    }
}

/*
 * An old folder is replaced in one step, so that there is always a complete one. Afterwards it has the place of
 * the new one. Two downloads of the same update can end at the same time.
 */
+ (BOOL)moveFolder:(NSString *)newUpdateFolderPath
   toPackageFolder:(NSString *)folderPath
             error:(NSError **)error
{
    @synchronized (self) {
        if (![[NSFileManager defaultManager] fileExistsAtPath:folderPath]) {
            return [[NSFileManager defaultManager] moveItemAtPath:newUpdateFolderPath toPath:folderPath error:error];
        }

        if (renamex_np(newUpdateFolderPath.fileSystemRepresentation, folderPath.fileSystemRepresentation, RENAME_SWAP) != 0) {
            *error = [NSError errorWithDomain:NSPOSIXErrorDomain code:errno userInfo:nil];
            return NO;
        }
        return YES;
    }
}

/*
 * The app can end during a download. What an earlier launch left belongs to nobody, and a download of this launch
 * can still run.
 */
+ (void)removeUnfinishedDownloads
{
    // The first two are from earlier versions of the library.
    NSMutableArray *paths = [NSMutableArray arrayWithObjects:
        [[self getCodePushPath] stringByAppendingPathComponent:DownloadFileName],
        [[self getCodePushPath] stringByAppendingPathComponent:UnzippedFolderName], nil];
    for (NSString *name in [[NSFileManager defaultManager] contentsOfDirectoryAtPath:[self getDownloadsFolderPath] error:nil]) {
        if (![name hasPrefix:[self getLaunchId]]) {
            [paths addObject:[[self getDownloadsFolderPath] stringByAppendingPathComponent:name]];
        }
    }
    for (NSString *path in paths) {
        [self removeDownloadFolder:path];
    }
}

/*
 * A failed update can be installed again, see rollbackRetryOptions in JavaScript. So this keeps the files of the
 * installed update and of the one to go back to.
 */
+ (void)removeUnusedPackages:(NSArray *)packageHashes
{
    NSDictionary *info = [self getCurrentPackageInfo:nil];
    if (!info) {
        return;
    }
    for (NSString *packageHash in packageHashes) {
        if ([self isUsablePackageHash:packageHash] &&
            ![packageHash isEqualToString:info[@"currentPackage"]] &&
            ![packageHash isEqualToString:info[@"previousPackage"]]) {
            [[NSFileManager defaultManager] removeItemAtPath:[self getPackageFolderPath:packageHash] error:nil];
        }
    }
}

+ (NSString *)getStatusFilePath
{
    return [[self getCodePushPath] stringByAppendingPathComponent:StatusFile];
}

+ (BOOL)installPackage:(NSDictionary *)updatePackage
   removePendingUpdate:(BOOL)removePendingUpdate
                 error:(NSError **)error
{
    NSString *packageHash = updatePackage[@"packageHash"];
    NSMutableDictionary *info = [self getCurrentPackageInfo:error];
    
    if (!info) {
        return NO;
    }
    
    if (packageHash && [packageHash isEqualToString:info[@"currentPackage"]]) {
        // The current package is already the one being installed, so we should no-op.
        return YES;
    }

    NSString *unusedPackageHash = info[@"currentPackage"];
    if (!removePendingUpdate) {
        unusedPackageHash = info[@"previousPackage"];
        [info setValue:info[@"currentPackage"] forKey:@"previousPackage"];
    }
    
    [info setValue:packageHash forKey:@"currentPackage"];
    if (![self updateCurrentPackageInfo:info error:error]) {
        return NO;
    }

    // Only now, because the update above fails without free space, and then the old state stays valid.
    // After "A, B, back to A" before a restart, A is the current and the previous package.
    if (unusedPackageHash && ![unusedPackageHash isEqualToString:packageHash] &&
        ![unusedPackageHash isEqualToString:info[@"previousPackage"]]) {
        // Error in deleting old package will not cause the entire operation to fail.
        NSError *deleteError;
        [[NSFileManager defaultManager] removeItemAtPath:[self getPackageFolderPath:unusedPackageHash]
                                                   error:&deleteError];
        if (deleteError) {
            CPLog(@"Error deleting old package: %@", deleteError);
        }
    }
    return YES;
}

/*
 * Returns the errno of the first file of the installed update that cannot be opened, or 0. A file that the phone
 * protects while it is locked exists, but cannot be opened.
 */
+ (int)openErrorOfCurrentPackage
{
    NSString *metadataPath = [[self getCurrentPackageFolderPath:nil] stringByAppendingPathComponent:UpdateMetadataFileName];
    return metadataPath ? ([self openErrorOfFile:metadataPath] ?: [self openErrorOfFile:[self getCurrentPackageBundlePath:nil]]) : 0;
}

+ (int)openErrorOfFile:(NSString *)path
{
    if (!path) {
        return 0;
    }
    int file = open(path.fileSystemRepresentation, O_RDONLY);
    if (file == -1) {
        return errno;
    }
    close(file);
    return 0;
}

// Returns NO if the version before did not become the current one.
+ (BOOL)rollbackPackage
{
    NSError *error;
    NSMutableDictionary *info = [self getCurrentPackageInfo:&error];
    if (!info) {
        CPLog(@"Error getting current package info: %@", error);
        return NO;
    }
    
    NSString *currentPackageFolderPath = [self getCurrentPackageFolderPath:&error];        
    if (!currentPackageFolderPath) {
        CPLog(@"Error getting current package folder path: %@", error);
        return NO;
    }
    
    NSError *deleteError;
    BOOL result = [[NSFileManager defaultManager] removeItemAtPath:currentPackageFolderPath
                                               error:&deleteError];
    if (!result) {
        CPLog(@"Error deleting current package contents at %@ error %@", currentPackageFolderPath, deleteError);
    }

    // After "A, B, back to A" before a restart, A is the current and the previous package. A failed, so it is no way
    // back, and the bundle of the store runs.
    NSString *previousPackage = [info[@"previousPackage"] isEqualToString:info[@"currentPackage"]] ? nil : info[@"previousPackage"];
    [info setValue:previousPackage forKey:@"currentPackage"];
    [info removeObjectForKey:@"previousPackage"];
    
    return [self updateCurrentPackageInfo:info error:&error];
}

+ (BOOL)updateCurrentPackageInfo:(NSDictionary *)packageInfo
                           error:(NSError **)error
{
    NSData *packageInfoData = [NSJSONSerialization dataWithJSONObject:packageInfo
                                                              options:0
                                                                error:error];
    if (!packageInfoData) {
        return NO;
    }

    NSString *packageInfoString = [[NSString alloc] initWithData:packageInfoData
                                                        encoding:NSUTF8StringEncoding];
    BOOL result = [packageInfoString writeToFile:[self getStatusFilePath]
                        atomically:YES
                          encoding:NSUTF8StringEncoding
                             error:error];

    if (!result) {
        return NO;
    }
    return YES;
}

@end
