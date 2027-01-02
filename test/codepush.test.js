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
