const assert = require("node:assert");
const { test } = require("node:test");
const { load } = require("./load-codepush");

const GET = 0;
const POST = 2;

// What React Native has: a fetch with the mark of whatwg-fetch, whose answer needs a native module for its text.
function reactNative() {
  const calls = { fetch: 0, text: 0, requests: [] };
  const fetch = async () => {
    calls.fetch++;
    return { status: 200, text: async () => { calls.text++; return "by fetch"; } };
  };
  fetch.polyfill = true;

  class XMLHttpRequest {
    headers = {};
    open(...args) { this.opened = args; }
    setRequestHeader(name, value) { this.headers[name] = value; }
    send() { calls.requests.push(this); }
    abort() { this.isAborted = true; this.onabort && this.onabort(); }
    answer(status, responseText) { Object.assign(this, { status, responseText }); this.onload(); }
  }
  return { calls, globals: { fetch, XMLHttpRequest } };
}

function request(os, verb, globals) {
  const adapter = load("request-fetch-adapter.js", { "react-native": { Platform: { OS: os } } }, globals);
  const result = {};
  result.done = adapter.request(verb, "http://localhost/check", (error, response) => {
    Object.assign(result, { error, response });
  });
  return result;
}

test("iOS: the update check does not call the native module that crashes", async () => {
  const { calls, globals } = reactNative();
  const result = request("ios", GET, globals);
  assert.strictEqual(calls.requests.length, 1);
  const [xhr] = calls.requests;
  assert.deepStrictEqual(xhr.opened, ["GET", "http://localhost/check", true]);
  assert.strictEqual(xhr.responseType, "text");
  assert.strictEqual(xhr.headers["Accept"], "application/json");
  assert.strictEqual(xhr.headers["X-CodePush-Plugin-Name"], "@updatetheapp/react-native-code-push");

  xhr.answer(200, "{}");
  await result.done;
  assert.deepStrictEqual({ ...result.response }, { statusCode: 200, body: "{}" });
  assert.deepStrictEqual([calls.fetch, calls.text], [0, 0]);
});

test("iOS: the update check keeps the status of a refusal", async () => {
  const { calls, globals } = reactNative();
  const result = request("ios", GET, globals);
  assert.strictEqual(calls.requests.length, 1);
  calls.requests[0].answer(404, "not found");
  await result.done;
  assert.deepStrictEqual({ ...result.response }, { statusCode: 404, body: "not found" });
});

test("iOS: the update check fails with the message of fetch when there is no network", async () => {
  for (const [event, message] of [["onerror", "Network request failed"], ["ontimeout", "Network request timed out"]]) {
    const { calls, globals } = reactNative();
    const result = request("ios", GET, globals);
    assert.strictEqual(calls.requests.length, 1);
    calls.requests[0][event]();
    await result.done;
    assert.strictEqual(result.error.message, message);
  }
});

test("iOS: an update check without an answer is ended after 60 seconds", async () => {
  const { calls, globals } = reactNative();
  let timeout;
  const result = request("ios", GET, { ...globals, setTimeout: (run) => { timeout = run; }, clearTimeout() {} });
  assert.strictEqual(calls.requests.length, 1);
  timeout();
  await result.done;
  assert.strictEqual(result.error.message, "The server did not answer within 60 seconds.");
  assert.strictEqual(calls.requests[0].isAborted, true);
});

test("iOS: an app with its own fetch is not bypassed", async () => {
  const { calls, globals } = reactNative();
  const original = globals.fetch;
  const result = request("ios", GET, { ...globals, fetch: (...args) => original(...args) });
  await result.done;
  assert.deepStrictEqual({ ...result.response }, { statusCode: 200, body: "by fetch" });
  assert.strictEqual(calls.requests.length, 0);
});

test("a report and Android use fetch as before", async () => {
  for (const [os, verb] of [["ios", POST], ["android", GET], ["android", POST]]) {
    const { calls, globals } = reactNative();
    await request(os, verb, globals).done;
    assert.deepStrictEqual([calls.fetch, calls.requests.length], [1, 0], `${os} ${verb}`);
  }
});
