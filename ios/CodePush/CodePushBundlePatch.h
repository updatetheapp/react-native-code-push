#import <Foundation/Foundation.h>

/**
 * An update whose JavaScript bundle comes as a patch for a bundle that the phone already has.
 *
 * The server names the patches next to the full update:
 *
 *   "bundlePatches": [{ "version": 1, "baseHash": "<SHA-256 of the old bundle>", "url": "https://..." }]
 *
 * The zip at this url has the files of the update (or those of a diff update, with its hotcodepush.json), only
 * the bundle is replaced by a patch and this codepush-bundle-patch.json:
 *
 *   { "version": 1, "bundle": "CodePush/main.jsbundle", "patch": "CodePush/main.jsbundle.patch",
 *     "hash": "<SHA-256 of the new bundle>", "size": 12345678 }
 *
 * After applyInFolder: the folder is what the zip without a patch gives, and all checks of an update follow as
 * always. Every error here means: use the full update.
 *
 * The caller: patchInList:, and with a url startTry, download, unzip, applyInFolder:, all checks, then succeeded.
 * After any error failed:. JavaScript gets the result, so that the server can learn that its patches do not work.
 * The results and their meaning are in CodePushBundlePatch.java.
 *
 * patchInList: and applyInFolder: read whole bundles, so they do not belong on the queue of the module. One object
 * is used by one thread at a time.
 */
@interface CodePushBundlePatch : NSObject

// Another version can mean anything, so it is never used. JavaScript reads it too, to know that patches work here.
extern const NSInteger CodePushBundlePatchVersion;
// Next to the folders of the updates, so no update may have this name as its hash.
extern NSString * const CodePushBundlePatchTriedFileName;
// Longer, and the full update is the better way. A user can wait for it in front of a mandatory update.
extern const NSTimeInterval CodePushBundlePatchMaxTrySeconds;
extern const NSTimeInterval CodePushBundlePatchMaxSecondsWithoutData;

// Nil when there is nothing to try. Then the result says why.
@property (nonatomic, readonly) NSURL *url;
@property (nonatomic, readonly) NSString *result;

/**
 * Looks for a patch for a bundle of this phone. Without patches from the server it does nothing and returns nil.
 *
 * @param patches     the list of the server, of any type
 * @param bundlePaths the bundle of the installed update and the one in the app, each only if there is one
 */
+ (CodePushBundlePatch *)patchInList:(id)patches
                          updateHash:(NSString *)updateHash
                        codePushPath:(NSString *)codePushPath
                         bundlePaths:(NSArray<NSString *> *)bundlePaths;

/**
 * Before the request for the patch. The process can end at any moment from there on, for example because the
 * server does not answer and the user closes the app. Then the next start must not do the same again. So each
 * update has one try.
 *
 * Only when the working folder of the download exists: the record is written next to it, in the CodePush folder, and
 * a new install does not have that folder yet.
 */
- (BOOL)startTryWithMaxSeconds:(NSTimeInterval)maxSeconds error:(NSError **)error;

/** For the download. A server that sends a little all the time never runs into the limit for one read. */
- (BOOL)checkTime:(NSError **)error;

/**
 * Replaces the patch in the unzipped update by the bundle.
 *
 * @param workingFolder gets a temporary file. The caller deletes it.
 */
- (BOOL)applyInFolder:(NSString *)unzippedFolder
        workingFolder:(NSString *)workingFolder
expectedBundleFileName:(NSString *)expectedBundleFileName
                error:(NSError **)error;

/** After all checks of the update. */
- (void)succeeded;

/** The full update follows. */
- (void)failed:(NSError *)error;

@end
