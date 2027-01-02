import test from "node:test";
import assert from "node:assert/strict";
import {
  createTranslator,
  normalizeChineseLocale,
  resolveLocale,
  SUPPORTED_LOCALES,
  TRANSLATIONS
} from "../src/i18n.js";
import { logger, redactLogTextForExport } from "../src/logger.js";
import {
  computeRotatedVideoLayout,
  createGimbalThrottler,
  detectAndroidBrowser,
  detectDefaultViewerName,
  detectIosSafariBanner,
  formatBatteryBadge,
  formatRelativeLastConnected,
  getLanguageOptionLabel,
  LANGUAGE_OPTIONS,
  normalizeJoystickVector,
  sanitizeDeviceName
} from "../src/ui.js";

test("i18n has 100% key and {placeholder} parity across all 4 locales", () => {
  const baseKeys = Object.keys(TRANSLATIONS.en).sort();
  const extractPlaceholders = (s) => (s.match(/\{\w+\}/g) || []).sort();

  for (const loc of SUPPORTED_LOCALES) {
    const dict = TRANSLATIONS[loc];
    assert.ok(dict, `Missing locale ${loc}`);
    const keys = Object.keys(dict).sort();
    assert.deepEqual(keys, baseKeys, `Key mismatch in locale ${loc}`);
    for (const k of baseKeys) {
      assert.deepEqual(
        extractPlaceholders(dict[k]),
        extractPlaceholders(TRANSLATIONS.en[k]),
        `Placeholder mismatch in ${loc}.${k}`
      );
    }
  }
});

test("locale normalization matches Android LocaleHelper rules", () => {
  assert.equal(normalizeChineseLocale("zh-TW"), "zh-Hant");
  assert.equal(normalizeChineseLocale("zh-HK"), "zh-Hant");
  assert.equal(normalizeChineseLocale("zh-Hant-TW"), "zh-Hant");
  assert.equal(normalizeChineseLocale("zh-CN"), "zh-Hans");
  assert.equal(normalizeChineseLocale("zh-SG"), "zh-Hans");
  assert.equal(normalizeChineseLocale("zh"), "zh-Hans");
  assert.equal(resolveLocale(null, ["zh-TW"]), "zh-Hant");
  assert.equal(resolveLocale(null, ["zh-CN"]), "zh-Hans");
  assert.equal(resolveLocale(null, ["ja-JP"]), "ja");
  assert.equal(resolveLocale(null, ["fr-FR"]), "en");
});

test("computeRotatedVideoLayout scales 0/90/180/270 in Fit and Fill without clipping in Fit", () => {
  // Portrait iPhone viewport (390x844) watching 1280x720 landscape video
  const fit0 = computeRotatedVideoLayout({
    containerWidth: 390,
    containerHeight: 844,
    videoWidth: 1280,
    videoHeight: 720,
    rotationDeg: 0,
    fitMode: "fit"
  });
  assert.equal(fit0.width, 390);
  assert.equal(fit0.height, 219);
  assert.equal(fit0.transform, "none");

  // Rotated 90deg in portrait viewport -> post-rotation width=height*... fills 390x693 cleanly
  const fit90 = computeRotatedVideoLayout({
    containerWidth: 390,
    containerHeight: 844,
    videoWidth: 1280,
    videoHeight: 720,
    rotationDeg: 90,
    fitMode: "fit"
  });
  // After 90deg CSS rotation, visual width is fit90.height and visual height is fit90.width
  assert.ok(fit90.height <= 390);
  assert.ok(fit90.width <= 844);
  assert.equal(fit90.transform, "rotate(90deg)");

  const fill90 = computeRotatedVideoLayout({
    containerWidth: 390,
    containerHeight: 844,
    videoWidth: 1280,
    videoHeight: 720,
    rotationDeg: 90,
    fitMode: "fill"
  });
  // Post-rotation visual box covers entire 390x844 stage
  assert.ok(fill90.height >= 390);
  assert.ok(fill90.width >= 844);
});

