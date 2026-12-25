const crypto = require('crypto');
const express = require('express');
const { Store } = require('./jobs');
const { verifyGoogleCredential } = require('./google');
const log = require('./logger');

// OAuth 2.1 for the MCP connector (mcp.js), adapted from ~/git/kids-cash/aws/oauth.mjs:
// discovery, dynamic client registration, authorization code with PKCE (S256),
// rotating refresh tokens, revocation.
//
// There is one user, the owner. Approving a connection means signing in with
// Google as PC_OWNER_EMAIL on the consent page. The Google credential carries a
// nonce made from that exact request, so it can't be used to approve another.
//
// The endpoints here are open to the internet, so nothing is stored before the
// owner has approved: a client's registration is its own signed client_id, and
// a request being approved is a signed blob in the page. Approved connections
// are data/mcp-grants/<id>.json, with only the hash of the refresh token. An
// access token lasts an hour and is checked against its grant on every use, so
// removing the grant cuts the connection at once.
//
// These tokens open /pc/mcp only. auth.js knows nothing of them, so they don't
// work on /pc/api, and POCKET_TOKEN and the app's JWTs don't work on /pc/mcp.

const SCOPE = 'tasks';
const ACCESS_TTL_S = 3600;
const CODE_TTL_MS = 2 * 60 * 1000;
const REQUEST_TTL_MS = 10 * 60 * 1000;
// The previous refresh token still works this long after a rotation, for a
// client that never got the answer with the new one.
const REFRESH_GRACE_MS = 2 * 60 * 1000;
// Where a code may be sent: Claude's own callback, or a program on the
// computer the browser runs on (Claude Code).
const REDIRECT_HOSTS = ['claude.ai', 'claude.com'];
const LOOPBACK = ['localhost', '127.0.0.1', '[::1]'];

const random = () => crypto.randomBytes(32).toString('base64url');
const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest('base64url');
const safeEqual = (a, b) => crypto.timingSafeEqual(Buffer.from(sha256(a)), Buffer.from(sha256(b)));
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);
const text = (v) => (typeof v === 'string' ? v : '');

function validRedirect(uri) {
  if (typeof uri !== 'string' || uri.length > 500) return false;
  let url;
  try { url = new URL(uri); } catch { return false; }
  if (url.hash || url.username || url.password) return false;
  if (url.protocol === 'https:') return REDIRECT_HOSTS.includes(url.host);
  return url.protocol === 'http:' && LOOPBACK.includes(url.hostname);
}

