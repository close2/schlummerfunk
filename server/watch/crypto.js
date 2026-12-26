// The same derivations and envelope as in the app, see protocol/PROTOCOL.md.
const text = new TextEncoder();
const subtle = globalThis.crypto.subtle;

export const base64 = bytes => {
  let s = '';
  for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s);
};
export const base64url = bytes => base64(bytes).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
export const fromBase64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0));
export const hex = bytes => [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, '0')).join('');
export const random = size => crypto.getRandomValues(new Uint8Array(size));

const hkdf = info => ({ name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(0), info: text.encode(info) });

/** What this browser needs of a pair key. The AES keys cannot be read out again, not even by this page. */
export async function pairKeys(key) {
  const base = await subtle.importKey('raw', key, 'HKDF', false, ['deriveBits', 'deriveKey']);
  const aes = (info, use) => subtle.deriveKey(hkdf(info), base, { name: 'AES-GCM', length: 256 }, false, [use]);
  return {
    topic: hex(await subtle.deriveBits(hkdf('sf1 server-topic'), base, 256)).slice(0, 32),
    fromBaby: await aes('sf1 baby-to-parent', 'decrypt'),
    toBaby: await aes('sf1 parent-to-baby', 'encrypt'),
  };
}

export async function seal(keys, signal) {
  const iv = random(12);
  const sealed = await subtle.encrypt({ name: 'AES-GCM', iv, additionalData: text.encode(keys.topic) }, keys.toBaby, text.encode(JSON.stringify(signal)));
  const all = new Uint8Array(12 + sealed.byteLength);
  all.set(iv);
  all.set(new Uint8Array(sealed), 12);
  return base64(all);
}

/** Null for anything that was not made with this key. */
export async function open(keys, data) {
  try {
    const all = fromBase64(data);
    const plain = await subtle.decrypt({ name: 'AES-GCM', iv: all.subarray(0, 12), additionalData: text.encode(keys.topic) }, keys.fromBaby, all.subarray(12));
    const signal = JSON.parse(new TextDecoder().decode(plain));
    return signal && typeof signal === 'object' && !Array.isArray(signal) ? signal : null;
  } catch { return null; }
}

/** One side of the key exchange. The phone makes sure by the fingerprint in the code that it talks to this browser. */
export async function exchange() {
  const own = await subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  const pub = base64(await subtle.exportKey('spki', own.publicKey));
  return {
    pub,
    fingerprint: base64url(await subtle.digest('SHA-256', text.encode(pub))),
    async pairKey(peer, secret) {
      const key = await subtle.importKey('spki', fromBase64(peer), { name: 'ECDH', namedCurve: 'P-256' }, false, []);
      const shared = new Uint8Array(await subtle.deriveBits({ name: 'ECDH', public: key }, own.privateKey, 256));
      const both = new Uint8Array(shared.length + secret.length);
      both.set(shared);
      both.set(secret, shared.length);
      const base = await subtle.importKey('raw', both, 'HKDF', false, ['deriveBits']);
      return new Uint8Array(await subtle.deriveBits(hkdf('sf1 pair-key'), base, 256));
    },
  };
}
