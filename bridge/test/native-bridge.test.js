/*
 * Contract tests for the shim (bridge/native-bridge.js).
 *
 * The shim is the one piece of the bridge that ships identically to both
 * shells and runs inside customer apps, so its promise plumbing is checked
 * here rather than on a device: the shells are mocked, only the shim is real.
 *
 * Run: node --test bridge/test/native-bridge.test.js
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const path = require("node:path");

const SHIM = fs.readFileSync(
  path.join(__dirname, "..", "native-bridge.js"),
  "utf8");

/**
 * Installs the shim over a fake window.
 * `transport` is "android" (the @JavascriptInterface fallback),
 * "android-channel" (the WebViewCompat.addWebMessageListener object), "ios"
 * or "browser" (no native side at all).
 */
function install(transport) {
  const calls = [];
  const events = [];
  const window = { dispatchEvent: (e) => events.push(e.type) };

  if (transport === "android") {
    window.__a2u5Android = {
      platformInfo: () => {
        calls.push({ method: "platformInfo" });
        return JSON.stringify({
          platform: "android",
          model: "Google Pixel 8",
          osVersion: "14",
          appVersion: "0.1.0",
        });
      },
      showToast: (text) => calls.push({ method: "showToast", text }),
      scanBarcode: (id) => calls.push({ method: "scanBarcode", id }),
      getPushToken: (id) => calls.push({ method: "getPushToken", id }),
      biometricConfirm: (id, reason) =>
        calls.push({ method: "biometricConfirm", id, reason }),
    };
  } else if (transport === "android-channel") {
    window.__a2u5AndroidChannel = {
      onmessage: null,
      postMessage: (data) => {
        assert.strictEqual(typeof data, "string",
          "the WebMessageListener object carries strings only");
        calls.push(JSON.parse(data));
      },
    };
  } else if (transport === "ios") {
    window.webkit = {
      messageHandlers: {
        a2u5Bridge: { postMessage: (msg) => calls.push(msg) },
      },
    };
  }

  const previousWindow = global.window;
  global.window = window;
  try {
    // eslint-disable-next-line no-eval
    (0, eval)(SHIM);
  } finally {
    global.window = previousWindow;
  }
  return { window, bridge: window.abap2ui5Native, calls, events };
}

test("plain browser gets no bridge object at all", () => {
  const { bridge } = install("browser");
  assert.strictEqual(bridge, undefined,
    "apps feature-detect on window.abap2ui5Native — it must stay undefined");
});

test("plain browser announces nothing", () => {
  const { events } = install("browser");
  assert.deepStrictEqual(events, []);
});

test("a second injection does not replace the live bridge", () => {
  const { window, events } = install("android");
  const first = window.abap2ui5Native;
  const previousWindow = global.window;
  global.window = window;
  try {
    (0, eval)(SHIM); // Android injects on every onPageFinished
  } finally {
    global.window = previousWindow;
  }
  assert.strictEqual(window.abap2ui5Native, first,
    "re-injection would orphan promises pending on the previous instance");
  assert.deepStrictEqual(events, ["abap2ui5native:ready"],
    "the ready event belongs to the first injection only");
});

