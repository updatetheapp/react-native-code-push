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
 */
@interface CodePushBundlePatch : NSObject

@property (nonatomic, readonly) NSURL *url;

/**
 * The patch for a bundle of this phone, or nil. Without patches from the server it does nothing at all.
 *
 * @param bundlePaths the bundle of the installed update and the one in the app, each only if there is one
 */
+ (CodePushBundlePatch *)patchForUpdate:(NSDictionary *)updatePackage
                           codePushPath:(NSString *)codePushPath
                            bundlePaths:(NSArray<NSString *> *)bundlePaths;

/**
 * Replaces the patch in the unzipped update by the bundle.
 *
 * @param workingFolder gets a temporary file. The caller deletes it.
 */
- (BOOL)applyInFolder:(NSString *)unzippedFolder
        workingFolder:(NSString *)workingFolder
expectedBundleFileName:(NSString *)expectedBundleFileName
                error:(NSError **)error;

@end
