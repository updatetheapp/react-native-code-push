const assert = require("node:assert");
const { test } = require("node:test");
const { load } = require("./load-codepush");

const GET = 0;
const POST = 2;
const URL = "https://updates.test/update_check?app_version=1.0.0";

const turn = () => new Promise(setImmediate);

// An update check with the native methods for the second try. The test answers the requests itself, run() is the end
// of the 15 seconds. native: false for an older native part, ownFetch: true for an app with its own fetch.
function check({ os = "android", native = true, ownFetch = false, verb = GET, AbortController: Controller = AbortController } = {}) {
  const requests = [];
  const sent = [];
  const cancelled = [];
  const timers = [];
  const calls = [];
  const fetch = (url, { headers, signal } = {}) => new Promise((resolve, reject) => {
    requests.push({
      url, headers, signal,
      answer: (status, body = "") => resolve({ status, text: async () => body }),
      fail: () => reject(new TypeError("Network request failed"))
    });
  });
  if (!ownFetch) fetch.polyfill = true;
  // On iOS the library uses it for the update check, in place of fetch.
  class XMLHttpRequest {
    open(method, url) {
      this.headers = {};
      requests.push({
        url, headers: this.headers,
        answer: (status, body = "") => { this.status = status; this.response = Buffer.from(body); this.onload(); },
        fail: () => this.onerror()
      });
    }
    setRequestHeader(name, value) { this.headers[name] = value; }
    send() {}
    abort() {}
  }
  const CodePush = native ? {
    sendSecondTry: (id, url, headers) => new Promise((resolve, reject) => sent.push({ id, url, headers, resolve, reject })),
    cancelSecondTry: (id) => { cancelled.push(id); }
  } : { getConfiguration: async () => ({}) };
  const adapter = load("request-fetch-adapter.js", {
    "react-native": { Platform: { OS: os }, NativeModules: { CodePush } }
  }, {
    fetch, XMLHttpRequest, AbortController: Controller,
    setTimeout: (run) => timers.push(run) - 1,
    clearTimeout: (id) => { timers[id] = null; }
  });
  const ask = () => adapter.request(verb, URL, (error, response) => calls.push(error ? error.message : { ...response }));
  const run = async () => {
    const number = timers.findIndex(Boolean);
    const end = timers[number];
    timers[number] = null;
    end();
    await turn();
  };
  return { requests, sent, cancelled, timers, calls, done: ask(), ask, run };
}

for (const os of ["android", "ios"]) {
  test(`${os}: only the second try of an update check is native, with the same address and headers`, async () => {
    const { requests, sent, cancelled, calls, done, run } = check({ os });
    assert.deepStrictEqual([requests.length, sent.length], [1, 0]);
    await run();
    assert.deepStrictEqual([requests.length, sent.length], [1, 1]);

    assert.strictEqual(sent[0].url, requests[0].url);
    // React Native sends the names of fetch in lower case.
    assert.deepStrictEqual(Array.from(sent[0].headers, (header) => [...header]),
      Object.entries(requests[0].headers).map(([name, value]) => [name.toLowerCase(), value]));

    sent[0].resolve({ statusCode: 200, body: "\uFEFF{}" });
    await done;
    assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
    assert.deepStrictEqual(cancelled, []);
  });

  test(`${os}: a second try that could not start goes through fetch`, async () => {
    const { requests, sent, calls, done, run } = check({ os });
    await run();
    sent[0].resolve(null);
    await turn();
    assert.strictEqual(requests.length, 2);
    requests[1].answer(200, "{}");
    await done;
    assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
  });

  test(`${os}: an older native part and an app with its own fetch keep the second try of fetch`, async () => {
    for (const options of [{ native: false }, { ownFetch: true }]) {
      const { requests, sent, calls, done, run } = check({ os, ...options });
      await run();
      assert.deepStrictEqual([requests.length, sent.length], [2, 0]);
      requests[1].answer(200, "{}");
      await done;
      assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
    }
  });
}

test("an answer of the first try cancels the native one, and counts once", async () => {
  const { requests, sent, cancelled, calls, done, run } = check();
  await run();
  requests[0].answer(200, "{}");
  await done;
  assert.deepStrictEqual(cancelled, [sent[0].id]);
  sent[0].reject(new Error("Canceled"));
  await turn();
  assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
});

test("an answer of the native try ends the first one", async () => {
  const { requests, sent, done, run } = check();
  await run();
  sent[0].resolve({ statusCode: 200, body: "{}" });
  await done;
  assert.strictEqual(requests[0].signal.aborted, true);
});

test("a busy server or an error in the native try waits for the first one", async () => {
  for (const end of [
    (request) => request.resolve({ statusCode: 503, body: "" }),
    (request) => request.reject(new Error("timeout"))
  ]) {
    const { requests, sent, calls, done, run } = check();
    await run();
    end(sent[0]);
    await turn();
    assert.deepStrictEqual(calls, []);
    requests[0].answer(200, "{}");
    await done;
    assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
  }
});

test("without any answer the native try is cancelled after 30 seconds", async () => {
  const { sent, cancelled, calls, done, run } = check();
  await run();
  await run();
  await done;
  assert.deepStrictEqual(calls, ["The server did not answer within 30 seconds."]);
  assert.deepStrictEqual(cancelled, [sent[0].id]);
});

test("two update checks at the same time cancel only their own native try", async () => {
  const { requests, sent, cancelled, ask, done, run } = check();
  const other = ask();
  await run();
  await run();
  assert.notStrictEqual(sent[0].id, sent[1].id);
  requests[1].answer(200, "{}");
  await other;
  assert.deepStrictEqual(cancelled, [sent[1].id]);
  requests[0].answer(200, "{}");
  await done;
});

test("the native try works without an AbortController", async () => {
  const { sent, calls, done, run } = check({ AbortController: function () { throw new Error("not supported"); } });
  await run();
  sent[0].resolve({ statusCode: 200, body: "{}" });
  await done;
  assert.deepStrictEqual(calls, [{ statusCode: 200, body: "{}" }]);
});

test("a report is never sent natively", async () => {
  const { requests, sent, done, run } = check({ verb: POST });
  await run();
  await done;
  assert.deepStrictEqual([requests.length, sent.length], [1, 0]);
});
