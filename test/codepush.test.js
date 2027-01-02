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
      "./code-push-sdk/acquisition-sdk": { AcquisitionManager },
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

// The body that the server gets.
async function reportedBody(statusReport) {
  const requests = [];
  const codePush = loadCodePush(fakeNative({
    getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0.0", serverUrl: "https://server.test/", clientUniqueId: "id" }),
    getNewStatusReport: async () => statusReport,
    setLatestRollbackInfo: async () => {}
  }), null, { fetch: async (url, options) => { requests.push({ url, body: options.body }); return { status: 200, text: async () => "" }; } });

  await codePush.notifyAppReady();
  for (let i = 0; i < 5; i++) await new Promise(setImmediate);

  assert.strictEqual(requests.length, 1);
  assert.match(requests[0].url, /^https:\/\/server\.test\/v0\.1\/public\/codepush\/report_status\/deploy$/);
  return requests[0].body;
}

test("the error of a failed update is one more field of the report", async () => {
  const report = { status: "DeploymentFailed", package: { label: "v1", appVersion: "1.0.0", packageHash: "hash", deploymentKey: "key" } };
  const failure = { reason: "crashed", name: "TypeError", message: "x is not a function", stack: "f@index.android.bundle:1:2" };

  const without = await reportedBody(report);
  const withError = await reportedBody({ ...report, failure });

  assert.strictEqual(without, '{"app_version":"1.0.0","deployment_key":"key","client_unique_id":"id","label":"v1","status":"DeploymentFailed","previous_deployment_key":"app-key"}');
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

// ---- a start without a network

const settle = () => new Promise((resolve) => setTimeout(resolve, 5));

function offline({ report = { appVersion: "1.0" }, error = new TypeError("Network request failed"), answer } = {}) {
  const logged = [];
  const saved = [];
  const resume = [];
  const codePush = load("CodePush.js", {
    "react-native": {
      NativeModules: {
        CodePush: fakeNative({
          getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0", serverUrl: "https://updates.test/" }),
          getNewStatusReport: async () => report,
          saveStatusReportForRetry: (value) => saved.push(value)
        })
      },
      AppState: { addEventListener: (event, run) => { resume.push(run); return { remove() {} }; } },
      Platform: { OS: "android" }
    },
    "hoist-non-react-statics": (component) => component,
    "./AlertAdapter": {}
  }, {
    console: { log: (line) => logged.push(line.replace("[CodePush] ", "")) },
    fetch: async () => { if (answer) return answer; throw error; }
  });
  return { codePush, logged, saved, resume };
}

test("a start without a network says once that the server was not reached", async () => {
  const { codePush, logged, saved, resume } = offline();
  await assert.rejects(codePush.sync(), /Network request failed/);
  await settle();
  await resume[0]("active"); // Android sends this at the start too.
  await settle();

  assert.deepStrictEqual(logged.filter((line) => /unknown error|failed:/i.test(line)), []);
  assert.deepStrictEqual(logged.filter((line) => line.includes("not reached")),
    ["The update server was not reached (Network request failed). The app goes on with the version it has."]);
  assert.strictEqual(logged.filter((line) => line.includes("It is kept")).length, 1);
  assert.strictEqual(saved.length, 2);
});

test("without a network an app with its own callback gets the same status as before", async () => {
  const { codePush } = offline();
  const statuses = [];
  await assert.rejects(codePush.sync({}, (status) => statuses.push(status)));
  assert.deepStrictEqual(statuses, [codePush.SyncStatus.CHECKING_FOR_UPDATE, codePush.SyncStatus.UNKNOWN_ERROR]);
});

test("an answer with an error is still an unknown error, and a failed report", async () => {
  const { codePush, logged } = offline({ answer: { status: 500, text: async () => "broken" } });
  await assert.rejects(codePush.sync(), /500: broken/);
  await settle();
  assert.deepStrictEqual(logged.filter((line) => !/^(Checking|Reporting)/.test(line)).sort(),
    ["500: broken", "An unknown error occurred.", 'Report status failed: {"appVersion":"1.0"}']);
});

// ---- the key given to sync()

// failures: so many reports get no answer.
function reportsOf({ config, report, library, failures = 0 } = {}) {
  const sent = [];
  class AcquisitionManager {
    constructor(requester, { deploymentKey }) { this.deploymentKey = deploymentKey; }
    queryUpdateWithCurrentPackage(queryPackage, callback) { callback(null, null); }
    reportStatusDeploy(deployedPackage, status, previousLabel, previousDeploymentKey, callback) {
      sent.push([this.deploymentKey, previousDeploymentKey]);
      callback(failures-- > 0 ? new Error("no answer") : null);
    }
  }
  const saved = [];
  const recorded = [];
  const resume = [];
  const codePush = loadCodePush(fakeNative({
    getConfiguration: async () => ({ appVersion: "1.0.0", ...config }),
    getNewStatusReport: async () => report,
    saveStatusReportForRetry: (value) => saved.push(value),
    recordStatusReported: (value) => recorded.push(value),
    ...(library && {
      getLibraryValue: async (key) => library.has(key) ? library.get(key) : null,
      setLibraryValue: async (key, value) => { library.set(key, value); return true; }
    })
  }), AcquisitionManager, { resume });
  return { codePush, sent, saved, recorded, resume };
}

const newApp = { appVersion: "1.0.0" };
const firstUpdate = { status: "DeploymentSucceeded", package: { label: "v1", deploymentKey: "sync-key" }, previousLabelOrAppVersion: "1.0.0" };

test("a new store version is reported with the key given to sync()", async () => {
  for (const [config, library] of [[{ deploymentKey: "app-key" }, new Map()], [{}, new Map()], [{}, undefined]]) {
    const { codePush, sent, saved } = reportsOf({ config, library, report: newApp });
    await codePush.sync({ deploymentKey: "sync-key" });
    await settle();
    assert.deepStrictEqual(sent.map(([key]) => key), ["sync-key"]);
    assert.deepStrictEqual(saved, []);
  }
});

test("an older native part reports a new store version with the key of the app", async () => {
  const { codePush, sent } = reportsOf({ config: { deploymentKey: "app-key" }, report: newApp });
  await codePush.sync({ deploymentKey: "sync-key" });
  await settle();
  assert.deepStrictEqual(sent, [["app-key", "app-key"]]);
});

test("a retry goes to the deployment of the first try", async () => {
  for (const [config, firstKey, key] of [[{ deploymentKey: "app-key" }, undefined, "app-key"], [{ deploymentKey: "app-key" }, "sync-key", "sync-key"], [{}, "sync-key", "sync-key"]]) {
    const { codePush, sent, resume } = reportsOf({ config, library: new Map(), report: newApp, failures: 1 });
    await codePush.sync({ deploymentKey: firstKey });
    await settle();
    await codePush.sync({ deploymentKey: "staging" });
    await resume[0]("active");
    await settle();
    assert.deepStrictEqual(sent, Array(2).fill([key, config.deploymentKey || key]));
  }
});

test("a key that cannot be saved does not send the report again", async () => {
  const { codePush, sent, saved, recorded } = reportsOf({
    config: { deploymentKey: "app-key" }, report: newApp, library: { has: () => false, set() { throw new Error("no space"); } }
  });
  await codePush.sync({ deploymentKey: "sync-key" });
  await settle();
  assert.deepStrictEqual([sent.length, saved, recorded], [1, [], [newApp]]);
});

// What 9.1.0-beta.2 sends, for an app that gives no key to sync() and keeps the one of its configuration.
test("an app without a key in sync() sends the same as before", async () => {
  const library = new Map();
  const bodies = [];
  const update = { label: "v1", appVersion: "1.0.0", deploymentKey: "app-key", packageHash: "hash1" };
  for (const report of [
    { appVersion: "1.0.0" },
    { status: "DeploymentSucceeded", package: update, previousLabelOrAppVersion: "1.0.0" },
    { status: "DeploymentFailed", package: update },
    { appVersion: "1.1.0", previousLabelOrAppVersion: "v1", previousDeploymentKey: "app-key" },
    { appVersion: "1.2.0", previousLabelOrAppVersion: "1.1.0" }
  ]) {
    const codePush = loadCodePush(fakeNative({
      getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: report.appVersion || "1.0.0", clientUniqueId: "phone-1", serverUrl: "https://updates.test/" }),
      getNewStatusReport: async () => report,
      setLatestRollbackInfo: async () => {},
      getLibraryValue: async (key) => library.has(key) ? library.get(key) : null,
      setLibraryValue: async (key, value) => { library.set(key, value); return true; }
    }), null, {
      fetch: async (url, { method, body }) => {
        if (method === "POST") bodies.push(body);
        return { status: 200, text: async () => '{"update_info":{"is_available":false}}' };
      }
    });
    await codePush.sync();
    await settle();
  }
  assert.deepStrictEqual(bodies, [
    '{"app_version":"1.0.0","deployment_key":"app-key","client_unique_id":"phone-1","previous_deployment_key":"app-key"}',
    '{"app_version":"1.0.0","deployment_key":"app-key","client_unique_id":"phone-1","label":"v1","status":"DeploymentSucceeded","previous_label_or_app_version":"1.0.0","previous_deployment_key":"app-key"}',
    '{"app_version":"1.0.0","deployment_key":"app-key","client_unique_id":"phone-1","label":"v1","status":"DeploymentFailed","previous_deployment_key":"app-key"}',
    '{"app_version":"1.1.0","deployment_key":"app-key","client_unique_id":"phone-1","previous_label_or_app_version":"v1","previous_deployment_key":"app-key"}',
    '{"app_version":"1.2.0","deployment_key":"app-key","client_unique_id":"phone-1","previous_label_or_app_version":"1.1.0","previous_deployment_key":"app-key"}'
  ]);
});

