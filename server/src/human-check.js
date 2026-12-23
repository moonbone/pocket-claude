const { withChrome, imageSize } = require('./chrome-bridge');
const log = require('./logger');

// A "not a robot" check (reCAPTCHA and the like) on a page the browser run met
// is for a person to pass, and nothing here passes it for them. The run stops
// and leaves its tab open (purchases.js, status needs_human); the app shows the
// tab's screenshot, the owner taps on it, and those taps are sent to that tab,
// straight to Chrome (chrome-bridge.js), until they say it's solved.
//
// Only that one tab, only while its address is on the purchase's own site, for
// a limited time and number of actions, and only taps, scrolling, a short text
// and Enter/Tab/Backspace: not a general remote control of the browser. Nothing
// is stored: the screenshots are sent to the app and forgotten.

const MAX_AGE_MS = 30 * 60000;
const MAX_ACTIONS = 120;
const KEYS = new Set(['Enter', 'Tab', 'Backspace']);

const hostOf = (url) => {
  try {
    return new URL(url).hostname.toLowerCase().replace(/^www\./, '');
  } catch {
    return '';
  }
};
const onSite = (url, site) => {
  const h = hostOf(url);
  return h === site || h.endsWith(`.${site}`);
};

// The tab a run worked in: the last tabId in its calls (the guard's log), or,
// when it never named one (navigate makes its own tab), the one the extension
// said it acted on ("Executed on tabId: N" in its answers).
function tabOf(seen) {
  const ids = (seen?.calls || []).map((c) => c.input?.tabId).filter((n) => Number.isInteger(n));
  if (ids.length) return ids[ids.length - 1];
  const said = (seen?.responses || []).flatMap((r) => [...String(r.response || '').matchAll(/(?:Executed on tabId|Tab ID):\s*(\d+)/g)].map((m) => Number(m[1])));
  return said.length ? said[said.length - 1] : null;
}

// → { error, code } when this purchase can't be helped by a person now.
function problem(p) {
  if (!p || p.status !== 'needs_human' || !p.human?.tabId) return { error: 'this purchase is not waiting for a person', code: 409 };
  if (Date.now() - p.human.since > MAX_AGE_MS) return { error: 'the check waited too long: ask for the payment again', code: 409 };
  if ((p.human.actions || 0) >= MAX_ACTIONS) return { error: 'too many taps for one check', code: 409 };
  return null;
}

// The tab must still exist and be on the purchase's site.
async function checkTab(call, p) {
  const ctx = await call('tabs_context_mcp', {});
  let tabs = [];
  try {
    tabs = JSON.parse(ctx.text.slice(0, ctx.text.indexOf('\n\n') > 0 ? ctx.text.indexOf('\n\n') : undefined)).availableTabs || [];
  } catch {
    tabs = [];
  }
  const tab = tabs.find((t) => t.tabId === p.human.tabId);
  if (!tab) return { error: 'the browser tab is gone', code: 409 };
  if (!onSite(tab.url, p.host)) return { error: `the tab left ${p.host}`, code: 409 };
  return null;
}

async function shot(call, p) {
  const out = await call('computer', { action: 'screenshot', tabId: p.human.tabId });
  const image = out.images[0];
  if (!image) return { error: 'no screenshot came back', code: 502 };
  const size = imageSize(image.buffer);
  return { image, width: size?.width || 0, height: size?.height || 0 };
}

// → { image: { mimeType, buffer }, width, height } or { error, code }.
async function screen(p) {
  const bad = problem(p);
  if (bad) return bad;
  try {
    return await withChrome(async (call) => (await checkTab(call, p)) || shot(call, p));
  } catch (err) {
    log.error('human check screen failed', err);
    return { error: 'Chrome on the computer did not answer', code: 502 };
  }
}

// `act`: { clicks: [{x, y} in 0..1], scroll: 'up'|'down', text, key }, in that order.
// → { ok: true, actions } or { error, code }.
async function act(p, act = {}) {
  const bad = problem(p);
  if (bad) return bad;
  const clicks = (Array.isArray(act.clicks) ? act.clicks : []).slice(0, 12)
    .filter((c) => Number.isFinite(c?.x) && Number.isFinite(c?.y) && c.x >= 0 && c.x <= 1 && c.y >= 0 && c.y <= 1);
  const text = typeof act.text === 'string' ? act.text.slice(0, 64) : '';
  const key = act.key && KEYS.has(act.key) ? act.key : null;
  if (act.key && !key) return { error: 'key is Enter, Tab or Backspace', code: 400 };
  if (!clicks.length && !act.scroll && !text && !key) return { error: 'nothing to do', code: 400 };
  try {
    return await withChrome(async (call) => {
      const wrong = await checkTab(call, p);
      if (wrong) return wrong;
      const tabId = p.human.tabId;
      const first = await shot(call, p);
      if (first.error) return first;
      const { width, height } = first;
      if (!width || !height) return { error: 'could not tell the screenshot size', code: 502 };
      let done = 0;
      for (const c of clicks) {
        await call('computer', { action: 'left_click', coordinate: [Math.round(c.x * width), Math.round(c.y * height)], tabId });
        done += 1;
        await new Promise((r) => setTimeout(r, 400));
      }
      if (act.scroll === 'up' || act.scroll === 'down') {
        await call('computer', { action: 'scroll', coordinate: [Math.round(width / 2), Math.round(height / 2)], scroll_direction: act.scroll, scroll_amount: 5, tabId });
        done += 1;
      }
      if (text) {
        await call('computer', { action: 'type', text, tabId });
        done += 1;
      }
      if (key) {
        await call('computer', { action: 'key', text: key, tabId });
        done += 1;
      }
      // The page may have gone elsewhere: nothing more is done until the owner sees it.
      return { ok: true, actions: done };
    });
  } catch (err) {
    log.error('human check act failed', err);
    return { error: 'Chrome on the computer did not answer', code: 502 };
  }
}

// Closes the tab the run left open (best effort).
async function closeTab(p) {
  if (!p?.human?.tabId) return;
  try {
    await withChrome(async (call) => {
      if (!(await checkTab(call, p))) await call('tabs_close_mcp', { tabId: p.human.tabId });
    });
  } catch (err) {
    log.error('human check: closing the tab failed', err);
  }
}

module.exports = { tabOf, problem, screen, act, closeTab, MAX_AGE_MS };
