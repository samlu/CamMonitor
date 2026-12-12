import { APP_CONFIG } from "./config.js";
import { evictPeerKey, generateIdentityKeyPair, randomUuid } from "./crypto.js";
import { logger } from "./logger.js";
import { sanitizeDeviceName } from "./ui.js";

export const MAX_PAIRED_CAMERAS = APP_CONFIG.limits.maxPairedCameras;
export const MAX_CONNECT_DURATION_SAMPLES = 3;
export const MIN_VALID_CONNECT_DURATION_MS = 100;
export const MAX_VALID_CONNECT_DURATION_MS = 30_000;

const DB_NAME = "cammonitor_web_db";
const DB_VERSION = 2; // v2.0.0 clean wipe of legacy v1 pairings & identity
const STORE_IDENTITY = "identity";
const STORE_CAMERAS = "paired_cameras";
const STORE_SETTINGS = "settings";
const IDENTITY_KEY = "self";

export function updateConnectDurationSamples(existing, newDurationMs) {
  const clamped = Math.max(
    MIN_VALID_CONNECT_DURATION_MS,
    Math.min(MAX_VALID_CONNECT_DURATION_MS, Math.round(Number(newDurationMs) || MIN_VALID_CONNECT_DURATION_MS))
  );
  const list = Array.isArray(existing) ? existing.slice() : [];
  list.push(clamped);
  return list.slice(-MAX_CONNECT_DURATION_SAMPLES);
}

export function computeTypicalConnectMs(samples) {
  if (!Array.isArray(samples) || samples.length === 0) return null;
  const sum = samples.reduce((acc, v) => acc + v, 0);
  return Math.round(sum / samples.length);
}

function openIdb() {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === "undefined") {
      reject(new Error("IndexedDB unavailable"));
      return;
    }
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = (event) => {
      const db = req.result;
      const oldVersion = event.oldVersion || 0;
      const tx = req.transaction;

      if (!db.objectStoreNames.contains(STORE_IDENTITY)) {
        db.createObjectStore(STORE_IDENTITY, { keyPath: "id" });
      }
      if (!db.objectStoreNames.contains(STORE_CAMERAS)) {
        db.createObjectStore(STORE_CAMERAS, { keyPath: "deviceId" });
      }
      if (!db.objectStoreNames.contains(STORE_SETTINGS)) {
        db.createObjectStore(STORE_SETTINGS, { keyPath: "key" });
      }

      // Breaking Protocol v2 upgrade: retire legacy v1 identity, any legacy plaintext pkcs8, and v1 pairings.
      if (oldVersion > 0 && oldVersion < 2 && tx) {
        try {
          tx.objectStore(STORE_CAMERAS).clear();
          tx.objectStore(STORE_IDENTITY).clear();
          logger.i("Storage", "Migrated IndexedDB to Protocol v2: cleared legacy v1 identity & paired cameras");
        } catch (_) {}
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error || new Error("Failed to open IndexedDB"));
  });
}

function idbTx(db, storeName, mode, fn) {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(storeName, mode);
    const store = tx.objectStore(storeName);
    let req;
    try {
      req = fn(store);
    } catch (err) {
      reject(err);
      return;
    }
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error || new Error("IndexedDB operation failed"));
  });
}

export function createMemoryStore({ ephemeral = false } = {}) {
  let identity = null;
  const cameras = new Map();
  const settings = new Map();

  return {
    isEphemeral: () => ephemeral,
    async getOrCreateIdentity(defaultName = "Web Viewer") {
      if (identity) return identity;
      const kp = await generateIdentityKeyPair({ keepPkcs8: false });
      identity = {
        id: IDENTITY_KEY,
        deviceId: randomUuid(),
        deviceName: sanitizeDeviceName(defaultName, "Web Viewer"),
        ecdsaPrivateKey: kp.ecdsaPrivateKey,
        ecdhPrivateKey: kp.ecdhPrivateKey,
        publicKeySpkiBase64: kp.publicKeySpkiBase64,
        createdAt: Date.now()
      };
      return identity;
    },
    async setDeviceName(name) {
      const id = await this.getOrCreateIdentity();
      identity = { ...id, deviceName: sanitizeDeviceName(name, id.deviceName) };
      return identity;
    },
    async listCameras() {
      return Array.from(cameras.values()).sort(
        (a, b) => (b.lastConnectedAt || 0) - (a.lastConnectedAt || 0) || (b.pairedTimestamp || 0) - (a.pairedTimestamp || 0)
      );
    },
    async getCamera(deviceId) {
      return cameras.get(deviceId) || null;
    },
    async saveCamera(cam) {
      const exists = cameras.has(cam.deviceId);
      if (!exists && cameras.size >= MAX_PAIRED_CAMERAS) {
        return false;
      }
      const prev = cameras.get(cam.deviceId);
      cameras.set(cam.deviceId, {
        deviceId: cam.deviceId,
        name: sanitizeDeviceName(cam.name, "Camera"),
        publicKeyBase64: cam.publicKeyBase64,
        broker: cam.broker ?? prev?.broker ?? null,
        pairedTimestamp: cam.pairedTimestamp ?? prev?.pairedTimestamp ?? Date.now(),
        lastConnectedAt: cam.lastConnectedAt ?? prev?.lastConnectedAt ?? null,
        connectDurationsMs: cam.connectDurationsMs ?? prev?.connectDurationsMs ?? [],
        audioEnabled: cam.audioEnabled ?? prev?.audioEnabled ?? false,
        nightModeSetting: cam.nightModeSetting ?? prev?.nightModeSetting ?? "AUTO"
      });
      return true;
    },
    async updateCamera(deviceId, patch) {
      const prev = cameras.get(deviceId);
      if (!prev) return null;
      const next = { ...prev, ...patch, deviceId };
      cameras.set(deviceId, next);
      return next;
    },
    async deleteCamera(deviceId) {
      const prev = cameras.get(deviceId);
      cameras.delete(deviceId);
      if (prev?.publicKeyBase64) {
        evictPeerKey(prev.publicKeyBase64, identity?.ecdhPrivateKey || null);
      }
    },
    async recordConnectDuration(deviceId, durationMs, connectedAt = Date.now()) {
      const prev = cameras.get(deviceId);
      if (!prev) return null;
      const next = {
        ...prev,
        lastConnectedAt: connectedAt,
        connectDurationsMs: updateConnectDurationSamples(prev.connectDurationsMs, durationMs)
      };
      cameras.set(deviceId, next);
      return next;
    },
    async getSetting(key, fallback = null) {
      return settings.has(key) ? settings.get(key) : fallback;
    },
    async setSetting(key, value) {
      settings.set(key, value);
    },
    async requestPersistentStorage() {
      return false;
    }
  };
}

