// What the library sends to the update server, byte for byte, and what it makes of the answers.
// Everything is compared as text, so the order of the fields counts too.
const assert = require("node:assert");
const { test } = require("node:test");
const { loadCodePush } = require("./load-codepush");
const { version } = require("../package.json");

const HEADERS = JSON.stringify({
  "Accept": "application/json",
  "Content-Type": "application/json",
  "X-CodePush-Plugin-Name": "@updatetheapp/react-native-code-push",
  "X-CodePush-Plugin-Version": version,
  "X-CodePush-SDK-Version": "4.2.3"
});

const CONFIG = { appVersion: "1.2.3", clientUniqueId: "phone-1", deploymentKey: "app-key", serverUrl: "https://updates.test/" };
const NO_UPDATE = { update_info: { is_available: false } };
const UPDATE = {
  update_info: {
    is_available: true, is_mandatory: true, description: "Fix \u00e4", label: "v8", package_hash: "hash8", package_size: 1234,
    target_binary_range: "1.2.x", download_url: "https://files.test/8", should_run_binary_version: false, not_known: 1
  }
};

// answers: one for each request, the last one stays. A number is a status, { status, json } an
// answer with a status, an Error is no connection.
function start({ answers = [NO_UPDATE], config, installed = null, report = "", os } = {}) {
  const requests = [];
  const recorded = [];
  const saved = [];
  const logged = [];
  const fetch = async (url, { method, headers, body }) => {
    requests.push({ url, method, headers: JSON.stringify(headers), body });
    const answer = answers[Math.min(requests.length, answers.length) - 1];
    if (answer instanceof Error) throw answer;
    if (typeof answer === "number") return { status: answer, text: async () => "the reason" };
    if (answer.json) return { status: answer.status, text: async () => JSON.stringify(answer.json) };
    return { status: 200, text: async () => typeof answer === "string" ? answer : JSON.stringify(answer) };
  };
  const codePush = loadCodePush({
    getConfiguration: async () => ({ ...CONFIG, ...config }),
    getUpdateMetadata: async () => installed,
    getNewStatusReport: async () => report,
    notifyApplicationReady: async () => "",
    isFailedUpdate: async () => false,
    isFirstRun: async () => false,
    setLatestRollbackInfo: async () => {},
    recordStatusReported: (value) => recorded.push(value),
    saveStatusReportForRetry: (value) => saved.push(value),
    downloadUpdate: async (update) => update
  }, null, { os, fetch, console: { log: (line) => logged.push(line) } });
  return { codePush, requests, recorded, saved, logged };
}

async function report(options) {
  const app = start(options);
  await app.codePush.notifyAppReady();
  await settle();
  return app;
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 5));
const CHECK = "https://updates.test/v0.1/public/codepush/update_check?";
const DEPLOY = "https://updates.test/v0.1/public/codepush/report_status/deploy";
const DOWNLOAD = "https://updates.test/v0.1/public/codepush/report_status/download";

// ---- requests

const checks = {
  "the app of the store": [{}, "deployment_key=app-key&app_version=1.2.3&client_unique_id=phone-1"],
  "the app of the store, Android does not send its hash":
    [{ config: { packageHash: "binary" } }, "deployment_key=app-key&app_version=1.2.3&client_unique_id=phone-1"],
  "the app of the store, iOS sends its hash":
    [{ os: "ios", config: { packageHash: "binary" } }, "deployment_key=app-key&app_version=1.2.3&package_hash=binary&client_unique_id=phone-1"],
  "an installed update":
    [{ installed: { appVersion: "1.2.0", packageHash: "hash7", label: "v7" } },
      "deployment_key=app-key&app_version=1.2.0&package_hash=hash7&label=v7&client_unique_id=phone-1"],
  "characters that a URL does not allow":
    [{ config: { deploymentKey: "a b/c&d=\u00e4", clientUniqueId: "1+2'(3)" } },
      "deployment_key=a%20b%2Fc%26d%3D%C3%A4&app_version=1.2.3&client_unique_id=1%2B2'(3)"],
  "no id of the phone": [{ config: { clientUniqueId: null } }, "deployment_key=app-key&app_version=1.2.3"],
  "ignoreAppVersion":
    [{ config: { ignoreAppVersion: true } }, "deployment_key=app-key&app_version=1.2.3&is_companion=true&client_unique_id=phone-1"],
  // The & at the start comes from Microsoft's code. Servers know it.
  "no deployment key": [{ config: { deploymentKey: null } }, "&app_version=1.2.3&client_unique_id=phone-1"]
};