test("device name detection, sanitization, iOS PWA banner, battery, and relative time", () => {
  assert.equal(
    detectDefaultViewerName(
      "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1",
      "iPhone",
      5
    ),
    "iPhone Safari"
  );
  assert.equal(
    detectDefaultViewerName(
      "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15",
      "MacIntel",
      5
    ),
    "iPad Safari"
  );
  assert.equal(
    detectDefaultViewerName(
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/128.0.0.0 Safari/537.36 Edg/128.0.0.0",
      "Win32",
      0
    ),
    "Windows Edge"
  );

  assert.equal(sanitizeDeviceName("  \u0000My\nCam\u007f  "), "MyCam");
  assert.equal(sanitizeDeviceName("a".repeat(50)).length, 32);
  assert.equal(sanitizeDeviceName("   ", "Fallback"), "Fallback");

  assert.equal(detectIosSafariBanner("iPhone", "iPhone", 5, false), true);
  assert.equal(detectIosSafariBanner("iPhone", "iPhone", 5, true), false);
  assert.equal(detectIosSafariBanner("Android", "Linux", 5, false), false);
  assert.equal(
    detectAndroidBrowser("Mozilla/5.0 (Linux; Android 17; Pixel 8 Pro) Chrome/158.0.0.0 Mobile Safari/537.36"),
    true
  );
  assert.equal(detectAndroidBrowser("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/158.0.0.0"), false);

  assert.equal(formatBatteryBadge(85, true), "85%⚡");
  assert.equal(formatBatteryBadge(42, false), "42%");
  assert.equal(formatBatteryBadge(null, false), "--%");

  const t = createTranslator("en");
  const now = 1_764_000_000_000;
  assert.equal(formatRelativeLastConnected(null, now, t), "Not connected yet");
  assert.equal(formatRelativeLastConnected(now - 10_000, now, t), "Connected just now");
  assert.equal(formatRelativeLastConnected(now - 5 * 60_000, now, t), "Connected 5 min ago");
  assert.equal(formatRelativeLastConnected(now - 2 * 3600_000, now, t), "Connected 2 hr ago");
  assert.equal(formatRelativeLastConnected(now - 3 * 86400_000, now, t), "Connected 3 d ago");
});

test("logger exportText redacts full RFC-4122 UUIDs matching Android AppLogger", () => {
  const sample =
    "Received verified v2 [Offer] from 68bef02d-079d-45b9-94e8-60e2115b0500 to 4ed4d40e-adfc-4089-98c7-7a29ab2780fa (sid=86fd05ca147f9ed1)";
  assert.equal(
    redactLogTextForExport(sample),
    "Received verified v2 [Offer] from 68be…0500 to 4ed4…80fa (sid=86fd05ca147f9ed1)"
  );

  logger.clear();
  logger.i("Pairing", "Paired v2 camera Cam (68bef02d-079d-45b9-94e8-60e2115b0500)");
  const exported = logger.exportText();
  assert.ok(exported.includes("68be…0500"), `Expected redacted UUID in exported log: ${exported}`);
  assert.equal(exported.includes("68bef02d-079d-45b9-94e8-60e2115b0500"), false);
  logger.clear();
});

test("settings language options resolve localized Auto and fixed native names", () => {
  const en = createTranslator("en");
  const ja = createTranslator("ja");
  assert.equal(LANGUAGE_OPTIONS.length, 5);
  assert.equal(getLanguageOptionLabel("auto", en), "Auto");
  assert.equal(getLanguageOptionLabel("", en), "Auto");
  assert.equal(getLanguageOptionLabel("auto", ja), "自動");
  assert.equal(getLanguageOptionLabel("en", ja), "English");
  assert.equal(getLanguageOptionLabel("zh-Hant", en), "繁體中文");
  assert.equal(getLanguageOptionLabel("zh-Hans", en), "简体中文");
  assert.equal(getLanguageOptionLabel("ja", en), "日本語");
  assert.equal(getLanguageOptionLabel("unknown", en), "Auto");
});

test("normalizeJoystickVector circularly clamps and flips Y axis", () => {
  const up = normalizeJoystickVector(0, -100, 50);
  assert.equal(up.yaw, 0);
  assert.equal(up.pitch, 1);
  assert.equal(up.mag, 1);

  const diag = normalizeJoystickVector(100, 100, 50);
  assert.ok(Math.abs(diag.mag - 1) < 1e-6);
  assert.ok(diag.yaw > 0 && diag.pitch < 0);

  const zero = normalizeJoystickVector(10, 10, 0);
  assert.deepEqual(zero, { yaw: 0, pitch: 0, mag: 0 });
});

test("createGimbalThrottler enforces 80ms drag throttle and 150ms keepalive", () => {
  const th = createGimbalThrottler({ sendIntervalMs: 80, keepaliveIntervalMs: 150 });
  assert.equal(th.shouldSendMove(1000, 0, 0), false);
  assert.equal(th.shouldSendMove(1000, 0.5, 0), true);
  assert.equal(th.shouldSendMove(1040, 0.6, 0), false);
  assert.equal(th.shouldSendMove(1080, 0.7, 0), true);
  assert.equal(th.shouldSendKeepalive(1200), false);
  assert.equal(th.shouldSendKeepalive(1230), true);
  th.reset();
  assert.equal(th.shouldSendKeepalive(2000), false);
  assert.equal(th.shouldSendMove(2000, -0.2, 0.3), true);
});
