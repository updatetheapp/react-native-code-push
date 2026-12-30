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

// C617.1: dates of files in the container of the app. CA92.1: user defaults that only the app itself can read.
const reasons = { FileTimestamp: "C617.1", UserDefaults: "CA92.1" };

// Each update check sends the id of the installation, and each report the result of an update.
const collectedData = ["DeviceID", "OtherDiagnosticData"];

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

test("the reasons in this test are for the APIs that the iOS code uses", () => {
  const folder = "ios/CodePush";
  const code = fs.readdirSync(path.join(root, folder))
    .filter((name) => /\.(h|mm?)$/.test(name))
    .map((name) => read(`${folder}/${name}`))
    .join("\n");
  const used = Object.keys(requiredReasonApis).filter((name) => requiredReasonApis[name].test(code));
  assert.deepStrictEqual(used.sort(), Object.keys(reasons).sort());
});

// The whole text, so a wrong value, a missing one and a file that is cut off all fail.
test("the privacy manifest has exactly this content", () => {
  const withoutSpaces = (text) => text.replace(/\s+(?=<)|(?<=>)\s+/g, "").trim();
  const accessedApis = Object.entries(reasons).map(([api, reason]) => `
    <dict>
      <key>NSPrivacyAccessedAPIType</key>
      <string>NSPrivacyAccessedAPICategory${api}</string>
      <key>NSPrivacyAccessedAPITypeReasons</key>
      <array><string>${reason}</string></array>
    </dict>`);
  const collected = collectedData.map((type) => `
    <dict>
      <key>NSPrivacyCollectedDataType</key>
      <string>NSPrivacyCollectedDataType${type}</string>
      <key>NSPrivacyCollectedDataTypeLinked</key>
      <false />
      <key>NSPrivacyCollectedDataTypeTracking</key>
      <false />
      <key>NSPrivacyCollectedDataTypePurposes</key>
      <array>
        <string>NSPrivacyCollectedDataTypePurposeAppFunctionality</string>
        <string>NSPrivacyCollectedDataTypePurposeAnalytics</string>
      </array>
    </dict>`);

  assert.strictEqual(withoutSpaces(manifest), withoutSpaces(`
    <?xml version="1.0" encoding="UTF-8"?>
    <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
    <plist version="1.0">
      <dict>
        <key>NSPrivacyTracking</key>
        <false />
        <key>NSPrivacyCollectedDataTypes</key>
        <array>${collected.join("")}</array>
        <key>NSPrivacyTrackingDomains</key>
        <array />
        <key>NSPrivacyAccessedAPITypes</key>
        <array>${accessedApis.join("")}</array>
      </dict>
    </plist>`));
});
