const { openChrome, imageSize } = require('./chrome-bridge');
const log = require('./logger');

// A "not a robot" check (reCAPTCHA and the like) on a page the browser run met
// is for a person to pass, and nothing here passes it for them. The run stops
// (purchases.js, status needs_human); the server opens that page in a tab of
// its own in the owner's Chrome and keeps it open; the app shows the tab's
// screenshot, the owner taps on it, and the taps are sent to that tab
// (chrome-bridge.js, no model), until they say it's solved.
//
// Its own tab, because each connection to the Chrome extension sees only the
// tabs it opened: the run's tab is out of reach once the run ends. What is
// done in this tab (passing the check, signing in) carries over in Chrome's
// cookies, and the run that continues opens a new tab, signed in.
//
// Only that one tab, only while its address is on the purchase's own site, for
// a limited time and number of actions, and only taps, scrolling, a short text,
// Enter/Tab/Backspace, and typing the shop login the owner saved (its value
// never leaves the server). Nothing is stored: screenshots go to the app only.

const MAX_AGE_MS = 30 * 60000;
const MAX_ACTIONS = 120;
const KEYS = new Set(['Enter', 'Tab', 'Backspace']);

// purchaseId → { call, close, tabId, timer }: the open bridge. Lost on a
// restart, which ends the check.
const open = new Map();

const hostOf = (url) => {
  try {
    return new URL(url).hostname.toLowerCase().replace(/^www\./, '');
  } catch {
    return '';
  }
};
const onSite = (url, site) => {
  const h = hostOf(url);
  const s = String(site || '').toLowerCase().replace(/^www\./, '');
  return !!s && (h === s || h.endsWith(`.${s}`));
};

