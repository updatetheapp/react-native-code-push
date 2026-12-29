const packageJson = require("./package.json");

// On Android fetch has no limit of its own. A dead connection would keep sync() busy until the process ends.
const REQUEST_TIMEOUT_MILLIS = 60 * 1000;

module.exports = {
  async request(verb, url, requestBody, callback) {
    if (typeof requestBody === "function") {
      callback = requestBody;
      requestBody = null;
    }

    const headers = {
      "Accept": "application/json",
      "Content-Type": "application/json",
      "X-CodePush-Plugin-Name": packageJson.name,
      "X-CodePush-Plugin-Version": packageJson.version,
      "X-CodePush-SDK-Version": packageJson.dependencies["code-push"]
    };

    if (requestBody && typeof requestBody === "object") {
      requestBody = JSON.stringify(requestBody);
    }

    const abortController = createAbortController();
    const send = async () => {
      const response = await fetch(url, {
        method: getHttpMethodName(verb),
        headers: headers,
        body: requestBody,
        signal: abortController ? abortController.signal : undefined
      });

      return { statusCode: response.status, body: await response.text() };
    };

    let timeout;
    // Not only the signal, because an app can have its own fetch that ignores it.
    const timeLimit = new Promise((resolve, reject) => {
      timeout = setTimeout(() => {
        reject(new Error(`The server did not answer within ${REQUEST_TIMEOUT_MILLIS / 1000} seconds.`));
        abortController && abortController.abort();
      }, REQUEST_TIMEOUT_MILLIS);
    });

    try {
      callback(null, await Promise.race([send(), timeLimit]));
    } catch (err) {
      callback(err);
    } finally {
      clearTimeout(timeout);
    }
  }
};

// Null when it does not work in this app. The time limit does not need it.
function createAbortController() {
  try {
    return new AbortController();
  } catch (e) {
    return null;
  }
}

function getHttpMethodName(verb) {
  // Note: This should stay in sync with the enum definition in
  // https://github.com/microsoft/code-push/blob/master/sdk/script/acquisition-sdk.ts#L6
  return [
    "GET",
    "HEAD",
    "POST",
    "PUT",
    "DELETE",
    "TRACE",
    "OPTIONS",
    "CONNECT",
    "PATCH"
  ][verb];
}