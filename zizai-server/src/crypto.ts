/** Hashes, tokens and the signed install nonce. WebCrypto only, so it runs in Workers and in Node. */

const encoder = new TextEncoder();

export async function sha256Hex(input: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', encoder.encode(input));
  return hex(new Uint8Array(digest));
}

export async function hmacHex(secret: string, message: string): Promise<string> {
  const key = await crypto.subtle.importKey('raw', encoder.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  const signature = await crypto.subtle.sign('HMAC', key, encoder.encode(message));
  return hex(new Uint8Array(signature));
}

/** A bearer token: 32 random bytes. Only its SHA-256 is ever stored. */
export function newToken(): string {
  return `zz_${base64url(crypto.getRandomValues(new Uint8Array(32)))}`;
}

/**
 * A nonce for Play Integrity: base64url of `issuedAt (8 bytes) || random (16) || HMAC (16)`, 40 bytes
 * in all. Play Integrity wants URL-safe base64 with no wrap or padding, 16 to 500 bytes decoded, so
 * the parts are packed as bytes, never joined with a separator.
 *
 * The HMAC covers the device hash the app asked for it with, so an integrity token Google issued for
 * one device's nonce can't install any other device: replaying it within the window only lands on
 * the same account again. Stateless: the signature proves the server issued it, the timestamp bounds
 * its life.
 */
export async function issueNonce(secret: string, now: number, deviceHash: string): Promise<string> {
  const head = new Uint8Array(24);
  new DataView(head.buffer).setBigUint64(0, BigInt(now));
  head.set(crypto.getRandomValues(new Uint8Array(16)), 8);
  const out = new Uint8Array(40);
  out.set(head, 0);
  out.set(await nonceMac(secret, head, deviceHash), 24);
  return base64url(out);
}

export type NonceCheck = { ok: true } | { ok: false; reason: 'malformed' | 'signature' | 'expired' };

export async function verifyNonce(secret: string, nonce: string, deviceHash: string, now: number, ttlMs: number): Promise<NonceCheck> {
  const bytes = /^[A-Za-z0-9_-]{54}$/.test(nonce) ? unbase64url(nonce) : null;
  if (!bytes || bytes.length !== 40) return { ok: false, reason: 'malformed' };
  const head = bytes.subarray(0, 24);
  const expected = hex(await nonceMac(secret, head, deviceHash));
  if (!timingSafeEqual(expected, hex(bytes.subarray(24)))) return { ok: false, reason: 'signature' };
  const issuedAt = Number(new DataView(head.buffer, head.byteOffset, 8).getBigUint64(0));
  if (issuedAt > now + 60_000 || now - issuedAt > ttlMs) return { ok: false, reason: 'expired' };
  return { ok: true };
}

async function nonceMac(secret: string, head: Uint8Array, deviceHash: string): Promise<Uint8Array> {
  const key = await crypto.subtle.importKey('raw', encoder.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  const message = new Uint8Array([...encoder.encode('nonce:'), ...head, ...encoder.encode(`:${deviceHash}`)]);
  return new Uint8Array(await crypto.subtle.sign('HMAC', key, message)).subarray(0, 16);
}

export function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

export function base64url(bytes: Uint8Array): string {
  let binary = '';
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function unbase64url(text: string): Uint8Array {
  const binary = atob(text.replace(/-/g, '+').replace(/_/g, '/'));
  return Uint8Array.from(binary, (c) => c.charCodeAt(0));
}

function hex(bytes: Uint8Array): string {
  return [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('');
}
