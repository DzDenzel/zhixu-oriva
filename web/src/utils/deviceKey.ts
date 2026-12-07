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
