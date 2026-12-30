// The App Store refuses an upload when the app uses an API of Apple's list and no privacy manifest gives the reason.
const assert = require("node:assert");
const fs = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const { files } = require("../package.json");

const root = path.join(__dirname, "..");
const read = (file) => fs.readFileSync(path.join(root, file), "utf8");
const manifestPath = "ios/PrivacyInfo.xcprivacy";
const manifest = read(manifestPath);

// Objective-C names of the APIs in https://developer.apple.com/documentation/bundleresources/describing-use-of-required-reason-api
const requiredReasonApis = {
  FileTimestamp: /NSFile(Modification|Creation)Date|fileModificationDate|fileCreationDate|NSURL(ContentModification|Creation)DateKey|\b[fl]?stat(at)?\(|getattrlist/,
  SystemBootTime: /systemUptime|mach_absolute_time/,
  DiskSpace: /NSFileSystem(Free)?Size|NSURLVolume(Available|Total)Capacity|\bf?statv?fs\(/,
  ActiveKeyboards: /activeInputModes/,
  UserDefaults: /NSUserDefaults/
};

test("the podspec puts the privacy manifest into the app", () => {
  const code = read("CodePush.podspec").replace(/^\s*#.*$/gm, "");
  const bundles = code.match(/s\.resource_bundles\s*=\s*\{([^}]*)\}/);
  assert.ok(bundles, "s.resource_bundles is missing");
  assert.ok(bundles[1].includes(`'${manifestPath}'`), "s.resource_bundles has no privacy manifest");
  assert.ok(files.includes(manifestPath), "the npm package has no privacy manifest");
});

test("the privacy manifest names the required reason APIs that the iOS code uses", () => {
  const folder = "ios/CodePush";
  const code = fs.readdirSync(path.join(root, folder))
    .filter((name) => /\.(h|mm?)$/.test(name))
    .map((name) => read(`${folder}/${name}`))
    .join("\n");
  const used = Object.keys(requiredReasonApis).filter((name) => requiredReasonApis[name].test(code));
  const named = [...manifest.matchAll(/NSPrivacyAccessedAPICategory(\w+)/g)].map((match) => match[1]);
  assert.deepStrictEqual(named.sort(), used.sort());
  // These two are for a library that only passes the API on to the app.
  assert.doesNotMatch(manifest, /0A2A\.1|C56D\.1/);
});

// Each update check sends the id of the installation, and the server counts the reports of each id.
test("the privacy manifest names the data that goes to the update server", () => {
  const collected = [...manifest.matchAll(/<string>NSPrivacyCollectedDataType(?!Purpose)(\w+)/g)].map((match) => match[1]);
  assert.deepStrictEqual(collected.sort(), ["DeviceID", "OtherDiagnosticData"]);
});
