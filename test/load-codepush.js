// Loads the JavaScript of the library in Node, without React Native and without a build step.
// The files use a few import lines and JSX that Node does not know. They become require calls here.
const fs = require("fs");
const path = require("path");
const vm = require("vm");

const root = path.join(__dirname, "..");

function toCommonJs(source) {
  return source
    .replace(/^import \{(.+)\} from (.+);$/gm, (line, names, from) => `const {${names.replace(/ as /g, ": ")}} = require(${from});`)
    .replace(/^import (\w+) from (.+);$/gm, "const $1 = require($2);")
    .replace("<RootComponent {...props} />", "null");
}

// fakes: the modules by name, globals: for example fetch.
function load(file, fakes = {}, globals = {}) {
  const cache = {};
  const modules = { "react-native": { Platform: { OS: "android" } }, ...fakes };
  const context = vm.createContext({ console: { log() {} }, setTimeout, clearTimeout, AbortController, ...globals });

  const loadFile = (fullPath) => {
    if (!cache[fullPath]) {
      const module = cache[fullPath] = { exports: {} };
      const requireFrom = (name) => {
        if (name in modules) return modules[name];
        const target = path.resolve(path.dirname(fullPath), name);
        return name.endsWith(".json") ? require(target) : loadFile(target + ".js");
      };
      const code = toCommonJs(fs.readFileSync(fullPath, "utf8"));
      vm.runInContext(`(function (module, exports, require) {${code}\n})`, context, { filename: fullPath })(module, module.exports, requireFrom);
    }
    return cache[fullPath].exports;
  };

  return loadFile(path.join(root, file));
}

// The library with a native module and a server that the test gives. Without AcquisitionManager the real one runs,
// and the test gives a fetch in globals. resume gets what the library runs when the app comes back.
function loadCodePush(native, AcquisitionManager, { os = "android", resume = [], ...globals } = {}) {
  return load("CodePush.js", {
    "react-native": {
      NativeModules: { CodePush: native },
      AppState: { addEventListener: (event, run) => { resume.push(run); return { remove() {} }; } },
      Platform: { OS: os }
    },
    ...(AcquisitionManager && { "./code-push-sdk/acquisition-sdk": { AcquisitionManager } }),
    "hoist-non-react-statics": (component) => component,
    "./AlertAdapter": {}
  }, globals);
}

module.exports = { load, loadCodePush };
