const assert = require("node:assert");
const { test } = require("node:test");
const { loadCodePush } = require("./load-codepush");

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
