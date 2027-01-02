import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import {
  buildExpectedConnectSrc,
  deepMerge,
  loadMergedConfig,
  renderWebConfigJs,
  updateIndexHtmlCsp,
  validateConfig,
  WEB_CONFIG_JS_PATH,
  WEB_INDEX_HTML_PATH,
  REPO_ROOT
} from "../../../scripts/sync-web-config.mjs";
import { APP_CONFIG } from "../src/config.js";
import { ALLOWED_BROKER_HOSTS, DEFAULT_BROKER_URL } from "../src/signaling.js";
import { MAX_PAIRED_CAMERAS } from "../src/storage.js";
import { ICE_SERVERS } from "../src/webrtc.js";

test("docs/viewer/src/config.js, index.html CSP/SRI/Referrer, and sw.js are synced and hardened", () => {
  const cfg = loadMergedConfig({ includeLocal: true });
  const actualJs = fs.readFileSync(WEB_CONFIG_JS_PATH, "utf8");
  const expectedJs = renderWebConfigJs(cfg);
  assert.equal(
    actualJs,
    expectedJs,
    "docs/viewer/src/config.js drifted from cammonitor.config.json — run `node scripts/sync-web-config.mjs`"
  );

  const actualHtml = fs.readFileSync(WEB_INDEX_HTML_PATH, "utf8");
  const expectedHtml = updateIndexHtmlCsp(actualHtml, cfg);
  assert.equal(
    actualHtml,
    expectedHtml,
    `docs/viewer/index.html CSP connect-src drifted (expected '${buildExpectedConnectSrc(cfg)}')`
  );

  // Hardened CSP invariants
  assert.equal(actualHtml.includes("'unsafe-inline'"), false, "CSP must NOT allow 'unsafe-inline'");
  assert.equal(actualHtml.includes("'unsafe-eval'"), false, "CSP must NOT allow 'unsafe-eval'");
  assert.ok(
    actualHtml.includes("script-src 'self' 'wasm-unsafe-eval'"),
    "CSP must allow 'wasm-unsafe-eval' for client-side MediaPipe WASM without allowing JS eval"
  );
  assert.ok(
    actualHtml.includes("connect-src 'self' "),
    "CSP connect-src must include 'self' so same-origin MediaPipe WASM and model fetches succeed"
  );
  assert.ok(actualHtml.includes("base-uri 'self'"), "CSP must include base-uri 'self'");
  assert.ok(actualHtml.includes("form-action 'self'"), "CSP must include form-action 'self'");
  assert.ok(actualHtml.includes("object-src 'none'"), "CSP must include object-src 'none'");
  assert.ok(actualHtml.includes('<meta name="referrer" content="no-referrer">'), "viewer index.html must set no-referrer");

  const rootDocsHtml = fs.readFileSync(path.join(REPO_ROOT, "docs", "index.html"), "utf8");
  assert.ok(rootDocsHtml.includes('<meta name="referrer" content="no-referrer">'), "docs/index.html must set no-referrer");

  // SRI hash verification against actual vendored files
  const mqttBytes = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "vendor", "mqtt.min.js"));
  const mqttSri = "sha384-" + crypto.createHash("sha384").update(mqttBytes).digest("base64");
  assert.ok(
    actualHtml.includes(`src="./vendor/mqtt.min.js?v=5.16.1" integrity="${mqttSri}"`),
    "mqtt.min.js SRI hash mismatch in index.html"
  );

  const jsqrBytes = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "vendor", "jsQR.js"));
  const jsqrSri = "sha384-" + crypto.createHash("sha384").update(jsqrBytes).digest("base64");
  assert.ok(
    actualHtml.includes(`src="./vendor/jsQR.js?v=1.4.0" integrity="${jsqrSri}"`),
    "jsQR.js SRI hash mismatch in index.html"
  );

  // Verify vendored MediaPipe asset SHA-256 hashes (binary + JS) match vendor/VERSIONS.txt
  const versionsTxt = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "vendor", "VERSIONS.txt"), "utf8");
  for (const rel of [
    "efficientdet_lite0_int8.tflite",
    "vision_bundle.mjs",
    "wasm/vision_wasm_internal.js",
    "wasm/vision_wasm_internal.wasm",
    "wasm/vision_wasm_nosimd_internal.js",
    "wasm/vision_wasm_nosimd_internal.wasm"
  ]) {
    const bytes = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "vendor", "mediapipe", rel));
    const sha256 = crypto.createHash("sha256").update(bytes).digest("hex").toUpperCase();
    assert.ok(
      versionsTxt.includes(sha256),
      `MediaPipe vendored asset ${rel} SHA-256 (${sha256}) missing/mismatched in vendor/VERSIONS.txt`
    );
  }

  // Service worker precaches config.js, tracker.js, and exact versioned vendor paths — NOT lazy MediaPipe WASM/model
  const swJs = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "sw.js"), "utf8");
  assert.ok(swJs.includes('"./src/config.js"'), "docs/viewer/sw.js must precache ./src/config.js");
  assert.ok(swJs.includes('"./src/tracker.js"'), "docs/viewer/sw.js must precache ./src/tracker.js");
  assert.ok(swJs.includes('"./vendor/mqtt.min.js?v=5.16.1"'), "sw.js must precache versioned mqtt.min.js");
  assert.ok(swJs.includes('"./vendor/jsQR.js?v=1.4.0"'), "sw.js must precache versioned jsQR.js");
  const appShellMatch = swJs.match(/const APP_SHELL_URLS = \[([\s\S]*?)\];/);
  assert.ok(appShellMatch, "sw.js must declare APP_SHELL_URLS");
  assert.equal(
    appShellMatch[1].includes("mediapipe"),
    false,
    "sw.js APP_SHELL_URLS must NOT precache lazy-loaded MediaPipe WASM/model assets"
  );
  assert.ok(swJs.includes("cammonitor-mediapipe-0.10.35"), "sw.js must cache lazy MediaPipe assets separately");
  assert.ok(swJs.includes('cache: "no-cache"'), "sw.js must revalidate app shell/code past HTTP max-age cache");
  const appJs = fs.readFileSync(path.join(REPO_ROOT, "docs", "viewer", "src", "app.js"), "utf8");
  assert.ok(appJs.includes('updateViaCache: "none"'), "app.js must register sw.js with updateViaCache: none");
  assert.ok(appJs.includes('"controllerchange"'), "app.js must handle SW controllerchange reloads");
  assert.ok(appJs.includes('video.addEventListener("resize", syncVideoLayout)'), "app.js must resync overlay layout on video resize");

  // Defense-in-depth DOM XSS guard: zero innerHTML/outerHTML assignments in docs/viewer/src/*.js
  const srcDir = path.join(REPO_ROOT, "docs", "viewer", "src");
  for (const file of fs.readdirSync(srcDir).filter((f) => f.endsWith(".js"))) {
    const content = fs.readFileSync(path.join(srcDir, file), "utf8");
    assert.equal(
      /\.(innerHTML|outerHTML)\s*=/.test(content),
      false,
      `${file} must not assign innerHTML/outerHTML (use DOM createElement + textContent)`
    );
  }
});