export function createIndexedDbStore() {
  let dbPromise = null;
  let cachedIdentity = null;
  let camerasCache = null; // In-memory O(1) paired camera cache (MQTT DoS defense)
  let camerasCachePromise = null;
  let memoryFallback = null;

  function failClosedToMemory(reason) {
    if (!memoryFallback) {
      logger.e("Storage", `Fail-closed to memory-only storage (${reason}); private keys will never be written in plaintext`);
      memoryFallback = createMemoryStore({ ephemeral: true });
    }
    return memoryFallback;
  }

  async function db() {
    if (memoryFallback) return null;
    if (!dbPromise) {
      dbPromise = openIdb().catch((err) => {
        failClosedToMemory(err?.message || "IndexedDB open error");
        return null;
      });
    }
    return dbPromise;
  }

  async function ensureCamerasCacheLoaded() {
    if (camerasCache) return camerasCache;
    if (!camerasCachePromise) {
      camerasCachePromise = (async () => {
        const database = await db();
        if (!database) return null;
        const all = await idbTx(database, STORE_CAMERAS, "readonly", (s) => s.getAll());
        const map = new Map();
        for (const cam of all || []) {
          if (cam && cam.deviceId) {
            map.set(cam.deviceId, cam);
          }
        }
        camerasCache = map;
        return camerasCache;
      })().finally(() => {
        camerasCachePromise = null;
      });
    }
    return camerasCachePromise;
  }

  return {
    isEphemeral: () => Boolean(memoryFallback),

    async getOrCreateIdentity(defaultName = "Web Viewer") {
      if (memoryFallback) return memoryFallback.getOrCreateIdentity(defaultName);
      if (cachedIdentity) return cachedIdentity;

      const database = await db();
      if (!database) return memoryFallback.getOrCreateIdentity(defaultName);

      const existing = await idbTx(database, STORE_IDENTITY, "readonly", (s) => s.get(IDENTITY_KEY));
      if (existing && existing.ecdsaPrivateKey && existing.ecdhPrivateKey && !existing.privateKeyPkcs8) {
        cachedIdentity = existing;
        return existing;
      }

      const kp = await generateIdentityKeyPair({ keepPkcs8: false });
      const record = {
        id: IDENTITY_KEY,
        deviceId: randomUuid(),
        deviceName: sanitizeDeviceName(defaultName, "Web Viewer"),
        ecdsaPrivateKey: kp.ecdsaPrivateKey,
        ecdhPrivateKey: kp.ecdhPrivateKey,
        publicKeySpkiBase64: kp.publicKeySpkiBase64,
        createdAt: Date.now()
      };

      try {
        await idbTx(database, STORE_IDENTITY, "readwrite", (s) => s.put(record));
        cachedIdentity = record;
        return record;
      } catch (err) {
        // Fail closed: NEVER persist raw PKCS#8 private key material to IndexedDB.
        const mem = failClosedToMemory(err?.name || err?.message || "CryptoKey structured clone failed");
        cachedIdentity = await mem.getOrCreateIdentity(defaultName);
        return cachedIdentity;
      }
    },

    async setDeviceName(name) {
      if (memoryFallback) return memoryFallback.setDeviceName(name);
      const current = await this.getOrCreateIdentity();
      if (memoryFallback) return memoryFallback.setDeviceName(name);
      const updated = { ...current, deviceName: sanitizeDeviceName(name, current.deviceName) };
      const database = await db();
      if (!database) return memoryFallback.setDeviceName(name);
      await idbTx(database, STORE_IDENTITY, "readwrite", (s) => s.put(updated));
      cachedIdentity = updated;
      return updated;
    },

    async listCameras() {
      if (memoryFallback) return memoryFallback.listCameras();
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.listCameras();
      return Array.from(cache.values()).sort(
        (a, b) => (b.lastConnectedAt || 0) - (a.lastConnectedAt || 0) || (b.pairedTimestamp || 0) - (a.pairedTimestamp || 0)
      );
    },

    async getCamera(deviceId) {
      if (memoryFallback) return memoryFallback.getCamera(deviceId);
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.getCamera(deviceId);
      return cache.get(deviceId) || null;
    },

    async saveCamera(cam) {
      if (memoryFallback) return memoryFallback.saveCamera(cam);
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.saveCamera(cam);
      const prev = cache.get(cam.deviceId) || null;
      if (!prev && cache.size >= MAX_PAIRED_CAMERAS) {
        return false;
      }
      const next = {
        deviceId: cam.deviceId,
        name: sanitizeDeviceName(cam.name, "Camera"),
        publicKeyBase64: cam.publicKeyBase64,
        broker: cam.broker ?? prev?.broker ?? null,
        pairedTimestamp: cam.pairedTimestamp ?? prev?.pairedTimestamp ?? Date.now(),
        lastConnectedAt: cam.lastConnectedAt ?? prev?.lastConnectedAt ?? null,
        connectDurationsMs: cam.connectDurationsMs ?? prev?.connectDurationsMs ?? [],
        audioEnabled: cam.audioEnabled ?? prev?.audioEnabled ?? false,
        nightModeSetting: cam.nightModeSetting ?? prev?.nightModeSetting ?? "AUTO"
      };
      const database = await db();
      if (!database) return memoryFallback.saveCamera(cam);
      await idbTx(database, STORE_CAMERAS, "readwrite", (s) => s.put(next));
      cache.set(cam.deviceId, next);
      return true;
    },

    async updateCamera(deviceId, patch) {
      if (memoryFallback) return memoryFallback.updateCamera(deviceId, patch);
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.updateCamera(deviceId, patch);
      const prev = cache.get(deviceId);
      if (!prev) return null;
      const next = { ...prev, ...patch, deviceId };
      const database = await db();
      if (!database) return memoryFallback.updateCamera(deviceId, patch);
      await idbTx(database, STORE_CAMERAS, "readwrite", (s) => s.put(next));
      cache.set(deviceId, next);
      return next;
    },

    async deleteCamera(deviceId) {
      if (memoryFallback) return memoryFallback.deleteCamera(deviceId);
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.deleteCamera(deviceId);
      const prev = cache.get(deviceId);
      const database = await db();
      if (!database) return memoryFallback.deleteCamera(deviceId);
      await idbTx(database, STORE_CAMERAS, "readwrite", (s) => s.delete(deviceId));
      cache.delete(deviceId);
      if (prev?.publicKeyBase64) {
        evictPeerKey(prev.publicKeyBase64, cachedIdentity?.ecdhPrivateKey || null);
      }
    },

    async recordConnectDuration(deviceId, durationMs, connectedAt = Date.now()) {
      if (memoryFallback) return memoryFallback.recordConnectDuration(deviceId, durationMs, connectedAt);
      const cache = await ensureCamerasCacheLoaded();
      if (!cache) return memoryFallback.recordConnectDuration(deviceId, durationMs, connectedAt);
      const prev = cache.get(deviceId);
      if (!prev) return null;
      const next = {
        ...prev,
        lastConnectedAt: connectedAt,
        connectDurationsMs: updateConnectDurationSamples(prev.connectDurationsMs, durationMs)
      };
      const database = await db();
      if (!database) return memoryFallback.recordConnectDuration(deviceId, durationMs, connectedAt);
      await idbTx(database, STORE_CAMERAS, "readwrite", (s) => s.put(next));
      cache.set(deviceId, next);
      return next;
    },

    async getSetting(key, fallback = null) {
      if (memoryFallback) return memoryFallback.getSetting(key, fallback);
      const database = await db();
      if (!database) return memoryFallback.getSetting(key, fallback);
      const row = await idbTx(database, STORE_SETTINGS, "readonly", (s) => s.get(key));
      return row ? row.value : fallback;
    },

    async setSetting(key, value) {
      if (memoryFallback) return memoryFallback.setSetting(key, value);
      const database = await db();
      if (!database) return memoryFallback.setSetting(key, value);
      await idbTx(database, STORE_SETTINGS, "readwrite", (s) => s.put({ key, value }));
    },

    async requestPersistentStorage() {
      if (memoryFallback) return false;
      try {
        if (globalThis.navigator?.storage?.persist) {
          return await globalThis.navigator.storage.persist();
        }
      } catch (_) {}
      return false;
    }
  };
}