for (const transport of ["android", "android-channel", "ios"]) {
  test(`${transport}: advertises contract v1`, () => {
    const { bridge } = install(transport);
    assert.strictEqual(bridge.available, true);
    assert.strictEqual(bridge.version, 1);
    assert.strictEqual(bridge.platform, transport === "ios" ? "ios" : "android");
    for (const method of ["getDeviceInfo", "showToast", "scanBarcode",
      "getPushToken", "biometricConfirm"]) {
      assert.strictEqual(typeof bridge[method], "function", `${method} missing`);
    }
  });

  // z2ui5_cci.cc.NativeBridgeScan renders an invisible placeholder when it
  // finds no bridge and listens for this event to render again.
  test(`${transport}: announces the bridge once it is defined`, () => {
    const { events } = install(transport);
    assert.deepStrictEqual(events, ["abap2ui5native:ready"]);
  });

  test(`${transport}: a resolved call settles with the native value`, async () => {
    const { window, bridge, calls } = install(transport);
    const promise = bridge.scanBarcode();
    window.__a2u5BridgeResolve(calls[0].id, "4006381333931", null);
    assert.strictEqual(await promise, "4006381333931");
  });

  test(`${transport}: an error settles the call as a rejection`, async () => {
    const { window, bridge, calls } = install(transport);
    const promise = bridge.scanBarcode();
    window.__a2u5BridgeResolve(calls[0].id, null, "cancelled");
    await assert.rejects(promise, /cancelled/);
  });

  test(`${transport}: concurrent calls settle independently`, async () => {
    const { window, bridge, calls } = install(transport);
    const scan = bridge.scanBarcode();
    const token = bridge.getPushToken();
    assert.notStrictEqual(calls[0].id, calls[1].id, "ids must be unique");
    // Settle out of order — the shim must not rely on call sequence.
    window.__a2u5BridgeResolve(calls[1].id, "fcm-token", null);
    window.__a2u5BridgeResolve(calls[0].id, "scanned", null);
    assert.strictEqual(await token, "fcm-token");
    assert.strictEqual(await scan, "scanned");
  });

  test(`${transport}: a second scan while one is open rejects with busy, the first still settles`, async () => {
    const { window, bridge, calls } = install(transport);
    const first = bridge.scanBarcode();
    const second = bridge.scanBarcode();
    // both shells answer a scan while their scanner is open with "busy"
    window.__a2u5BridgeResolve(calls[1].id, null, "busy");
    await assert.rejects(second, /busy/);
    window.__a2u5BridgeResolve(calls[0].id, "4006381333931", null);
    assert.strictEqual(await first, "4006381333931");
  });

  test(`${transport}: settling an unknown id is ignored`, () => {
    const { window } = install(transport);
    assert.doesNotThrow(() => window.__a2u5BridgeResolve("999", "x", null));
  });

  test(`${transport}: a call settles only once`, async () => {
    const { window, bridge, calls } = install(transport);
    const promise = bridge.scanBarcode();
    window.__a2u5BridgeResolve(calls[0].id, "first", null);
    window.__a2u5BridgeResolve(calls[0].id, null, "late error");
    assert.strictEqual(await promise, "first");
  });

  test(`${transport}: biometricConfirm passes the reason through`, async () => {
    const { window, bridge, calls } = install(transport);
    const promise = bridge.biometricConfirm("Approve the posting");
    assert.strictEqual(calls[0].reason, "Approve the posting");
    window.__a2u5BridgeResolve(calls[0].id, true, null);
    assert.strictEqual(await promise, true);
  });

  test(`${transport}: a missing text or reason travels as an empty string`, async () => {
    const { window, bridge, calls } = install(transport);
    const confirm = bridge.biometricConfirm();
    assert.strictEqual(calls[0].reason, "");
    window.__a2u5BridgeResolve(calls[0].id, true, null);
    await confirm;
    const toast = bridge.showToast(null);
    const sent = calls.find((c) => c.method === "showToast");
    assert.strictEqual(sent.text, "");
    if (transport !== "android") window.__a2u5BridgeResolve(sent.id, null, null);
    await toast;
  });
}

test("android: getDeviceInfo resolves from the synchronous interface", async () => {
  const { bridge } = install("android");
  assert.deepStrictEqual(await bridge.getDeviceInfo(), {
    platform: "android",
    model: "Google Pixel 8",
    osVersion: "14",
    appVersion: "0.1.0",
  });
});

test("android: showToast resolves without a native callback", async () => {
  const { bridge, calls } = install("android");
  await bridge.showToast("saved");
  assert.deepStrictEqual(calls[0], { method: "showToast", text: "saved" });
});

test("ios: getDeviceInfo and showToast go through the message handler", async () => {
  const { window, bridge, calls } = install("ios");
  const info = bridge.getDeviceInfo();
  assert.strictEqual(calls[0].method, "getDeviceInfo");
  window.__a2u5BridgeResolve(calls[0].id, { platform: "ios" }, null);
  assert.deepStrictEqual(await info, { platform: "ios" });

  const toast = bridge.showToast("saved");
  assert.strictEqual(calls[1].method, "showToast");
  assert.strictEqual(calls[1].text, "saved");
  window.__a2u5BridgeResolve(calls[1].id, null, null);
  await toast;
});

test("a throwing transport rejects instead of hanging the promise", async () => {
  // The WebView can be torn down while a call is in flight; the shim must
  // not leave the app waiting on a promise nothing will ever settle.
  const { window, bridge } = install("android");
  window.__a2u5Android.scanBarcode = () => {
    throw new Error("interface gone");
  };
  await assert.rejects(bridge.scanBarcode(), /interface gone/);
});