test("a new store version is reported with the key of the app when sync() has none", async () => {
  const { codePush, sent } = reportsOf({ config: { deploymentKey: "app-key" }, report: newApp });
  await codePush.sync();
  await settle();
  assert.deepStrictEqual(sent, [["app-key", "app-key"]]);
});

test("the first update names the deployment that got the report of the store version", async () => {
  const config = { deploymentKey: "app-key" };
  for (const [keyAtFirst, previousKey] of [["sync-key", "sync-key"], [undefined, "app-key"]]) {
    const library = new Map();
    const first = reportsOf({ config, library, report: newApp });
    await first.codePush.sync({ deploymentKey: keyAtFirst });
    await settle();

    const second = reportsOf({ config, library, report: firstUpdate });
    await second.codePush.sync({ deploymentKey: "sync-key" });
    await settle();
    assert.deepStrictEqual(second.sent, [["sync-key", previousKey]]);
  }
});

test("an older native part names the deployment of the app as before", async () => {
  const { codePush, sent } = reportsOf({ config: { deploymentKey: "app-key" }, report: firstUpdate });
  await codePush.sync({ deploymentKey: "sync-key" });
  await settle();
  assert.deepStrictEqual(sent, [["sync-key", "app-key"]]);
});

test("the report of a failed update has its error and the key that got the report of the store version", async () => {
  const library = new Map();
  const bodies = [];
  const failure = { reason: "crashed", name: "TypeError", message: "x is not a function" };
  for (const report of [
    newApp,
    { status: "DeploymentFailed", package: { label: "v1", appVersion: "1.0.0", deploymentKey: "update-key", packageHash: "hash1" }, failure }
  ]) {
    const codePush = loadCodePush(fakeNative({
      getConfiguration: async () => ({ deploymentKey: "app-key", appVersion: "1.0.0", clientUniqueId: "phone-1", serverUrl: "https://updates.test/" }),
      getNewStatusReport: async () => report,
      setLatestRollbackInfo: async () => {},
      getLibraryValue: async (key) => library.has(key) ? library.get(key) : null,
      setLibraryValue: async (key, value) => { library.set(key, value); return true; }
    }), null, {
      fetch: async (url, { method, body }) => {
        if (method === "POST") bodies.push(JSON.parse(body));
        return { status: 200, text: async () => '{"update_info":{"is_available":false}}' };
      }
    });
    await codePush.sync({ deploymentKey: "sync-key" });
    await settle();
  }

  assert.strictEqual(bodies.length, 2);
  assert.deepStrictEqual(bodies[1], {
    app_version: "1.0.0", deployment_key: "update-key", client_unique_id: "phone-1", label: "v1",
    status: "DeploymentFailed", previous_deployment_key: "sync-key", failure
  });
});

