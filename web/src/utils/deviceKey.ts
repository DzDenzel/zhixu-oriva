export interface LoginChallenge {
  challengeId: string;
  challengeNonce: string;
  expiresInSec: number;
}

export interface DeviceProof {
  devicePublicKey: string;
  challengeId: string;
  deviceSignature: string;
}

const databaseName = 'oriva_device_keystore_v1';
const storeName = 'keys';

function openKeystore(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open(databaseName, 1);
    open.onupgradeneeded = () => open.result.createObjectStore(storeName);
    open.onsuccess = () => resolve(open.result);
    open.onerror = () => reject(open.error);
  });
}

function readKey(db: IDBDatabase, deviceUid: string): Promise<CryptoKeyPair | undefined> {
  return new Promise((resolve, reject) => {
    const request = db.transaction(storeName).objectStore(storeName).get(deviceUid);
    request.onsuccess = () => resolve(request.result as CryptoKeyPair | undefined);
    request.onerror = () => reject(request.error);
  });
}

async function getDeviceKey(deviceUid: string): Promise<CryptoKeyPair> {
  const db = await openKeystore();
  try {
    const current = await readKey(db, deviceUid);
    if (current) return current;
    const generated = await crypto.subtle.generateKey(
      { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign', 'verify'],
    );
    try {
      await new Promise<void>((resolve, reject) => {
        const tx = db.transaction(storeName, 'readwrite');
        tx.objectStore(storeName).add(generated, deviceUid);
        tx.oncomplete = () => resolve();
        tx.onabort = () => reject(tx.error);
      });
      return generated;
    } catch (error) {
      const concurrent = await readKey(db, deviceUid);
      if (concurrent) return concurrent;
      throw error;
    }
  } finally {
    db.close();
  }
}

function base64(bytes: ArrayBuffer): string {
  return btoa(String.fromCharCode(...new Uint8Array(bytes)));
}

/**
 * 将现有设备密钥对（非导出 ECDSA P-256 CryptoKeyPair）通过 IndexedDB 结构化克隆复制至认领后的新 deviceUid，
 * 同时完整保留原 fromDeviceUid 条目，确保同浏览器其他账号或游客会话绝不丢失原有密钥。
 */
export async function migrateDeviceKey(
  fromDeviceUid: string,
  toDeviceUid: string,
): Promise<'migrated' | 'no-source-key' | 'failed'> {
  if (!fromDeviceUid || !toDeviceUid || fromDeviceUid === toDeviceUid) return 'migrated';
  if (!globalThis.crypto?.subtle || !globalThis.indexedDB) return 'no-source-key';
  let db: IDBDatabase | undefined;
  try {
    const keystore = await openKeystore();
    db = keystore;
    // Check and copy in the same write transaction so another tab cannot overwrite the destination.
    return await new Promise<'migrated' | 'no-source-key'>((resolve, reject) => {
      const tx = keystore.transaction(storeName, 'readwrite');
      const store = tx.objectStore(storeName);
      let status: 'migrated' | 'no-source-key' = 'migrated';
      tx.oncomplete = () => resolve(status);
      tx.onabort = () => reject(tx.error);
      tx.onerror = () => reject(tx.error);

      const destination = store.get(toDeviceUid);
      destination.onsuccess = () => {
        if (destination.result) return;
        try {
          const source = store.get(fromDeviceUid);
          source.onsuccess = () => {
            if (!source.result) {
              status = 'no-source-key';
              return;
            }
            try {
              store.put(source.result, toDeviceUid);
            } catch (error) {
              reject(error);
            }
          };
        } catch (error) {
          reject(error);
        }
      };
    });
  } catch {
    return 'failed';
  } finally {
    db?.close();
  }
}

export async function createDeviceProof(
  deviceUid: string,
  fields: readonly string[],
  getChallenge: () => Promise<LoginChallenge>,
): Promise<DeviceProof | undefined> {
  let key: CryptoKeyPair;
  let devicePublicKey: string;
  try {
    if (!globalThis.crypto?.subtle || !globalThis.indexedDB) return;
    key = await getDeviceKey(deviceUid);
    if (key.privateKey.extractable) return;
    devicePublicKey = base64(await crypto.subtle.exportKey('spki', key.publicKey));
  } catch {
    return;
  }
  const { challengeId, challengeNonce } = await getChallenge();
  try {
    const message = new TextEncoder().encode([...fields, deviceUid, challengeId, challengeNonce].join('\n'));
    const signature = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key.privateKey, message);
    return {
      devicePublicKey,
      challengeId,
      deviceSignature: base64(signature).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''),
    };
  } catch {
    return;
  }
}