test("android: a throwing synchronous call rejects instead of throwing", async () => {
  // getDeviceInfo and showToast answer without a native callback; an
  // interface that throws, or device info that is no JSON, must still reach
  // the app as a rejection - "every method returns a promise".
  const { window, bridge } = install("android");
  window.__a2u5Android.showToast = () => {
    throw new Error("interface gone");
  };
  window.__a2u5Android.platformInfo = () => "not json";
  let toast;
  assert.doesNotThrow(() => { toast = bridge.showToast("saved"); });
  await assert.rejects(toast, /interface gone/);
  let info;
  assert.doesNotThrow(() => { info = bridge.getDeviceInfo(); });
  await assert.rejects(info, SyntaxError);
});

// The channel of androidx.webkit's WebMessageListener: the shell answers
// through the reply proxy of the calling frame with a JSON string.
function answer(window, payload) {
  window.__a2u5AndroidChannel.onmessage({ data: JSON.stringify(payload) });
}

test("android-channel: answers through the channel settle the call", async () => {
  const { window, bridge, calls } = install("android-channel");
  const scan = bridge.scanBarcode();
  const confirm = bridge.biometricConfirm("Approve the posting");
  assert.deepStrictEqual(calls[1],
    { id: calls[1].id, method: "biometricConfirm", reason: "Approve the posting" });
  answer(window, { id: calls[1].id, result: false, error: null });
  answer(window, { id: calls[0].id, result: null, error: "cancelled" });
  assert.strictEqual(await confirm, false);
  await assert.rejects(scan, /cancelled/);
});

test("android-channel: getDeviceInfo and showToast go through the channel", async () => {
  const { window, bridge, calls } = install("android-channel");
  const info = bridge.getDeviceInfo();
  assert.strictEqual(calls[0].method, "getDeviceInfo");
  answer(window, { id: calls[0].id, result: { platform: "android" }, error: null });
  assert.deepStrictEqual(await info, { platform: "android" });

  const toast = bridge.showToast(42);
  assert.deepStrictEqual(calls[1], { id: calls[1].id, method: "showToast", text: "42" });
  answer(window, { id: calls[1].id, result: null, error: null });
  await toast;
});

test("android-channel: a refused call rejects with forbidden", async () => {
  // The shell refuses a frame that is not the main frame, or a page whose
  // origin is no longer the endpoint's.
  const { window, bridge, calls } = install("android-channel");
  const token = bridge.getPushToken();
  answer(window, { id: calls[0].id, result: null, error: "forbidden" });
  await assert.rejects(token, /forbidden/);
});

test("android-channel: messages that are no answer are ignored", async () => {
  const { window, bridge, calls } = install("android-channel");
  const scan = bridge.scanBarcode();
  const onmessage = window.__a2u5AndroidChannel.onmessage;
  assert.doesNotThrow(() => onmessage({ data: "not json" }));
  assert.doesNotThrow(() => onmessage({ data: "null" }));
  assert.doesNotThrow(() => onmessage({ data: JSON.stringify({ id: 1, result: "x" }) }));
  answer(window, { id: calls[0].id, result: "scanned", error: null });
  assert.strictEqual(await scan, "scanned");
});

test("android-channel: a throwing channel rejects instead of throwing", async () => {
  const { window, bridge } = install("android-channel");
  window.__a2u5AndroidChannel.postMessage = () => {
    throw new Error("channel gone");
  };
  let info;
  assert.doesNotThrow(() => { info = bridge.getDeviceInfo(); });
  await assert.rejects(info, /channel gone/);
});

test("android: the channel wins over the fallback interface", () => {
  // The shell installs one transport; should a page still see both, the
  // origin-bound channel is the one to use.
  const calls = [];
  const window = {
    dispatchEvent: () => {},
    __a2u5Android: { scanBarcode: () => calls.push("interface") },
    __a2u5AndroidChannel: { postMessage: () => calls.push("channel") },
  };
  const previousWindow = global.window;
  global.window = window;
  try {
    (0, eval)(SHIM);
  } finally {
    global.window = previousWindow;
  }
  window.abap2ui5Native.scanBarcode();
  assert.deepStrictEqual(calls, ["channel"]);
  assert.strictEqual(window.abap2ui5Native.platform, "android");
});