// `origin` is the public address (https://…, no path), `ownerEmails` who may approve.
function createMcpAuth({ origin, secret, googleClientId, ownerEmails }) {
  const ISSUER = `${origin}/pc`;
  const RESOURCE = `${origin}/pc/mcp`;
  const owners = ownerEmails.map((e) => e.trim().toLowerCase()).filter(Boolean);
  const grants = new Store('mcp-grants');
  const codes = new Map(); // sha256(code) → what it stands for; lost on restart, which is fine

  // Signed blobs, with a key per purpose so one kind never passes as another.
  const mac = (purpose, data) => crypto.createHmac('sha256', secret).update(`mcp:${purpose}:${data}`).digest('base64url');
  function seal(purpose, value) {
    const data = Buffer.from(JSON.stringify(value)).toString('base64url');
    return `${data}.${mac(purpose, data)}`;
  }
  function open(purpose, sealed) {
    const [data, given, extra] = text(sealed).split('.');
    if (!data || !given || extra !== undefined || !safeEqual(given, mac(purpose, data))) return null;
    const value = JSON.parse(Buffer.from(data, 'base64url'));
    return value.exp && value.exp <= Date.now() ? null : value;
  }

  // --- Discovery ---

  const resourceMetadata = {
    resource: RESOURCE,
    authorization_servers: [ISSUER],
    scopes_supported: [SCOPE],
    bearer_methods_supported: ['header'],
    resource_name: 'Pocket Claude',
  };
  const serverMetadata = {
    issuer: ISSUER,
    authorization_endpoint: `${ISSUER}/oauth/authorize`,
    token_endpoint: `${ISSUER}/oauth/token`,
    registration_endpoint: `${ISSUER}/oauth/register`,
    revocation_endpoint: `${ISSUER}/oauth/revoke`,
    response_types_supported: ['code'],
    grant_types_supported: ['authorization_code', 'refresh_token'],
    code_challenge_methods_supported: ['S256'],
    token_endpoint_auth_methods_supported: ['none'],
    revocation_endpoint_auth_methods_supported: ['none'],
    scopes_supported: [SCOPE],
    authorization_response_iss_parameter_supported: true,
  };
  // CloudFront forwards only /pc/*, and the one discovery address of an issuer
  // with a path that falls under it is OpenID's. Clients check that document
  // for OpenID's required fields, so they are here, though no ID token is ever
  // issued and the key list is empty.
  const openidMetadata = {
    ...serverMetadata,
    jwks_uri: `${ISSUER}/oauth/jwks`,
    subject_types_supported: ['public'],
    id_token_signing_alg_values_supported: ['RS256'],
  };

  const router = express.Router();
  const answer = (body) => (req, res) => res.set('Cache-Control', 'no-store').json(body);
  router.get(['/pc/.well-known/oauth-protected-resource', '/.well-known/oauth-protected-resource/pc/mcp'], answer(resourceMetadata));
  router.get(['/pc/.well-known/oauth-authorization-server', '/.well-known/oauth-authorization-server/pc'], answer(serverMetadata));
  router.get(['/pc/.well-known/openid-configuration', '/.well-known/openid-configuration/pc'], answer(openidMetadata));
  router.get('/pc/oauth/jwks', answer({ keys: [] }));

  const body = [express.json({ limit: '32kb' }), express.urlencoded({ extended: false, limit: '32kb' })];
  const fail = (res, error, description, code = 400) =>
    res.status(code).set('Cache-Control', 'no-store').json({ error, error_description: description });

  // --- Registration ---

  router.post('/pc/oauth/register', body, (req, res) => {
    const uris = req.body?.redirect_uris;
    if (!Array.isArray(uris) || !uris.length || uris.length > 5 || !uris.every(validRedirect)) {
      return fail(res, 'invalid_redirect_uri', 'redirect_uris must be on claude.ai, claude.com or this computer');
    }
    const name = text(req.body.client_name).trim().slice(0, 100) || 'Unnamed client';
    res.status(201).set('Cache-Control', 'no-store').json({
      client_id: seal('client', { name, uris }),
      client_name: name,
      redirect_uris: uris,
      grant_types: ['authorization_code', 'refresh_token'],
      response_types: ['code'],
      token_endpoint_auth_method: 'none',
    });
  });

  // --- Approval ---

  function redirectTo(uri, params) {
    const url = new URL(uri);
    for (const [k, v] of Object.entries({ ...params, iss: ISSUER })) if (v) url.searchParams.set(k, v);
    return url.toString();
  }

  router.get('/pc/oauth/authorize', (req, res) => {
    const q = Object.fromEntries(Object.entries(req.query).map(([k, v]) => [k, text(v)]));
    const client = open('client', q.client_id);
    // Never redirect to an address the client didn't register.
    if (!client) return page(res, 400, '<h1>Cannot connect</h1><p>Unknown client. Remove the connector and add it again.</p>');
    if (!client.uris.includes(q.redirect_uri)) return page(res, 400, '<h1>Cannot connect</h1><p>The return address does not match this client.</p>');
    const refuse = (error, error_description) => res.redirect(redirectTo(q.redirect_uri, { error, error_description, state: q.state }));
    if (q.response_type !== 'code') return refuse('unsupported_response_type', 'only code is supported');
    if (q.code_challenge_method !== 'S256' || !/^[A-Za-z0-9_-]{43}$/.test(q.code_challenge || '')) return refuse('invalid_request', 'PKCE with S256 is required');
    if (q.resource && q.resource.replace(/\/$/, '') !== RESOURCE) return refuse('invalid_target', 'unknown resource');

    const request = seal('request', {
      clientId: q.client_id, name: client.name, uri: q.redirect_uri, state: q.state, challenge: q.code_challenge,
      id: random(), exp: Date.now() + REQUEST_TTL_MS,
    });
    consentPage(res, { name: client.name, host: new URL(q.redirect_uri).host, request });
  });

  router.post('/pc/oauth/approve', body, async (req, res) => {
    const request = open('request', req.body?.request);
    if (!request) return fail(res, 'expired', 'This page expired. Go back to Claude and connect again.');
    let who;
    try {
      who = await verifyGoogleCredential(text(req.body.credential), { clientId: googleClientId, nonce: sha256(req.body.request) });
    } catch (err) {
      log.error('mcp approval refused', err.message);
      return fail(res, 'sign_in_failed', 'Google sign-in could not be verified.', 401);
    }
    if (!owners.includes(who.email.toLowerCase())) {
      log.error('mcp approval refused: not the owner');
      return fail(res, 'access_denied', 'This account is not the owner of this Pocket Claude.', 403);
    }
    for (const [k, c] of codes) if (c.exp <= Date.now()) codes.delete(k);
    const code = random();
    codes.set(sha256(code), { ...request, exp: Date.now() + CODE_TTL_MS });
    log.info('mcp connection approved', JSON.stringify(request.name));
    res.set('Cache-Control', 'no-store').json({ redirect: redirectTo(request.uri, { code, state: request.state }) });
  });

  // --- Tokens ---

  function issue(res, grant) {
    const refresh = random();
    const now = Date.now();
    grants.update(grant.id, { refreshHash: sha256(refresh), previousHash: grant.refreshHash || null, rotated: now });
    res.set('Cache-Control', 'no-store').json({
      access_token: seal('access', { g: grant.id, exp: now + ACCESS_TTL_S * 1000 }),
      token_type: 'Bearer',
      expires_in: ACCESS_TTL_S,
      refresh_token: `${grant.id}.${refresh}`,
      scope: SCOPE,
    });
  }

  function grantOfRefresh(token) {
    const [id, value] = text(token).split('.');
    const grant = value && grants.get(id);
    if (!grant) return null;
    if (safeEqual(sha256(value), grant.refreshHash)) return grant;
    const inGrace = grant.previousHash && Date.now() - grant.rotated < REFRESH_GRACE_MS;
    return inGrace && safeEqual(sha256(value), grant.previousHash) ? grant : null;
  }

  router.post('/pc/oauth/token', body, (req, res) => {
    const b = req.body || {};
    if (b.grant_type === 'authorization_code') {
      const key = sha256(text(b.code));
      const code = codes.get(key);
      codes.delete(key); // one use, whatever happens next
      if (!code || code.exp <= Date.now()) return fail(res, 'invalid_grant', 'the code is invalid or expired');
      if (b.client_id !== code.clientId || b.redirect_uri !== code.uri) return fail(res, 'invalid_grant', 'the code belongs to another request');
      if (!/^[A-Za-z0-9._~-]{43,128}$/.test(text(b.code_verifier)) || !safeEqual(sha256(b.code_verifier), code.challenge)) {
        return fail(res, 'invalid_grant', 'PKCE verification failed');
      }
      return issue(res, grants.create({ name: code.name, clientHash: sha256(code.clientId) }));
    }
    if (b.grant_type === 'refresh_token') {
      const grant = grantOfRefresh(b.refresh_token);
      if (!grant || (b.client_id && sha256(b.client_id) !== grant.clientHash)) return fail(res, 'invalid_grant', 'the refresh token is invalid or revoked');
      return issue(res, grant);
    }
    fail(res, 'unsupported_grant_type', 'use authorization_code or refresh_token');
  });

  // Either token ends the whole connection. Always 200 (RFC 7009).
  router.post('/pc/oauth/revoke', body, (req, res) => {
    const token = text(req.body?.token);
    const grant = grantOfRefresh(token) || grantOfAccess(token);
    if (grant) grants.remove(grant.id);
    res.json({});
  });

  // A body that isn't JSON, or too big.
  router.use('/pc/oauth', (err, req, res, next) => (res.headersSent ? next(err) : fail(res, 'invalid_request', 'the body could not be read')));

  function grantOfAccess(token) {
    const access = open('access', token);
    return access && grants.get(access.g);
  }

  // For /pc/mcp: the approved connection in req.grant, or a 401 that says where to sign in.
  function authorize(req, res, next) {
    req.grant = grantOfAccess((req.get('authorization') || '').replace(/^Bearer\s+/i, ''));
    if (req.grant) return next();
    res.status(401)
      .set('WWW-Authenticate', `Bearer resource_metadata="${ISSUER}/.well-known/oauth-protected-resource", scope="${SCOPE}"`)
      .json({ error: 'invalid_token', error_description: 'sign in required' });
  }

  // --- Pages ---

  function page(res, status, inner, script = '') {
    const nonce = crypto.randomBytes(16).toString('base64');
    res.status(status).set({
      'Cache-Control': 'no-store',
      'X-Frame-Options': 'DENY',
      'Content-Security-Policy': [
        "default-src 'none'", "base-uri 'none'", "frame-ancestors 'none'", "form-action 'none'",
        `script-src 'nonce-${nonce}' https://accounts.google.com/gsi/client`,
        "style-src 'unsafe-inline' https://accounts.google.com/gsi/style",
        'frame-src https://accounts.google.com/gsi/',
        "connect-src 'self' https://accounts.google.com/gsi/",
      ].join('; '),
    }).type('html').send(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Pocket Claude</title><style>
:root{color-scheme:light dark}body{margin:0;font:16px/1.5 system-ui,sans-serif}
main{max-width:440px;margin:48px auto;padding:24px}h1{font-size:20px}#err{color:#d33}</style></head>
<body><main>${inner}</main>${script && `<script src="https://accounts.google.com/gsi/client" nonce="${nonce}"></script><script nonce="${nonce}">${script}</script>`}</body></html>`);
  }

  function consentPage(res, { name, host, request }) {
    page(res, 200, `<h1>Connect ${esc(name)} to your tasks?</h1>
<p>It will be able to read your Pocket Claude tasks and their conversations, add and change tasks, and write on a task in your name. It can't delete tasks or approve the assistant's actions.</p>
<p>You will return to <b>${esc(host)}</b>.</p>
<p>Signing in with Google approves the connection. To refuse, close this page.</p>
<div id="google"></div><p id="err" role="alert"></p>`, `
const request = ${JSON.stringify(request)};
const err = document.getElementById('err');
if (!window.google) err.textContent = 'Google sign-in did not load. Reload the page.';
else {
  google.accounts.id.initialize({ client_id: ${JSON.stringify(googleClientId).replace(/</g, '\\u003c')}, nonce: ${JSON.stringify(sha256(request))}, callback: async ({ credential }) => {
    try {
      const r = await fetch('/pc/oauth/approve', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ request, credential }) });
      const a = await r.json();
      if (r.ok) location.href = a.redirect; else err.textContent = a.error_description;
    } catch { err.textContent = 'The server did not answer. Try again.'; }
  } });
  google.accounts.id.renderButton(document.getElementById('google'), { theme: 'outline', size: 'large' });
}`);
  }

  const connections = {
    list: () => grants.list().map((g) => ({ id: g.id, name: g.name, created: g.created, lastRefreshed: g.updated })),
    remove: (id) => Boolean(grants.get(id)) && (grants.remove(id), true),
  };
  return { router, authorize, connections };
}

module.exports = { createMcpAuth };