for (const [name, [options, query]] of Object.entries(checks)) {
  test(`update check: ${name}`, async () => {
    const { codePush, requests } = start(options);
    await codePush.checkForUpdate();
    assert.deepStrictEqual(requests, [{ url: CHECK + query, method: "GET", headers: HEADERS, body: null }]);
  });
}

test("update check: another deployment key, and a server address without a slash at the end", async () => {
  const { codePush, requests } = start({ config: { serverUrl: "https://updates.test/sub" } });
  await codePush.checkForUpdate("other-key");
  assert.deepStrictEqual(requests.map(({ url }) => url),
    ["https://updates.test/sub/v0.1/public/codepush/update_check?deployment_key=other-key&app_version=1.2.3&client_unique_id=phone-1"]);
});

const installed = { label: "v8", appVersion: "1.2.0", deploymentKey: "update-key", packageHash: "hash8", description: "not sent" };
const reports = {
  "the first start of an app": [{ report: { appVersion: "1.2.3" } },
    '{"app_version":"1.2.3","deployment_key":"app-key","client_unique_id":"phone-1","previous_deployment_key":"app-key"}'],
  "a new app over an old one": [{ report: { appVersion: "1.2.3", previousLabelOrAppVersion: "1.1.0", previousDeploymentKey: "old-key" } },
    '{"app_version":"1.2.3","deployment_key":"app-key","client_unique_id":"phone-1","previous_label_or_app_version":"1.1.0","previous_deployment_key":"old-key"}'],
  "an update that works": [{ report: { status: "DeploymentSucceeded", package: installed, previousLabelOrAppVersion: "v7", previousDeploymentKey: "old-key" } },
    '{"app_version":"1.2.0","deployment_key":"update-key","client_unique_id":"phone-1","label":"v8","status":"DeploymentSucceeded","previous_label_or_app_version":"v7","previous_deployment_key":"old-key"}'],
  "an update that was rolled back": [{ report: { status: "DeploymentFailed", package: installed } },
    '{"app_version":"1.2.0","deployment_key":"update-key","client_unique_id":"phone-1","label":"v8","status":"DeploymentFailed","previous_deployment_key":"app-key"}'],
  "no id of the phone": [{ config: { clientUniqueId: null }, report: { appVersion: "1.2.3" } },
    '{"app_version":"1.2.3","deployment_key":"app-key","previous_deployment_key":"app-key"}']
};

for (const os of ["android", "ios"]) {
  for (const [name, [options, body]] of Object.entries(reports)) {
    test(`deploy report, ${os}: ${name}`, async () => {
      const { requests, recorded, saved } = await report({ ...options, os });
      assert.deepStrictEqual(requests, [{ url: DEPLOY, method: "POST", headers: HEADERS, body }]);
      assert.deepStrictEqual([recorded, saved], [[options.report], []]);
    });
  }

  test(`download report, ${os}`, async () => {
    const { codePush, requests } = start({ os, answers: [UPDATE, 200] });
    await (await codePush.checkForUpdate()).download();
    await settle();
    assert.deepStrictEqual(requests.slice(1), [{
      url: DOWNLOAD, method: "POST", headers: HEADERS, body: '{"client_unique_id":"phone-1","deployment_key":"app-key","label":"v8"}'
    }]);
  });
}

// ---- answers

test("answer: an update", async () => {
  const update = await start({ answers: [UPDATE] }).codePush.checkForUpdate();
  assert.strictEqual(JSON.stringify(update), '{"deploymentKey":"app-key","description":"Fix \u00e4","label":"v8","appVersion":"1.2.3",' +
    '"isMandatory":true,"packageHash":"hash8","packageSize":1234,"downloadUrl":"https://files.test/8","isPending":false,"failedInstall":false}');
});

test("an update is saved with the version of the app, not with the range of the server", async () => {
  for (const os of ["android", "ios"]) {
    const installed = { appVersion: "1.2.3", packageHash: "hash7", label: "v7" };
    for (const options of [{}, { installed }]) {
      const { codePush } = start({ os, answers: [UPDATE, 200], ...options });
      const update = await codePush.checkForUpdate();
      // downloadUpdate of the fake gives back what the native code would save.
      assert.strictEqual((await update.download()).appVersion, CONFIG.appVersion);
    }
  }
});

