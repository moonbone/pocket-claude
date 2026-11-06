const crypto = require('crypto');
const fs = require('fs');
const os = require('os');

// Two ways in, both checked for every /pc/api route:
// - the long-lived POCKET_TOKEN (the original flow, still accepted), and
// - a JWT that lasts a day. It's signed with JWT_SECRET, which never leaves
//   this machine, and it can only be minted from the home LAN with
//   POCKET_TOKEN. So a leaked POCKET_TOKEN alone isn't enough to mint one:
//   whoever has it must also be on the network.
//
// "On the LAN" means the TCP peer itself is in one of this machine's IPv4
// subnets (or loopback), and the request carries no proxy headers. The
// default gateway is left out: the router shows up as the peer for hairpin
// NAT, and some routers also SNAT port-forwarded traffic from outside, so its
// address says nothing about where a request came from. CloudFront requests
// come from AWS addresses and carry Via/X-Forwarded-For, so they never count.

const TTL_SECONDS = 24 * 3600;
const AUDIENCE = 'pocket-claude';
const PROXY_HEADERS = ['x-forwarded-for', 'forwarded', 'via', 'x-amz-cf-id', 'cloudfront-viewer-address'];

const b64url = (buf) => Buffer.from(buf).toString('base64url');
const sha256 = (s) => crypto.createHash('sha256').update(s).digest();

function ipv4ToInt(ip) {
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.some((p) => !Number.isInteger(p) || p < 0 || p > 255)) return null;
  return ((parts[0] << 24) | (parts[1] << 16) | (parts[2] << 8) | parts[3]) >>> 0;
}

// The IPv4 default gateways, from the kernel's routing table.
function gateways() {
  try {
    return fs.readFileSync('/proc/net/route', 'utf8').split('\n').slice(1)
      .map((line) => line.trim().split(/\s+/))
      .filter((cols) => cols[1] === '00000000' && cols[2] && cols[2] !== '00000000')
      .map((cols) => {
        const hex = cols[2];
        return [6, 4, 2, 0].map((i) => parseInt(hex.slice(i, i + 2), 16)).join('.');
      });
  } catch {
    return [];
  }
}

function isLanPeer(address) {
  if (!address) return false;
  const ip = address.startsWith('::ffff:') ? address.slice(7) : address;
  if (ip === '::1') return true;
  const n = ipv4ToInt(ip);
  if (n === null) return false;
  if (ip.startsWith('127.')) return true;
  if (gateways().includes(ip)) return false;
  for (const addrs of Object.values(os.networkInterfaces())) {
    for (const a of addrs || []) {
      if (a.family !== 'IPv4' || a.internal) continue;
      const mask = ipv4ToInt(a.netmask);
      if (mask && (n & mask) === (ipv4ToInt(a.address) & mask)) return true;
    }
  }
  return false;
}

function fromLan(req) {
  return isLanPeer(req.socket.remoteAddress) && !PROXY_HEADERS.some((h) => req.get(h));
}

function createAuth({ token, jwtSecret }) {
  const tokenHash = sha256(token);
  const key = Buffer.from(jwtSecret);

  // Hashing both sides gives equal-length buffers for timingSafeEqual.
  const isToken = (given) => crypto.timingSafeEqual(sha256(given), tokenHash);
  const sign = (data) => crypto.createHmac('sha256', key).update(data).digest();

  function mint(now = Math.floor(Date.now() / 1000)) {
    const header = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
    const payload = b64url(JSON.stringify({ aud: AUDIENCE, iat: now, exp: now + TTL_SECONDS, jti: crypto.randomBytes(8).toString('hex') }));
    const body = `${header}.${payload}`;
    return { jwt: `${body}.${b64url(sign(body))}`, expires: now + TTL_SECONDS };
  }

  // Only HS256 with our key, our audience, and not expired; anything else is null.
  function verify(jwt, now = Math.floor(Date.now() / 1000)) {
    const parts = jwt.split('.');
    if (parts.length !== 3) return null;
    const [header, payload, signature] = parts;
    const expected = sign(`${header}.${payload}`);
    const given = Buffer.from(signature, 'base64url');
    if (given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) return null;
    try {
      const h = JSON.parse(Buffer.from(header, 'base64url'));
      const claims = JSON.parse(Buffer.from(payload, 'base64url'));
      if (h.alg !== 'HS256' || claims.aud !== AUDIENCE) return null;
      if (!Number.isInteger(claims.exp) || claims.exp <= now) return null;
      if (!Number.isInteger(claims.iat) || claims.iat > now + 60 || claims.exp - claims.iat > TTL_SECONDS) return null;
      return claims;
    } catch {
      return null;
    }
  }

  // 'token', 'jwt', or null when the request's bearer is neither.
  function check(req) {
    const given = (req.get('authorization') || '').replace(/^Bearer\s+/i, '');
    return given.split('.').length === 3 ? (verify(given) && 'jwt') : (isToken(given) && 'token') || null;
  }

  return { mint, verify, check };
}

module.exports = { createAuth, isLanPeer, fromLan, TTL_SECONDS };