// ---- the component with ON_APP_RESUME

function mount() {
  const listeners = new Set();
  const codePush = load("CodePush.js", {
    "react": { Component: class {}, createRef: () => ({ current: null }) },
    "react-native": {
      NativeModules: { CodePush: fakeNative() },
      AppState: { addEventListener: (event, run) => { listeners.add(run); return { remove: () => listeners.delete(run) }; } },
      Platform: { OS: "android" }
    },
    "./code-push-sdk/acquisition-sdk": {
      AcquisitionManager: class {
        queryUpdateWithCurrentPackage(queryPackage, callback) { callback(null, { updateAppVersion: true, appVersion: "2.0.0" }); }
      }
    },
    "hoist-non-react-statics": (component) => component,
    "./AlertAdapter": {}
  });
  const mismatches = [];
  const Component = codePush({ checkFrequency: codePush.CheckFrequency.ON_APP_RESUME })(class {});
  const component = new Component({});
  component.rootComponentRef.current = { codePushOnBinaryVersionMismatch: (update) => mismatches.push(update.appVersion) };
  component.componentDidMount();
  return { component, listeners, mismatches };
}

test("the check of ON_APP_RESUME calls codePushOnBinaryVersionMismatch too", async () => {
  const { listeners, mismatches } = mount();
  await settle();
  assert.deepStrictEqual(mismatches, ["2.0.0"]);
  listeners.forEach((run) => run("active"));
  await settle();
  assert.deepStrictEqual(mismatches, ["2.0.0", "2.0.0"]);
});

test("the listener of ON_APP_RESUME goes away with the component", async () => {
  const { component, listeners } = mount();
  await settle();
  assert.strictEqual(listeners.size, 1);
  component.componentWillUnmount && component.componentWillUnmount();
  assert.strictEqual(listeners.size, 0);
});
