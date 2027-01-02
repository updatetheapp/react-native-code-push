const { Platform } = require("react-native");
const packageJson = require("./package.json");

// The version of Microsoft's code-push package that the files in code-push-sdk come from. The server gets it.
const SDK_VERSION = "4.2.3";

// On Android fetch has no limit of its own. A dead connection would keep sync() busy until the process ends.
// One limit for each try. Only the update check has a second one, because the server can count a report twice.
const REPORT_LIMITS_MILLIS = [60 * 1000];
const CHECK_LIMITS_MILLIS = [15 * 1000, 15 * 1000];

const LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK";
const LOCAL_NETWORK_HINT = " If it is in the Wi-Fi or Ethernet network of the phone, the app needs the permission " +
  "ACCESS_LOCAL_NETWORK, which it does not have.";

// The errors of requests that got no answer from the server.
const noAnswerErrors = new WeakSet();

let lastSecondTry = 0;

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
      "X-CodePush-SDK-Version": SDK_VERSION
    };

    if (requestBody && typeof requestBody === "object") {
      requestBody = JSON.stringify(requestBody);
    }

    const send = async (abortController, number) => {
      if (number > 1 && isFetchOfReactNative()) {
        const answer = await sendSecondTry(url, headers, abortController);
        if (answer) return answer;
      }

      if (Platform.OS === "ios" && getHttpMethodName(verb) === "GET" && isFetchOfReactNative()) {
        return await getText(url, headers, abortController);
      }

      const response = await fetch(url, {
        method: getHttpMethodName(verb),
        headers: headers,
        body: requestBody,
        signal: abortController ? abortController.signal : undefined
      });

      return { statusCode: response.status, body: needsBody(verb) ? await response.text() : "" };
    };

    try {
      callback(null, await getAnswer(send, url, getHttpMethodName(verb) === "GET" ? CHECK_LIMITS_MILLIS : REPORT_LIMITS_MILLIS));
    } catch (err) {
      callback(err);
    }
  },

  // True for an error of a request that the server did not answer, for example without a network.
  isNoAnswer(error) {
    return noAnswerErrors.has(error);
  }
};

async function getAnswer(send, url, limits) {
  try {
    return await sendInTime(send, url, limits);
  } catch (error) {
    // An app can have its own fetch, which can fail with anything. A WeakSet takes only objects.
    if (Object(error) === error) noAnswerErrors.add(error);
    throw error;
  }
}

// Starts the next try when the time of the last one is over. The earlier one stays open until there is an answer or
// no time left: the server can be slow and not dead.
function sendInTime(send, url, limits) {
  return new Promise((resolve, reject) => {
    const running = new Set();
    let refusal;
    let timeout;
    let isOver = false;

    const end = (settle, result) => {
      if (isOver) return;
      isOver = true;
      clearTimeout(timeout);
      settle(result);
      running.forEach(({ abortController }) => abortController && abortController.abort());
    };

    const startTry = (number) => {
      const attempt = { abortController: createAbortController() };
      running.add(attempt);
      send(attempt.abortController, number).then((answer) => {
        running.delete(attempt);
        if (running.size > 0 && canPass(answer.statusCode)) {
          refusal = answer;
        } else {
          end(resolve, answer);
        }
      }, (error) => {
        running.delete(attempt);
        if (running.size === 0) refusal ? end(resolve, refusal) : end(reject, error);
      });

      // Not only the signal, because an app can have its own fetch that ignores it.
      timeout = setTimeout(async () => {
        const isForbidden = await isLocalNetworkForbidden(url);
        if (isOver) return;
        if (number < limits.length && !(isForbidden && !canBeInVpn(url))) {
          startTry(number + 1);
        } else if (refusal) {
          end(resolve, refusal);
        } else {
          const seconds = limits.slice(0, number).reduce((sum, limit) => sum + limit, 0) / 1000;
          end(reject, new Error(`The server did not answer within ${seconds} seconds.${isForbidden ? LOCAL_NETWORK_HINT : ""}`));
        }
      }, limits[number - 1]);
    };

    startTry(1);
  });
}

// A server that is too busy for one try can still answer the other one.
function canPass(statusCode) {
  return statusCode >= 500 || statusCode === 408 || statusCode === 429;
}

