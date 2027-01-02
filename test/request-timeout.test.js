const assert = require("node:assert");
const { test } = require("node:test");
const http = require("node:http");
const { load } = require("./load-codepush");

const GET = 0;
const POST = 2;

// Timers that run only when the test says so.
function fakeTimers() {
  const timers = new Map();
  return {
    timers,
    setTimeout: (run, delay) => { timers.set(delay, run); return delay; },
    clearTimeout: (id) => timers.delete(id)
  };
}

test("a report without an answer ends after 60 seconds, after one try", async () => {
  const { timers, ...globals } = fakeTimers();
  let tries = 0;
  const fetch = (url, { signal }) => new Promise((resolve, reject) => {
    tries++;
    signal && signal.addEventListener("abort", () => reject(new Error("aborted")));
  });
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch });

  let error;
  const request = adapter.request(POST, "http://localhost/", "{}", (err) => { error = err; });
  assert.deepStrictEqual([...timers.keys()], [60000]);
  timers.get(60000)();
  await request;

  assert.strictEqual(error.message, "The server did not answer within 60 seconds.");
  assert.strictEqual(tries, 1);
});

test("a fetch that ignores the signal has the limit too", async () => {
  const { timers, ...globals } = fakeTimers();
  const adapter = load("request-fetch-adapter.js", {}, { ...globals, fetch: () => new Promise(() => {}) });

  let error;
  const request = adapter.request(POST, "http://localhost/", "{}", (err) => { error = err; });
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

// ---- the second try of an update check

// An update check whose tries the test answers itself. run() is the end of the 15 seconds.
function check({ url = "https://updates.test/", modules = {}, ...globals } = {}) {
  const tries = [];
  const timers = [];
  const calls = [];
  const fetch = (url, { signal } = {}) => new Promise((resolve, reject) => {
    tries.push({
      signal,
      answer: (status) => resolve({ status, text: async () => "body" }),
      fail: (error) => reject(error)
    });
  });
  const adapter = load("request-fetch-adapter.js", modules, {
    fetch,
    setTimeout: (run, delay) => timers.push({ run, delay }) - 1,
    clearTimeout: (id) => { if (timers[id]) timers[id].isCleared = true; },
    ...globals
  });
  const done = adapter.request(GET, url, (error, response) => calls.push(error ? error.message : response.statusCode));
  const run = async () => {
    const timer = timers.find((timer) => !timer.isCleared && !timer.isOver);
    timer.isOver = true;
    timer.run();
    await new Promise(setImmediate);
  };
  return { tries, timers, calls, done, run };
}

const waiting = (timers) => timers.filter((timer) => !timer.isCleared && !timer.isOver).length;

test("an update check is tried again after 15 seconds", async () => {
  const { tries, timers, calls, done, run } = check();
  assert.strictEqual(tries.length, 1);
  await run();
  assert.strictEqual(tries.length, 2);
  tries[1].answer(200);
  await done;

  assert.deepStrictEqual(calls, [200]);
  assert.deepStrictEqual(timers.map(({ delay }) => delay), [15000, 15000]);
  assert.strictEqual(waiting(timers), 0);
  assert.strictEqual(tries[0].signal.aborted, true);
});

test("an update check without any answer fails after 30 seconds, also with a fetch that ignores the signal", async () => {
  for (const globals of [{}, { AbortController: function () { throw new Error("not supported"); } }]) {
    const { tries, timers, calls, done, run } = check(globals);
    await run();
    await run();
    await done;
    assert.deepStrictEqual(calls, ["The server did not answer within 30 seconds."]);
    assert.deepStrictEqual([tries.length, waiting(timers)], [2, 0]);
  }
});

test("a slow first try can still answer while the second one runs, and the callback runs once", async () => {
  const { tries, calls, done, run } = check();
  await run();
  assert.strictEqual(tries[0].signal.aborted, false);
  tries[0].answer(200);
  tries[1].answer(503);
  await done;
  await new Promise(setImmediate);
  assert.deepStrictEqual(calls, [200]);
});

test("a try that fails does not end the other one", async () => {
  for (const [failed, other] of [[0, 1], [1, 0]]) {
    const { tries, calls, done, run } = check();
    await run();
    tries[failed].fail(new Error("Network request failed"));
    await new Promise(setImmediate);
    assert.deepStrictEqual(calls, []);
    tries[other].answer(200);
    await done;
    assert.deepStrictEqual(calls, [200]);
  }
});

test("an error of the server or of the network gets no second try", async () => {
  for (const [end, result] of [[(attempt) => attempt.answer(500), 500], [(attempt) => attempt.fail(new Error("Network request failed")), "Network request failed"]]) {
    const { tries, timers, calls, done } = check();
    end(tries[0]);
    await done;
    assert.deepStrictEqual([calls, tries.length, waiting(timers)], [[result], 1, 0]);
  }
});

test("a refusal that can pass waits for the other try", async () => {
  for (const status of [500, 503, 408, 429]) {
    for (const [refused, other] of [[0, 1], [1, 0]]) {
      for (const [end, result] of [
        [({ tries }) => tries[other].answer(200), 200],
        [({ tries }) => tries[other].answer(404), 404],
        [({ tries }) => tries[other].fail(new Error("Network request failed")), status],
        [({ run }) => run(), status]
      ]) {
        const app = check();
        await app.run();
        app.tries[refused].answer(status);
        await new Promise(setImmediate);
        assert.deepStrictEqual(app.calls, []);
        await end(app);
        await app.done;
        assert.deepStrictEqual([app.calls, waiting(app.timers)], [[result], 0]);
      }
    }
  }
});

test("any other answer ends both tries at once", async () => {
  for (const status of [200, 302, 404]) {
    const { calls, tries, done, run } = check();
    await run();
    tries[1].answer(status);
    await done;
    assert.deepStrictEqual([calls, tries[0].signal.aborted], [[status], true]);
  }
});

test("a server that never answers the first connection answers the second one", async () => {
  let connections = 0;
  const server = http.createServer((request, response) => { if (connections > 1) response.end("body"); });
  server.on("connection", () => connections++);
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    const adapter = load("request-fetch-adapter.js", {}, { fetch, setTimeout: (run, delay) => setTimeout(run, delay / 100) });
    const answer = await new Promise((resolve, reject) => {
      adapter.request(GET, `http://127.0.0.1:${server.address().port}/`, (error, response) => error ? reject(error) : resolve(response));
    });
    assert.deepStrictEqual([answer.statusCode, answer.body, connections], [200, "body", 2]);
  } finally {
    server.closeAllConnections();
    server.close();
  }
});

// ---- the permission for the local network, Android 17

function phone({ version = 37, granted = false, os = "android" } = {}) {
  const asked = [];
  return {
    asked,
    modules: {
      "react-native": {
        Platform: { OS: os, Version: version },
        PermissionsAndroid: { check: async (permission) => { asked.push(permission); return granted; } }
      }
    }
  };
}

const HINT = " If it is in the Wi-Fi or Ethernet network of the phone, the app needs the permission ACCESS_LOCAL_NETWORK, which it does not have.";

test("Android 17: a local server without the permission fails after 15 seconds and the error names it", async () => {
  for (const host of ["192.168.1.5", "172.20.0.1", "169.254.1.1", "mac.local:3000", "[fe80::1]:3000", "[fd00::1]", "user:pass@192.168.0.1"]) {
    const { asked, modules } = phone();
    const { tries, calls, done, run } = check({ url: `http://${host}/check`, modules });
    await run();
    await done;
    assert.strictEqual(tries.length, 1, host);
    assert.deepStrictEqual(calls, ["The server did not answer within 15 seconds." + HINT], host);
    assert.deepStrictEqual([...new Set(asked)], ["android.permission.ACCESS_LOCAL_NETWORK"]);
  }
});

test("Android 17: an address that can be in a VPN keeps its second try, and the hint comes after it", async () => {
  for (const host of ["10.0.2.2:3000", "10.20.0.5", "100.64.0.1", "100.101.1.1"]) {
    const { calls, tries, done, run } = check({ url: `http://${host}/check`, modules: phone().modules });
    await run();
    assert.deepStrictEqual([calls, tries.length], [[], 2], host);
    await run();
    await done;
    assert.deepStrictEqual(calls, ["The server did not answer within 30 seconds." + HINT], host);
  }
});

test("an error that comes at once does not name the permission", async () => {
  const { calls, tries, done } = check({ url: "http://192.168.1.5/", modules: phone().modules });
  tries[0].fail(new Error("Network request failed"));
  await done;
  assert.deepStrictEqual(calls, ["Network request failed"]);
});

test("the permission is not named and there is a second try in every other case", async () => {
  const local = "http://10.0.2.2:3000/check";
  for (const [name, url, options] of [
    ["public server", "https://updates.test/check", {}],
    ["public addresses", "https://172.32.0.1/10.0.0.1?x=192.168.0.1", {}],
    ["a name that only looks local", "https://10.example.com/", {}],
    ["this phone", "http://localhost:3000/", {}],
    ["permission allowed", local, { granted: true }],
    ["Android 16", local, { version: 36 }],
    ["iOS", local, { os: "ios", version: "37.0" }]
  ]) {
    const { calls, tries, done, run } = check({ url, modules: phone(options).modules });
    await run();
    await run();
    await done;
    assert.deepStrictEqual([calls, tries.length], [["The server did not answer within 30 seconds."], 2], name);
  }
});

test("a permission that cannot be read does not change the error", async () => {
  const { calls, done, run } = check({ url: "http://192.168.1.5/", modules: { "react-native": { Platform: { OS: "android", Version: 37 } } } });
  await run();
  await run();
  await done;
  assert.deepStrictEqual(calls, ["The server did not answer within 30 seconds."]);
});