// The page the run stopped on: the address the extension last reported for
// the tab it worked in, or the last address it navigated to.
function pageOf(seen, site) {
  const said = (seen?.responses || []).flatMap((r) => [...String(r.response || '').matchAll(/(?:\("|"url":\s*")(https?:\/\/[^"\s]+)"/g)].map((m) => m[1]));
  const went = (seen?.calls || []).filter((c) => c.allowed && typeof c.input?.url === 'string').map((c) => c.input.url);
  return [...went, ...said].reverse().find((u) => onSite(u, site)) || null;
}

// The sign-in fields of a read_page answer: the password field, and the text
// field just before it for the username. → { username, password } refs, either
// may be missing. Lines look like: textbox "Password" [ref_7] type="password".
function loginFields(tree) {
  const fields = String(tree || '').split('\n')
    .map((line) => ({ line, ref: (/\[(ref_\d+)\]/.exec(line) || [])[1] }))
    .filter((f) => f.ref && /^\s*(textbox|searchbox|input|combobox)\b/i.test(f.line));
  const at = fields.findIndex((f) => /type="?password|"[^"]*(password|סיסמ)[^"]*"/i.test(f.line));
  if (at < 0) return {};
  const before = fields.slice(0, at).reverse();
  const user = before.find((f) => /type="?(email|text)|"[^"]*(user|e-?mail|mail|login|שם משתמש|משתמש|דוא"?ל|אימייל|מייל)[^"]*"/i.test(f.line)) || before[0];
  return { password: fields[at].ref, username: user?.ref };
}

// Fills the shop login the owner saved into the page's sign-in form, so they
// only have the check to pass. Best effort: the buttons on the check screen
// type it too. The values go to the page only, never into the log.
async function fillLogin(call, tabId, login) {
  if (!login?.username && !login?.password) return 0;
  const page = await call('read_page', { tabId, filter: 'interactive' });
  const refs = loginFields(page.text);
  let filled = 0;
  for (const name of ['username', 'password']) {
    if (!refs[name] || !login[name]) continue;
    const out = await call('form_input', { ref: refs[name], value: login[name], tabId });
    if (!out.isError) filled += 1;
  }
  return filled;
}

// When the run stopped: open the page in a tab of the server's own, kept, and
// fill in the saved login if the page asks for one. → { url } or { error }.
async function begin(p, seen, login = null) {
  const url = pageOf(seen, p.host) || `https://${p.host}/`;
  try {
    end(p.id);
    const bridge = await openChrome();
    const ctx = await bridge.call('tabs_context_mcp', { createIfEmpty: true });
    let tabId = Number((/"tabId":\s*(\d+)/.exec(ctx.text) || [])[1]);
    if (!tabId) {
      const made = await bridge.call('tabs_create_mcp', {});
      tabId = Number((/Tab ID: (\d+)/.exec(made.text) || [])[1]);
    }
    if (!tabId) {
      bridge.close();
      return { error: 'no tab' };
    }
    await bridge.call('navigate', { url, tabId });
    const filled = await fillLogin(bridge.call, tabId, login).catch((err) => { log.error('human check: filling the login failed', err); return 0; });
    if (filled) log.info(`human check filled the login purchase=${p.id} fields=${filled}`);
    const timer = setTimeout(() => end(p.id), MAX_AGE_MS);
    open.set(p.id, { ...bridge, tabId, timer });
    log.info(`human check opened purchase=${p.id} tab=${tabId}`);
    return { url, tabId };
  } catch (err) {
    log.error('human check: opening the page failed', err);
    return { error: 'Chrome on the computer did not answer' };
  }
}

// Closes the tab and the bridge (best effort).
function end(id) {
  const b = open.get(id);
  if (!b) return Promise.resolve();
  open.delete(id);
  clearTimeout(b.timer);
  return b.call('tabs_close_mcp', { tabId: b.tabId }).catch(() => {}).finally(() => b.close());
}

// → { error, code } when this purchase can't be helped by a person now.
function problem(p) {
  if (!p || p.status !== 'needs_human' || !p.human) return { error: 'this purchase is not waiting for a person', code: 409 };
  if (!open.has(p.id)) return { error: 'the page is no longer open (the server restarted or it waited too long): ask for the purchase again', code: 409 };
  if (Date.now() - p.human.since > MAX_AGE_MS) return { error: 'the check waited too long: ask for the payment again', code: 409 };
  if ((p.human.actions || 0) >= MAX_ACTIONS) return { error: 'too many taps for one check', code: 409 };
  return null;
}

// The tab must still be there and on the purchase's site.
async function checkTab(b, p) {
  const ctx = await b.call('tabs_context_mcp', {});
  const at = new RegExp(`"tabId":\\s*${b.tabId},[^}]*?"url":\\s*"([^"]+)"`).exec(ctx.text) || new RegExp(`tabId ${b.tabId}: .*?\\("?(https?://[^")\\s]+)`).exec(ctx.text);
  if (!at) return { error: 'the browser tab is gone', code: 409 };
  if (!onSite(at[1], p.host)) return { error: `the tab left ${p.host}`, code: 409 };
  return null;
}

async function shot(b) {
  const out = await b.call('computer', { action: 'screenshot', tabId: b.tabId });
  const image = out.images[0];
  if (!image) return { error: 'no screenshot came back', code: 502 };
  const size = imageSize(image.buffer);
  return { image, width: size?.width || 0, height: size?.height || 0 };
}

// → { image: { mimeType, buffer }, width, height } or { error, code }.
async function screen(p) {
  const bad = problem(p);
  if (bad) return bad;
  const b = open.get(p.id);
  try {
    return (await checkTab(b, p)) || (await shot(b));
  } catch (err) {
    log.error('human check screen failed', err);
    return { error: 'Chrome on the computer did not answer', code: 502 };
  }
}

// `act`: { clicks: [{x, y} in 0..1], scroll: 'up'|'down', text, key, secret:
// 'username'|'password' }, in that order. `login` is the shop login the owner
// saved, for `secret`. → { ok: true, actions } or { error, code }.
async function act(p, act = {}, login = null) {
  const bad = problem(p);
  if (bad) return bad;
  const clicks = (Array.isArray(act.clicks) ? act.clicks : []).slice(0, 12)
    .filter((c) => Number.isFinite(c?.x) && Number.isFinite(c?.y) && c.x >= 0 && c.x <= 1 && c.y >= 0 && c.y <= 1);
  const text = typeof act.text === 'string' ? act.text.slice(0, 64) : '';
  const key = act.key && KEYS.has(act.key) ? act.key : null;
  if (act.key && !key) return { error: 'key is Enter, Tab or Backspace', code: 400 };
  const secret = ['username', 'password'].includes(act.secret) ? act.secret : null;
  if (act.secret && !secret) return { error: 'secret is username or password', code: 400 };
  if (secret && !login?.[secret]) return { error: `no saved ${secret} for ${p.host}`, code: 409 };
  if (!clicks.length && !act.scroll && !text && !key && !secret) return { error: 'nothing to do', code: 400 };
  const b = open.get(p.id);
  const tabId = b.tabId;
  try {
    const wrong = await checkTab(b, p);
    if (wrong) return wrong;
    const first = await shot(b);
    if (first.error) return first;
    const { width, height } = first;
    if (!width || !height) return { error: 'could not tell the screenshot size', code: 502 };
    let done = 0;
    for (const c of clicks) {
      await b.call('computer', { action: 'left_click', coordinate: [Math.round(c.x * width), Math.round(c.y * height)], tabId });
      done += 1;
      await new Promise((r) => setTimeout(r, 400));
    }
    if (act.scroll === 'up' || act.scroll === 'down') {
      await b.call('computer', { action: 'scroll', coordinate: [Math.round(width / 2), Math.round(height / 2)], scroll_direction: act.scroll, scroll_amount: 5, tabId });
      done += 1;
    }
    if (text) {
      await b.call('computer', { action: 'type', text, tabId });
      done += 1;
    }
    if (secret) {
      // Into the field the owner tapped; only on the shop's own site (checkTab above).
      await b.call('computer', { action: 'type', text: login[secret], tabId });
      done += 1;
    }
    if (key) {
      await b.call('computer', { action: 'key', text: key, tabId });
      done += 1;
    }
    return { ok: true, actions: done };
  } catch (err) {
    log.error('human check act failed', err);
    return { error: 'Chrome on the computer did not answer', code: 502 };
  }
}

module.exports = { begin, end, problem, screen, act, pageOf, loginFields, MAX_AGE_MS };