// Android 17 lets a connection into the local network run into a timeout when the app targets API level 37 and the
// user did not allow it. An app with a lower target has the permission without asking.
async function isLocalNetworkForbidden(url) {
  if (Platform.OS !== "android" || !(Platform.Version >= 37) || !isLocalAddress(url)) return false;

  try {
    return !(await require("react-native").PermissionsAndroid.check(LOCAL_NETWORK_PERMISSION));
  } catch (e) {
    return false;
  }
}

// Only what the address itself says. A name that leads to a local address is not seen.
function isLocalAddress(url) {
  const host = getHost(url);
  const [first, second] = getIpv4(host);
  return canBeInVpn(url) ||
    first === 192 && second === 168 ||
    first === 172 && second >= 16 && second <= 31 ||
    first === 169 && second === 254 ||
    /\.local$/i.test(host) ||
    /^\[(fe[89ab]|f[cd])/i.test(host);
}

// A VPN does not need the permission, and the address does not say if there is one. Most use these two ranges.
function canBeInVpn(url) {
  const [first, second] = getIpv4(getHost(url));
  return first === 10 || first === 100 && second >= 64 && second <= 127;
}

function getHost(url) {
  const [, host = ""] = /^https?:\/\/(?:[^/?#@]*@)?(\[[^\]]*\]|[^/:?#]*)/i.exec(url) || [];
  return host;
}

function getIpv4(host) {
  return /^\d+\.\d+\.\d+\.\d+$/.test(host) ? host.split(".").map(Number) : [];
}

// React Native takes its fetch from whatwg-fetch, which marks it. An app can have its own fetch, for example with
// its own certificates, and then the update check must go through that one.
function isFetchOfReactNative() {
  return fetch.polyfill === true && typeof XMLHttpRequest === "function";
}

// fetch would use a dead HTTP/2 connection again, and on Android wait for a dead address of the server again. The
// native part sends the same request with the settings of the app, on a new connection. Null when it sent nothing:
// an older native part has no method for it, and a newer one can fail to get these settings from React Native.
async function sendSecondTry(url, headers, abortController) {
  const { NativeModules } = require("react-native");
  const native = NativeModules && NativeModules.CodePush;
  if (!native || !native.sendSecondTry) return null;

  const id = ++lastSecondTry;
  let isOver = false;
  abortController && abortController.signal.addEventListener("abort", () => isOver || native.cancelSecondTry(id));
  try {
    // React Native sends the names of fetch in lower case.
    const answer = await native.sendSecondTry(id, url, Object.keys(headers).map((name) => [name.toLowerCase(), headers[name]]));
    return answer && { statusCode: answer.statusCode, body: answer.body.replace(/^\uFEFF/, "") };
  } finally {
    isOver = true;
  }
}

// Does what the fetch of React Native does, but without its blob: text() of a blob calls the native module that
// needsBody is about. Not as text, because React Native then uses the charset that the server names.
function getText(url, headers, abortController) {
  return new Promise((resolve, reject) => {
    const request = new XMLHttpRequest();
    request.onload = () => resolve({ statusCode: request.status, body: decodeUtf8(request.response) });
    request.onerror = () => reject(new TypeError("Network request failed"));
    request.ontimeout = () => reject(new TypeError("Network request timed out"));
    request.onabort = () => reject(new Error("Aborted"));
    request.open("GET", url, true);
    request.responseType = "arraybuffer";
    Object.keys(headers).forEach((name) => request.setRequestHeader(name, headers[name]));
    abortController && abortController.signal.addEventListener("abort", () => request.abort());
    request.send();
  });
}

// Not every JavaScript engine of React Native has a TextDecoder.
function decodeUtf8(buffer) {
  const bytes = Array.from(new Uint8Array(buffer), (byte) => "%" + byte.toString(16).padStart(2, "0"));
  try {
    // The native text() of fetch drops a byte order mark too. JSON.parse fails with it.
    return decodeURIComponent(bytes.join("")).replace(/^\uFEFF/, "");
  } catch (e) {
    return ""; // Not UTF-8. fetch has no text then either.
  }
}

// Only the update check (GET) uses the answer, a report (POST) needs the status.
// On iOS text() calls a native module of React Native, and this call crashes the app when it runs
// while the app restarts for an update. The download report is often answered at that moment.
function needsBody(verb) {
  return Platform.OS !== "ios" || getHttpMethodName(verb) === "GET";
}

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