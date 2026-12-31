const assert = require("node:assert");
const { test } = require("node:test");
const { load } = require("./load-codepush");

const GET = 0;
const POST = 2;

// Sends one request and counts how often its body is read.
async function send(os, verb, status = 200) {
  let reads = 0;
  const fetch = async () => ({ status, text: async () => { reads++; return "body"; } });
  const adapter = load("request-fetch-adapter.js", { "react-native": { Platform: { OS: os } } }, { fetch });

  let answer;
  await adapter.request(verb, "http://localhost/", "{}", (error, response) => { answer = { error, ...response }; });
  return { reads, ...answer };
}

test("iOS: the body of a report is not read", async () => {
  assert.deepStrictEqual(await send("ios", POST), { reads: 0, error: null, statusCode: 200, body: "" });
});

test("iOS: a report that the server refuses keeps its status", async () => {
  assert.deepStrictEqual(await send("ios", POST, 503), { reads: 0, error: null, statusCode: 503, body: "" });
});

test("iOS: the body of the update check is read", async () => {
  assert.deepStrictEqual(await send("ios", GET), { reads: 1, error: null, statusCode: 200, body: "body" });
});

test("Android: the body of a report is read as before", async () => {
  assert.deepStrictEqual(await send("android", POST), { reads: 1, error: null, statusCode: 200, body: "body" });
});
