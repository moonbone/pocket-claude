const crypto = require('crypto');

// Checks a Google sign-in credential (an ID token) against Google's published
// keys. From ~/git/kids-cash/aws/auth.mjs, plus the nonce.

const JWKS_URL = 'https://www.googleapis.com/oauth2/v3/certs';
let cache = { keys: [], at: 0 };

async function googleKey(kid) {
  if (Date.now() - cache.at > 3600 * 1000) {
    const res = await fetch(JWKS_URL, { signal: AbortSignal.timeout(10000) });
    if (!res.ok) throw new Error("could not fetch Google's keys");
    cache = { keys: (await res.json()).keys, at: Date.now() };
  }
  return cache.keys.find((k) => k.kid === kid);
}

// → { email }, or throws.
async function verifyGoogleCredential(credential, { clientId, nonce }) {
  const [h, p, s] = credential.split('.');
  if (!h || !p || !s) throw new Error('malformed credential');
  const header = JSON.parse(Buffer.from(h, 'base64url'));
  const claims = JSON.parse(Buffer.from(p, 'base64url'));
  if (header.alg !== 'RS256') throw new Error('unexpected algorithm');
  const jwk = await googleKey(header.kid);
  if (!jwk) throw new Error('unknown signing key');
  const key = crypto.createPublicKey({ key: jwk, format: 'jwk' });
  if (!crypto.verify('RSA-SHA256', Buffer.from(`${h}.${p}`), key, Buffer.from(s, 'base64url'))) throw new Error('invalid signature');
  if (claims.aud !== clientId) throw new Error('wrong audience');
  if (!['accounts.google.com', 'https://accounts.google.com'].includes(claims.iss)) throw new Error('wrong issuer');
  if (!(claims.exp * 1000 > Date.now())) throw new Error('credential expired');
  if (!nonce || claims.nonce !== nonce) throw new Error('credential was made for another request');
  if (!claims.email || claims.email_verified !== true) throw new Error('no verified email');
  return { email: claims.email };
}

module.exports = { verifyGoogleCredential };
