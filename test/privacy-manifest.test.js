// The App Store refuses an upload when the app uses an API of Apple's list and no privacy manifest gives the reason.
const assert = require("node:assert");
const fs = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const { files } = require("../package.json");

const root = path.join(__dirname, "..");
const read = (file) => fs.readFileSync(path.join(root, file), "utf8");
const manifestPath = "ios/PrivacyInfo.xcprivacy";

test("the podspec puts the privacy manifest into the app", () => {
  const code = read("CodePush.podspec").replace(/^\s*#.*$/gm, "");
  const bundles = code.match(/s\.resource_bundles\s*=\s*\{([^}]*)\}/);
  assert.ok(bundles, "s.resource_bundles is missing");
  assert.ok(bundles[1].includes(`'${manifestPath}'`), "s.resource_bundles has no privacy manifest");
  assert.ok(files.includes(manifestPath), "the npm package has no privacy manifest");
});
