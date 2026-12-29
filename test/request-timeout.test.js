const assert = require("node:assert");
const { test } = require("node:test");
const { load } = require("./load-codepush");

// Timers that run only when the test says so.
function fakeTimers() {
  const timers = new Map();
  return {
    timers,
    setTimeout: (run, delay) => { timers.set(delay, run); return delay; },
    clearTimeout: (id) => timers.delete(id)
  };
}

test("a request without an answer ends after 60 seconds", async () => {
  const { timers, ...globals } = fakeTimers();
  const fetch = (url, { signal }) => new Promise((resolve, reject) => {
    signal && signal.addEventListener("abort", () => reject(new Error("aborted")));
  });
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch });

  let error;
  const request = adapter.request(0, "http://localhost/", (err) => { error = err; });
  assert.deepStrictEqual([...timers.keys()], [60000]);
  timers.get(60000)();
  await request;

  assert.strictEqual(error.message, "The server did not answer within 60 seconds.");
});

test("a fetch that ignores the signal has the limit too", async () => {
  const { timers, ...globals } = fakeTimers();
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch: () => new Promise(() => {}) });

  let error;
  const request = adapter.request(0, "http://localhost/", (err) => { error = err; });
  timers.get(60000)();
  await request;

  assert.strictEqual(error.message, "The server did not answer within 60 seconds.");
});

test("an app without a working AbortController still gets its answer", async () => {
  const { timers, ...globals } = fakeTimers();
  const fetch = async () => ({ status: 200, text: async () => "body" });
  const AbortController = function () { throw new Error("not supported"); };
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch, AbortController });

  let response;
  await adapter.request(0, "http://localhost/", (err, result) => { response = result; });

  assert.deepStrictEqual({ ...response }, { statusCode: 200, body: "body" });
  assert.strictEqual(timers.size, 0);
});

test("an answered request leaves no timer behind", async () => {
  const { timers, ...globals } = fakeTimers();
  const fetch = async () => ({ status: 200, text: async () => "body" });
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch });

  let response;
  await adapter.request(0, "http://localhost/", (err, result) => { response = result; });

  assert.deepStrictEqual({ ...response }, { statusCode: 200, body: "body" });
  assert.strictEqual(timers.size, 0);
});
