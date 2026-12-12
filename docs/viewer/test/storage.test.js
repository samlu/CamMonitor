import test from "node:test";
import assert from "node:assert/strict";
import { createIndexedDbStore, createMemoryStore } from "../src/storage.js";

function installMockIndexedDb({ oldVersion = 0, initialStores = {}, failPutOnIdentity = false } = {}) {
  const stores = new Map();
  for (const [name, entries] of Object.entries(initialStores)) {
    stores.set(name, new Map(entries));
  }
  const putPayloads = [];

  const mockDb = {
    objectStoreNames: {
      contains: (name) => stores.has(name)
    },
    createObjectStore: (name) => {
      if (!stores.has(name)) stores.set(name, new Map());
    },
    transaction: (storeName) => ({
      objectStore: (name = storeName) => {
        const map = stores.get(name) || new Map();
        return {
          clear: () => {
            map.clear();
          },
          get: (key) => {
            const req = {};
            queueMicrotask(() => {
              req.result = map.get(key);
              req.onsuccess?.();
            });
            return req;
          },
          getAll: () => {
            const req = {};
            queueMicrotask(() => {
              req.result = Array.from(map.values());
              req.onsuccess?.();
            });
            return req;
          },
          put: (val) => {
            putPayloads.push({ store: name, val });
            if (failPutOnIdentity && name === "identity") {
              const err = new Error("CryptoKey cannot be cloned");
              err.name = "DataCloneError";
              throw err;
            }
            const req = {};
            queueMicrotask(() => {
              const key = val.id ?? val.deviceId ?? val.key;
              map.set(key, val);
              req.result = key;
              req.onsuccess?.();
            });
            return req;
          },
          delete: (key) => {
            const req = {};
            queueMicrotask(() => {
              map.delete(key);
              req.onsuccess?.();
            });
            return req;
          }
        };
      }
    })
  };

  const prev = globalThis.indexedDB;
  globalThis.indexedDB = {
    open: (_name, version) => {
      const req = { result: mockDb, transaction: mockDb.transaction("identity") };
      queueMicrotask(() => {
        if (oldVersion < version) {
          req.onupgradeneeded?.({ oldVersion, newVersion: version });
        }
        req.onsuccess?.();
      });
      return req;
    }
  };

  return {
    stores,
    putPayloads,
    restore: () => {
      if (prev === undefined) delete globalThis.indexedDB;
      else globalThis.indexedDB = prev;
    }
  };
}

test("createIndexedDbStore fails closed to ephemeral memory on DataCloneError and never writes privateKeyPkcs8", async () => {
  const mock = installMockIndexedDb({ oldVersion: 0, failPutOnIdentity: true });
  try {
    const store = createIndexedDbStore();
    assert.equal(store.isEphemeral(), false);
    const id = await store.getOrCreateIdentity("Safari");
    assert.equal(store.isEphemeral(), true);
    assert.ok(id.ecdsaPrivateKey);
    assert.equal("privateKeyPkcs8" in id, false);
    // Verify NO put payload ever contained privateKeyPkcs8
    for (const p of mock.putPayloads) {
      assert.equal("privateKeyPkcs8" in p.val, false);
    }
  } finally {
    mock.restore();
  }
});

test("createIndexedDbStore v1 -> v2 upgrade wipes legacy identity and paired_cameras while keeping settings", async () => {
  const mock = installMockIndexedDb({
    oldVersion: 1,
    initialStores: {
      identity: [["self", { id: "self", deviceId: "legacy-v1-uuid", privateKeyPkcs8: "BAD" }]],
      paired_cameras: [["cam-v1", { deviceId: "cam-v1", name: "Old Cam", publicKeyBase64: "pk" }]],
      settings: [["locale", { key: "locale", value: "zh-Hant" }]]
    }
  });
  try {
    const store = createIndexedDbStore();
    const id = await store.getOrCreateIdentity("Chrome");
    assert.notEqual(id.deviceId, "legacy-v1-uuid");
    assert.equal("privateKeyPkcs8" in id, false);
    assert.deepEqual(await store.listCameras(), []);
    assert.equal(await store.getSetting("locale"), "zh-Hant");
  } finally {
    mock.restore();
  }
});

test("createMemoryStore persists broker field and respects ephemeral flag", async () => {
  const mem = createMemoryStore({ ephemeral: true });
  assert.equal(mem.isEphemeral(), true);
  await mem.saveCamera({ deviceId: "c1", name: "Cam", publicKeyBase64: "pk", broker: "broker.emqx.io" });
  const c = await mem.getCamera("c1");
  assert.equal(c.broker, "broker.emqx.io");
  await mem.deleteCamera("c1");
  assert.equal(await mem.getCamera("c1"), null);
});
