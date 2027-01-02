/*
 * The answer of the update check can name patches for the JavaScript bundle next to the full update:
 *
 *   "bundle_patches": [{ "version": 1, "base_hash": "<SHA-256 of the old bundle>", "url": "https://..." }]
 *
 * The SDK drops every field that it does not know. So this reads the list from the same answer, on its way to the SDK.
 * It changes neither the request nor the answer, and whatever is wrong with the list, the full update stays.
 *
 * nativeVersion: what the native module says about patches. An older native part says nothing. Then the adapter
 * comes back as it is.
 */
module.exports = function collectBundlePatches(requestAdapter, nativeVersion) {
  if (typeof nativeVersion !== "number") {
    return { requestAdapter, getBundlePatches: () => undefined };
  }

  let bundlePatches;
  return {
    requestAdapter: {
      // The callback is the last argument. A request without a body has one argument less.
      request(...args) {
        const callback = args.pop();
        return requestAdapter.request(...args, (error, response) => {
          bundlePatches = readBundlePatches(response);
          callback(error, response);
        });
      }
    },
    // For the native code, after the answer of the update check. Undefined without a usable patch.
    getBundlePatches: () => bundlePatches
  };
};

function readBundlePatches(response) {
  try {
    if (!response.body.includes("bundle_patches")) {
      return undefined;
    }
    // The native code takes only the versions that it knows. New objects, so that no null and no unknown field gets there.
    const patches = JSON.parse(response.body).update_info.bundle_patches
      .filter((patch) => patch && Number.isInteger(patch.version) && typeof patch.base_hash === "string" && typeof patch.url === "string")
      .map(({ version, base_hash, url }) => ({ version, baseHash: base_hash, url }));
    return patches.length > 0 ? patches : undefined;
  } catch (error) {
    return undefined;
  }
}