test("runtime Web Viewer modules consume APP_CONFIG values consistently", () => {
  const primary = APP_CONFIG.signaling.brokers.find((b) => b.primary);
  assert.ok(primary, "Primary broker must be defined");
  assert.equal(DEFAULT_BROKER_URL, `wss://${primary.host}:${primary.wssPort}${primary.wssPath}`);
  for (const broker of APP_CONFIG.signaling.brokers) {
    assert.ok(ALLOWED_BROKER_HOSTS.has(broker.host));
  }
  assert.equal(MAX_PAIRED_CAMERAS, APP_CONFIG.limits.maxPairedCameras);
  assert.deepEqual(ICE_SERVERS, APP_CONFIG.webrtc.iceServers);
});

test("deepMerge merges nested objects and replaces arrays/primitives", () => {
  const merged = deepMerge(
    {
      project: { githubOwner: "samlu", githubRepo: "CamMonitor" },
      webrtc: { iceServers: [{ urls: "stun:a" }], video: { width: 1280, height: 720 } }
    },
    {
      project: { githubOwner: "custom" },
      webrtc: { iceServers: [{ urls: "turn:b", username: "u", credential: "p" }] }
    }
  );
  assert.equal(merged.project.githubOwner, "custom");
  assert.equal(merged.project.githubRepo, "CamMonitor");
  assert.deepEqual(merged.webrtc.iceServers, [{ urls: "turn:b", username: "u", credential: "p" }]);
  assert.equal(merged.webrtc.video.width, 1280);
});

test("validateConfig rejects invalid broker, bitrate, lux, capacity, and URL settings", () => {
  const valid = loadMergedConfig({ includeLocal: false });
  const clone = () => structuredClone(valid);

  const noPrimary = clone();
  noPrimary.signaling.brokers.forEach((b) => { b.primary = false; });
  assert.throws(() => validateConfig(noPrimary), /primary: true/);

  const twoPrimary = clone();
  twoPrimary.signaling.brokers.forEach((b) => { b.primary = true; });
  assert.throws(() => validateConfig(twoPrimary), /primary: true/);

  const httpUrl = clone();
  httpUrl.project.webViewerBaseUrl = "http://example.com/viewer/";
  assert.throws(() => validateConfig(httpUrl), /https:\/\//);

  const badBitrate = clone();
  badBitrate.webrtc.video.minBitrateBps = 5_000_000;
  badBitrate.webrtc.video.maxBitrateBps = 1_000_000;
  assert.throws(() => validateConfig(badBitrate), /minBitrateBps/);

  const badCap = clone();
  badCap.limits.maxConcurrentViewers = 9;
  assert.throws(() => validateConfig(badCap), /maxConcurrentViewers/);

  const badLux = clone();
  badLux.camera.nightMode.luxExit = badLux.camera.nightMode.luxEnter;
  assert.throws(() => validateConfig(badLux), /luxExit/);
});
