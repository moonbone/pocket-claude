const webBrowser = require('./web-browser');
const log = require('./logger');

// Reads a login from a 1Password share link (share.1password.com/s#…), for a
// shop's login (purchases.js). Done here, in the server's own empty browser
// (web-browser.js) with no model: the page decrypts the item with the key in
// the link's fragment, and the values go straight to the login store. Nothing
// is logged but whether it worked.

const HOSTS = new Set(['share.1password.com', 'share.1password.eu', 'share.1password.ca']);
const LINK = /https:\/\/share\.1password\.(?:com|eu|ca)\/s#[A-Za-z0-9_\-]+(?:&[A-Za-z0-9_\-=]+)?/;

const isLink = (v) => {
  try {
    const u = new URL(String(v).trim());
    return u.protocol === 'https:' && HOSTS.has(u.hostname) && u.pathname === '/s' && u.hash.length > 10;
  } catch {
    return false;
  }
};

const linkIn = (text) => (String(text || '').match(LINK) || [])[0] || null;

// → { username, password, website, title } or { error }.
async function readLogin(link) {
  if (!isLink(link)) return { error: 'זה לא קישור שיתוף של 1Password.' };
  const { chromium } = require('playwright-core');
  let s = null;
  let browser = null;
  try {
    s = await webBrowser.open();
    browser = await chromium.connectOverCDP(s.cdp);
    const page = await browser.contexts()[0].newPage();
    await page.goto(String(link).trim(), { timeout: 30000 });
    const fields = page.locator('button[aria-haspopup="menu"]');
    try {
      await fields.first().waitFor({ timeout: 20000 });
    } catch {
      // Shared to named people only, expired, or used up.
      return { error: 'הקישור לא נפתח: ייתכן שפג תוקפו, שכבר נצפה, או שהוא משותף רק לכתובות מייל מסוימות. צריך קישור שפתוח לכל מי שמחזיק בו.' };
    }
    const title = ((await page.locator('h1').first().innerText().catch(() => '')) || '').trim();
    const out = {};
    const n = await fields.count();
    for (let i = 0; i < n; i++) {
      const field = fields.nth(i);
      const label = ((await field.innerText()).split('\n')[0] || '').trim().toLowerCase();
      if (!['username', 'password', 'website', 'email'].includes(label)) continue;
      let value = ((await field.innerText()).split('\n')[1] || '').trim();
      if (!value || /^•+$/.test(value)) {
        await field.click();
        const reveal = page.locator('[role^="menuitem"]', { hasText: /^reveal$/i });
        if (await reveal.count()) {
          await reveal.first().click();
          await page.waitForTimeout(300);
          value = ((await field.innerText()).split('\n')[1] || '').trim();
        } else {
          await page.keyboard.press('Escape');
        }
      }
      if (value && !/^•+$/.test(value)) out[label === 'email' ? 'username' : label] = out[label] || value;
    }
    if (!out.username || !out.password) return { error: 'לא מצאתי בקישור שם משתמש וסיסמה.' };
    return { username: out.username, password: out.password, website: out.website || null, title };
  } catch (err) {
    log.error('1password link: reading failed', err.message);
    return { error: 'לא הצלחתי לקרוא את הקישור.' };
  } finally {
    await browser?.close().catch(() => {});
    await s?.close();
  }
}

module.exports = { readLogin, isLink, linkIn };