test("answer: an update for another version of the app", async () => {
  const updates = [];
  const answer = { update_info: { is_available: true, update_app_version: true, target_binary_range: "2.0.0", label: "v9" } };
  const { codePush } = start({ answers: [answer] });
  assert.strictEqual(await codePush.checkForUpdate(null, (update) => updates.push(JSON.stringify(update))), null);
  assert.deepStrictEqual(updates, ['{"updateAppVersion":true,"appVersion":"2.0.0"}']);
});

for (const [name, answer] of Object.entries({ "no update": NO_UPDATE, "nothing about an update": {} })) {
  test(`answer: ${name}`, async () => {
    assert.strictEqual(await start({ answers: [answer] }).codePush.checkForUpdate(), null);
  });
}

const errors = {
  "refused": [404, "Error: 404: the reason"],
  "a redirect": [302, "Error: 302: the reason"],
  "server error": [503, "Error: 503: the reason"],
  "status 0": [0, `Error: Couldn't send request to ${CHECK}deployment_key=app-key&app_version=1.2.3&client_unique_id=phone-1, xhr.statusCode = 0 was returned. ` +
    "One of the possible reasons for that might be connection problems. Please, check your internet connection."],
  "no connection": [new Error("Network request failed"), "Error: Network request failed"]
};

for (const [name, [answer, message]] of Object.entries(errors)) {
  test(`answer: ${name}`, async () => {
    await assert.rejects(start({ answers: [answer] }).codePush.checkForUpdate(), (error) => String(error) === message);
  });

  test(`answer to a report: ${name}, the report is kept`, async () => {
    const { recorded, saved } = await report({ answers: [answer], report: { appVersion: "1.2.3" } });
    assert.deepStrictEqual([recorded, saved], [[], [{ appVersion: "1.2.3" }]]);
  });
}

const reportErrors = (logged) => logged.filter((line) => line.includes("Report download status failed"));

for (const [name, [answer]] of Object.entries(errors)) {
  test(`answer to a download report: ${name}, it is logged and the update is there`, async () => {
    const { codePush, logged } = start({ answers: [UPDATE, answer] });
    assert.strictEqual((await (await codePush.checkForUpdate()).download()).label, "v8");
    await settle();
    assert.deepStrictEqual(reportErrors(logged), [`[CodePush] Report download status failed: ${answer instanceof Error ? answer : `Error: ${answer}: the reason`}`]);
  });
}

for (const status of [201, 299]) {
  test(`answer: status ${status} is no error`, async () => {
    const { codePush, logged } = start({ answers: [{ status, json: UPDATE }, status] });
    const update = await codePush.checkForUpdate();
    assert.strictEqual(update.label, "v8");
    await update.download();
    await settle();
    assert.deepStrictEqual(reportErrors(logged), []);

    const { recorded, saved } = await report({ answers: [status], report: { appVersion: "1.2.3" } });
    assert.deepStrictEqual([recorded, saved], [[{ appVersion: "1.2.3" }], []]);
  });
}

test("answer: no JSON", async () => {
  await assert.rejects(start({ answers: ["<html>"] }).codePush.checkForUpdate(), { name: "SyntaxError" });
});

test("a report with a status that is not known is not sent", async () => {
  const unknown = { status: "Other", package: installed };
  const { requests, saved } = await report({ report: unknown });
  assert.deepStrictEqual([requests, saved], [[], [unknown]]);
});

// App Center is closed. Microsoft's code stops to ask it after one clear no.
for (const [serverUrl, status, count] of [
  ["https://codepush.appcenter.ms/", 404, 1],
  ["https://codepush.appcenter.ms/", 503, 2],
  ["https://codepush.appcenter.ms/", 429, 2],
  ["https://codepush.appcenter.ms/", 408, 2],
  ["https://updates.test/", 404, 2]
]) {
  test(`two checks at ${serverUrl} that answers ${status} send ${count}`, async () => {
    const { codePush, requests } = start({ answers: [status], config: { serverUrl } });
    await assert.rejects(codePush.checkForUpdate());
    if (count === 1) assert.strictEqual(await codePush.checkForUpdate(), null);
    else await assert.rejects(codePush.checkForUpdate());
    assert.strictEqual(requests.length, count);
  });
}
