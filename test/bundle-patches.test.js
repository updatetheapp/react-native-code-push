// The patches in the answer of the update check. The answers go through the real request adapter and the real SDK.
const assert = require("node:assert");
const { test } = require("node:test");
const { load } = require("./load-codepush");

const CONFIG = { serverUrl: "https://updates.test/", appVersion: "1.2.3", deploymentKey: "app-key", clientUniqueId: "phone-1" };
const UPDATE_INFO = { is_available: true, label: "v8", package_hash: "hash8", download_url: "https://files.test/8" };
const PATCH = { version: 1, base_hash: "abc", url: "https://files.test/8.patch" };
const PASSED_ON = '[{"version":1,"baseHash":"abc","url":"https://files.test/8.patch"}]';

// answer: a body, or an Error for no connection. Gives what the SDK makes of it, the patches and the requests.
async function check(answer, options) {
  const { nativeVersion, status } = { nativeVersion: 1, status: 200, ...options };
  const requests = [];
  const parsed = [];
  const fetch = async (url, options) => {
    requests.push(JSON.stringify([url, options.method, options.headers, options.body]));
    if (answer instanceof Error) throw answer;
    return { status, text: async () => answer };
  };
  const countingJson = { stringify: JSON.stringify, parse: (text) => { parsed.push(text); return JSON.parse(text); } };
  const globals = { fetch, JSON: countingJson };
  const adapter = load("request-fetch-adapter.js", {}, globals);
  const { requestAdapter, getBundlePatches } = load("bundle-patches.js", {}, globals)(adapter, nativeVersion);
  const { AcquisitionManager } = load("code-push-sdk/acquisition-sdk.js", {}, globals);

  const results = [];
  const manager = new AcquisitionManager(requestAdapter, CONFIG);
  manager.queryUpdateWithCurrentPackage({ appVersion: "1.2.3" }, (error, update) => results.push([error && error.message, update]));
  await new Promise((resolve) => setTimeout(resolve, 5));
  return {
    result: JSON.stringify(results), patches: JSON.stringify(getBundlePatches()), requests: JSON.stringify(requests),
    parsed: parsed.length, isSameAdapter: requestAdapter === adapter
  };
}

const answerWith = (bundlePatches) => JSON.stringify({ update_info: { ...UPDATE_INFO, bundle_patches: bundlePatches } });
const WITHOUT = JSON.stringify({ update_info: UPDATE_INFO });

test("the patches of the answer are there for the native code", async () => {
  assert.strictEqual((await check(answerWith([PATCH]))).patches, PASSED_ON);
});

test("the request and the update stay the same with patches", async () => {
  const before = await check(WITHOUT, { nativeVersion: undefined });
  const after = await check(answerWith([PATCH]));
  assert.match(before.result, /^\[\[null,\{.*"packageHash":"hash8"/);
  assert.strictEqual(after.result, before.result);
  assert.strictEqual(after.requests, before.requests);
});

test("an answer without patches is not parsed a second time", async () => {
  const { patches, parsed } = await check(WITHOUT);
  assert.strictEqual(patches, undefined);
  assert.strictEqual(parsed, 1);
});

for (const nativeVersion of [undefined, null, "1", true]) {
  test(`an older native part gets no patches: ${JSON.stringify(nativeVersion)}`, async () => {
    const { patches, parsed, isSameAdapter } = await check(answerWith([PATCH]), { nativeVersion });
    assert.strictEqual(patches, undefined);
    assert.strictEqual(parsed, 1);
    assert.ok(isSameAdapter);
  });
}

test("only the entries that are not right are skipped, also a null", async () => {
  const wrong = [null, 1, "text", [], {}, { ...PATCH, version: "1" }, { ...PATCH, version: 1.5 }, { ...PATCH, version: null },
    { ...PATCH, base_hash: 1 }, { ...PATCH, base_hash: null }, { ...PATCH, url: null }, { version: 1, base_hash: "abc" }];
  assert.strictEqual((await check(answerWith([...wrong, PATCH, null]))).patches, PASSED_ON);
  for (const entry of wrong) {
    assert.strictEqual((await check(answerWith([entry]))).patches, undefined, JSON.stringify(entry));
  }
});

test("the native code decides about the version, and gets no unknown field", async () => {
  const { patches } = await check(answerWith([{ ...PATCH, version: 2, more: null }, PATCH]));
  assert.strictEqual(patches, PASSED_ON.replace("[", '[{"version":2,"baseHash":"abc","url":"https://files.test/8.patch"},'));
});

const unusable = {
  "a list of another type": answerWith({ 0: PATCH }),
  "a null for the list": answerWith(null),
  "an empty list": answerWith([]),
  "no update_info": JSON.stringify({ bundle_patches: [PATCH] }),
  "a null for update_info": JSON.stringify({ update_info: null, bundle_patches: [PATCH] }),
  "a null": "null",
  "no JSON": "bundle_patches",
  "only the name in a text": JSON.stringify({ update_info: { ...UPDATE_INFO, description: "bundle_patches" } }),
  "nothing": "",
  "no connection": new Error("no connection")
};
for (const [name, answer] of Object.entries(unusable)) {
  test(`without usable patches the SDK gets the same answer once: ${name}`, async () => {
    const { result, patches } = await check(answer);
    assert.strictEqual(patches, undefined);
    assert.strictEqual(result, (await check(answer, { nativeVersion: undefined })).result);
    assert.strictEqual(JSON.parse(result).length, 1);
  });
}

test("an error of the server stays an error", async () => {
  const { result } = await check(answerWith([PATCH]), { status: 503 });
  assert.match(result, /^\[\["503: /);
});

test("a report with a body goes through with all its arguments", () => {
  const calls = [];
  const adapter = { request(...args) { calls.push([this === adapter, ...args]); args[args.length - 1](null, { statusCode: 200, body: "" }); return "done"; } };
  const { requestAdapter } = load("bundle-patches.js")(adapter, 1);
  const answers = [];
  assert.strictEqual(requestAdapter.request(2, "https://updates.test/", "{}", (...args) => answers.push(args)), "done");
  assert.deepStrictEqual(calls[0].slice(0, 4), [true, 2, "https://updates.test/", "{}"]);
  assert.strictEqual(calls[0].length, 5);
  assert.deepStrictEqual(answers, [[null, { statusCode: 200, body: "" }]]);
});
