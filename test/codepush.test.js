const assert = require("node:assert");
const { test } = require("node:test");
const { load, loadCodePush } = require("./load-codepush");

// A server without updates. It remembers the deployment key of each request.
function fakeServer() {
  const asked = [];
  const reported = [];
  class AcquisitionManager {
    constructor(requester, config) {
      this.deploymentKey = config.deploymentKey;
    }
    queryUpdateWithCurrentPackage(queryPackage, callback) {
      asked.push(this.deploymentKey);
      callback(null, null);
    }
    reportStatusDeploy(deployedPackage, status, previousLabel, previousDeploymentKey, callback) {
      reported.push(this.deploymentKey);
      callback(null);
    }
  }
  return { asked, reported, AcquisitionManager };
}

function fakeNative(overrides) {
  return {
    getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0.0" }),
    getUpdateMetadata: async () => null,
    getNewStatusReport: async () => "",
    notifyApplicationReady: async () => "",
    recordStatusReported() {},
    ...overrides
  };
}

test("a status report does not change the deployment of the next check", async () => {
  const server = fakeServer();
  const codePush = loadCodePush(fakeNative({
    getNewStatusReport: async () => ({ status: "DeploymentSucceeded", package: { label: "v1", deploymentKey: "other-key" } })
  }), server.AcquisitionManager);

  await codePush.notifyAppReady();
  await new Promise(setImmediate);
  await codePush.checkForUpdate();

  assert.deepStrictEqual(server.reported, ["other-key"]);
  assert.deepStrictEqual(server.asked, ["app-key"]);
});

test("the report of an old rollback does not change the deployment of the next check", async () => {
  const server = fakeServer();
  const codePush = loadCodePush(fakeNative({
    getNewStatusReport: async () => ({ status: "DeploymentFailed", package: { label: "v1", packageHash: "hash", deploymentKey: "old-key" } }),
    setLatestRollbackInfo: async () => {}
  }), server.AcquisitionManager);

  await codePush.notifyAppReady();
  await new Promise(setImmediate);
  await codePush.checkForUpdate();

  assert.deepStrictEqual(server.reported, ["old-key"]);
  assert.deepStrictEqual(server.asked, ["app-key"]);
});

test("notifyAppReady tries again after an error", async () => {
  let calls = 0;
  const codePush = loadCodePush(fakeNative({
    notifyApplicationReady: async () => {
      calls++;
      if (calls === 1) throw new Error("no free space");
    }
  }), fakeServer().AcquisitionManager);

  await assert.rejects(codePush.notifyAppReady(), /no free space/);
  await codePush.notifyAppReady();
  await codePush.notifyAppReady();

  assert.strictEqual(calls, 2);
});

test("two calls of notifyAppReady at the same time share one attempt", async () => {
  let calls = 0;
  const codePush = loadCodePush(fakeNative({
    notifyApplicationReady: async () => { calls++; }
  }), fakeServer().AcquisitionManager);

  await Promise.all([codePush.notifyAppReady(), codePush.notifyAppReady()]);

  assert.strictEqual(calls, 1);
});

for (const [name, packageHash] of [["null", null], ["missing", undefined], ["empty", ""]]) {
  test(`sync fails for an update with a hash that is ${name}, and loads nothing`, async () => {
    class AcquisitionManager {
      queryUpdateWithCurrentPackage(queryPackage, callback) {
        callback(null, { label: "v1", packageHash, downloadUrl: "https://updates.test/package" });
      }
    }
    let downloads = 0;
    const codePush = loadCodePush(fakeNative({
      getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0.0", packageHash: "binary" }),
      isFailedUpdate: async () => false,
      downloadUpdate: async () => { downloads++; throw new Error("loaded"); }
    }), AcquisitionManager);
    const statuses = [];

    await assert.rejects(codePush.sync({}, (status) => statuses.push(status)), /without a package hash/);

    assert.strictEqual(statuses.at(-1), codePush.SyncStatus.UNKNOWN_ERROR);
    assert.strictEqual(downloads, 0);
  });
}

