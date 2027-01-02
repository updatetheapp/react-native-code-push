// The server of SecondTryTests.h. It answers only the first request of the first connection, as if that connection
// died afterwards. Each later connection works.
//
// Writes its port, and then a line for each request: the connection, the path and the headers.
//
//   node second-try-server.js <key file> <certificate file>
const http2 = require("http2");
const fs = require("fs");

const [key, cert] = process.argv.slice(2).map((file) => fs.readFileSync(file));
const server = http2.createSecureServer({ key, cert });
let connections = 0;
let open = 0;

server.on("session", (session) => {
  session.number = ++connections;
  open++;
  session.on("close", () => console.log(JSON.stringify({ open: --open })));
  session.on("error", () => {});
});
server.on("stream", (stream, headers) => {
  const { session } = stream;
  session.requests = (session.requests || 0) + 1;
  stream.on("error", () => {});
  console.log(JSON.stringify({ connection: session.number, path: headers[":path"], headers }));
  if (session.number === 1 && session.requests > 1 || headers[":path"] === "/silent") return;

  stream.respond({ ":status": headers[":path"] === "/busy" ? 503 : 200 });
  stream.end(headers[":path"] === "/binary" ? Buffer.from([0xff, 0xfe]) : "answer \u1ea1");
});
server.listen(0, "127.0.0.1", () => console.log(server.address().port));
// The test ends it by closing its input, also when the test crashes.
process.stdin.on("end", () => process.exit()).resume();