// The native part can be older than this JavaScript, because an update over CodePush brings only the JavaScript.
for (const isOld of [false, true]) {
  test(`a failed update is ignored with its reason, with ${isOld ? "an older" : "this"} native part`, async () => {
    const lines = [];
    class AcquisitionManager {
      queryUpdateWithCurrentPackage(queryPackage, callback) {
        callback(null, { packageHash: "refused", downloadUrl: "https://updates.test/package" });
      }
    }
    const failure = { reason: "signature_missing", time: 1, count: 1 };
    const native = fakeNative({
      isFailedUpdate: async () => true,
      ...(!isOld && { getFailedUpdate: async (hash) => hash === "refused" ? failure : null, clearFailedUpdate: async () => true })
    });
    const codePush = load("CodePush.js", {
      "react-native": { NativeModules: { CodePush: native }, AppState: {}, Platform: { OS: "android" } },
      "code-push/script/acquisition-sdk": { AcquisitionManager },
      "hoist-non-react-statics": (component) => component,
      "./AlertAdapter": {}
    }, { console: { log: (line) => lines.push(line) } });

    assert.strictEqual(await codePush.sync(), codePush.SyncStatus.UP_TO_DATE);

    const line = lines.find((text) => text.includes("ignored"));
    assert.ok(line.includes(isOld ? "(reason unknown)" : "(signature_missing)"), line);
    assert.doesNotMatch(line, /rolled back/);
    assert.deepStrictEqual(await codePush.getFailedUpdate("refused"), isOld ? null : failure);
    assert.strictEqual(await codePush.clearFailedUpdate("refused"), !isOld);
  });
}

// It writes the body as the real class does.
class SendingAcquisitionManager {
  constructor(requester, config) {
    Object.assign(this, { requester, config });
  }
  reportStatusDeploy(deployedPackage, status, previousLabel, previousDeploymentKey, callback) {
    const body = { deployment_key: this.config.deploymentKey, label: deployedPackage.label, status };
    this.requester.request(2, this.config.serverUrl + "report_status/deploy", JSON.stringify(body), callback);
  }
}

// The body that the server gets.
async function reportedBody(statusReport) {
  const requests = [];
  const codePush = load("CodePush.js", {
    "react-native": {
      NativeModules: { CodePush: fakeNative({
        getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0.0", serverUrl: "https://server.test/", clientUniqueId: "id" }),
        getNewStatusReport: async () => statusReport,
        setLatestRollbackInfo: async () => {}
      }) },
      AppState: { addEventListener: () => ({ remove() {} }) },
      Platform: { OS: "android" }
    },
    "code-push/script/acquisition-sdk": { AcquisitionManager: SendingAcquisitionManager },
    "hoist-non-react-statics": (component) => component,
    "./AlertAdapter": {}
  }, { fetch: async (url, options) => { requests.push({ url, body: options.body }); return { status: 200, text: async () => "" }; } });

  await codePush.notifyAppReady();
  for (let i = 0; i < 5; i++) await new Promise(setImmediate);

  assert.strictEqual(requests.length, 1);
  assert.match(requests[0].url, /^https:\/\/server\.test\/report_status\/deploy$/);
  return requests[0].body;
}

test("the error of a failed update is one more field of the report", async () => {
  const report = { status: "DeploymentFailed", package: { label: "v1", appVersion: "1.0.0", packageHash: "hash", deploymentKey: "key" } };
  const failure = { reason: "crashed", name: "TypeError", message: "x is not a function", stack: "f@index.android.bundle:1:2" };

  const without = await reportedBody(report);
  const withError = await reportedBody({ ...report, failure });

  assert.strictEqual(without, '{"deployment_key":"key","label":"v1","status":"DeploymentFailed"}');
  assert.deepStrictEqual(JSON.parse(withError), { ...JSON.parse(without), failure });
});

test("the small store takes only strings and never rejects", async () => {
  const values = {};
  const codePush = loadCodePush(fakeNative({
    setLibraryValue: async (key, value) => { value === null ? delete values[key] : values[key] = value; return true; },
    getLibraryValue: async (key) => key in values ? values[key] : null
  }), fakeServer().AcquisitionManager);

  assert.strictEqual(await codePush.setLibraryValue("a", "1"), true);
  assert.strictEqual(await codePush.getLibraryValue("a"), "1");
  for (const [key, value] of [["a", 2], ["a", undefined], ["a", {}], [1, "1"], [null, "1"]]) {
    assert.strictEqual(await codePush.setLibraryValue(key, value), false);
  }
  assert.deepStrictEqual(values, { a: "1" });
  assert.strictEqual(await codePush.getLibraryValue(1), null);
  assert.strictEqual(await codePush.setLibraryValue("a", null), true);
  assert.strictEqual(await codePush.getLibraryValue("a"), null);
});

test("without the small store in the native part nothing is saved", async () => {
  const codePush = loadCodePush(fakeNative({}), fakeServer().AcquisitionManager);

  assert.strictEqual(await codePush.setLibraryValue("a", "1"), false);
  assert.strictEqual(await codePush.getLibraryValue("a"), null);
});
