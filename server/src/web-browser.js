const { spawn } = require('child_process');
const crypto = require('crypto');
const dns = require('dns').promises;
const fs = require('fs');
const http = require('http');
const net = require('net');
const os = require('os');
const path = require('path');
const log = require('./logger');

// A browser of its own for a task (task-browser.js): Chromium with a new,
// empty profile for each job, deleted when the job ends, so no cookie, login
// or history of the owner's is in it.
//
// Two things hold it, outside anything the run can reach:
// - The internet only: every request goes through a proxy here that refuses
//   loopback, the home network and other private addresses (checked on the
//   address the name resolves to, which is then the one connected to).
// - Nothing is submitted until the owner approves: while a job is locked, the
//   server's own connection to the browser aborts every request that is not a
//   GET (a form post, a fetch that sends data). Reading and filling in work;
//   sending doesn't. The run connects to the same browser over CDP
//   (Playwright's MCP server) and can't lift it.
// Not covered: a form that sends by GET, and messages over an open WebSocket.

const CHROMIUM = process.env.PC_CHROMIUM || '/usr/bin/chromium';
const MAX_OPEN_MS = 45 * 60000;

// --- The proxy ---

const blocked = new net.BlockList();
for (const [a, bits] of [['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8], ['169.254.0.0', 16], ['172.16.0.0', 12], ['192.0.0.0', 24], ['192.168.0.0', 16], ['198.18.0.0', 15], ['224.0.0.0', 3]]) blocked.addSubnet(a, bits, 'ipv4');
for (const [a, bits] of [['::', 128], ['::1', 128], ['fc00::', 7], ['fe80::', 10], ['ff00::', 8]]) blocked.addSubnet(a, bits, 'ipv6');
const isPublic = (ip) => !blocked.check(ip, net.isIPv6(ip) ? 'ipv6' : 'ipv4');

// → a public address of `host` to connect to, or null.
async function publicAddress(host) {
  const name = host.replace(/^\[|\]$/g, '');
  if (net.isIP(name)) return isPublic(name) ? name : null;
  if (/(^|\.)(localhost|local|internal|lan|home|arpa)$/i.test(name)) return null;
  let all;
  try {
    all = await dns.lookup(name, { all: true });
  } catch {
    return null;
  }
  // Every address must be public: a name can answer with both.
  if (!all.length || !all.every((a) => isPublic(a.address))) return null;
  return (all.find((a) => a.family === 4) || all[0]).address;
}

let proxy = null;
function startProxy() {
  if (proxy) return proxy;
  proxy = new Promise((resolve) => {
    const server = http.createServer(async (req, res) => {
      // Plain http: an absolute URL.
      let url;
      try {
        url = new URL(req.url);
      } catch {
        res.writeHead(400).end();
        return;
      }
      const ip = await publicAddress(url.hostname);
      if (!ip || url.protocol !== 'http:') {
        res.writeHead(403, { 'content-type': 'text/plain' }).end('Blocked: not a public internet address.');
        return;
      }
      const upstream = http.request({ host: ip, port: url.port || 80, method: req.method, path: url.pathname + url.search, headers: { ...req.headers, host: url.host }, setHost: false }, (up) => {
        res.writeHead(up.statusCode, up.headers);
        up.pipe(res);
      });
      upstream.on('error', () => res.destroy());
      req.pipe(upstream);
    });
    server.on('connect', async (req, socket, head) => {
      const [host, portText] = req.url.split(/:(?=\d+$)/);
      const port = Number(portText) || 443;
      const ip = await publicAddress(host);
      if (!ip || ![80, 443, 8080, 8443].includes(port)) {
        socket.end('HTTP/1.1 403 Forbidden\r\n\r\n');
        return;
      }
      const upstream = net.connect(port, ip, () => {
        socket.write('HTTP/1.1 200 Connection Established\r\n\r\n');
        if (head?.length) upstream.write(head);
        upstream.pipe(socket);
        socket.pipe(upstream);
      });
      upstream.on('error', () => socket.destroy());
      socket.on('error', () => upstream.destroy());
    });
    server.listen(0, '127.0.0.1', () => resolve(server.address().port));
  });
  return proxy;
}

// --- Browsers ---

const sessions = new Map();

// → { id, cdp, unlock(), screenshot(), page(), close() }

// Headless Chromium says "HeadlessChrome" in its user agent, and search
// engines answer that with a "not a robot" check; this is the same browser's
// ordinary one.
let agent = null;
function userAgent() {
  if (!agent) {
    let major = '159';
    try {
      major = /(\d+)\./.exec(require('child_process').execFileSync(CHROMIUM, ['--version'], { encoding: 'utf8', timeout: 10000 }))[1];
    } catch {}
    agent = `Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major}.0.0.0 Safari/537.36`;
  }
  return agent;
}

// `locked: false`: nothing is held (the owner's choice for a task's browser,
// 2026-12-25); the proxy still refuses home and private addresses.
async function open({ locked = true } = {}) {
  const { chromium } = require('playwright-core');
  const proxyPort = await startProxy();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-browser-'));
  const child = spawn(CHROMIUM, [
    '--headless=new', '--remote-debugging-port=0', '--remote-debugging-address=127.0.0.1', `--user-data-dir=${dir}`,
    '--no-first-run', '--no-default-browser-check', '--disable-sync', '--disable-extensions', '--password-store=basic',
    `--proxy-server=http://127.0.0.1:${proxyPort}`, '--proxy-bypass-list=<-loopback>',
    '--force-webrtc-ip-handling-policy=disable_non_proxied_udp', '--disable-quic',
    '--window-size=1280,900', '--lang=he-IL', `--user-agent=${userAgent()}`, 'about:blank',
  ], { stdio: 'ignore' });
  const kill = () => {
    try {
      child.kill('SIGKILL');
    } catch {
      // already gone
    }
    fs.rm(dir, { recursive: true, force: true }, () => {});
  };
  let cdp = null;
  for (let i = 0; i < 75 && !cdp; i++) {
    await new Promise((r) => setTimeout(r, 200));
    try {
      const port = fs.readFileSync(path.join(dir, 'DevToolsActivePort'), 'utf8').split('\n')[0];
      if (port) cdp = `http://127.0.0.1:${port}`;
    } catch {
      // not yet
    }
  }
  if (!cdp) {
    kill();
    throw new Error('Chromium did not start');
  }
  let browser;
  try {
    browser = await chromium.connectOverCDP(cdp);
  } catch (err) {
    kill();
    throw err;
  }
  const context = browser.contexts()[0];
  const id = crypto.randomBytes(8).toString('hex');
  const s = { id, cdp, locked, blocked: 0 };
  await context.route('**/*', (route) => {
    const method = route.request().method();
    if (s.locked && method !== 'GET' && method !== 'HEAD' && method !== 'OPTIONS') {
      s.blocked++;
      return route.abort('blockedbyclient');
    }
    return route.continue();
  });
  // The page the run left: the last one open that isn't blank.
  s.page = () => {
    const pages = browser.contexts().flatMap((c) => c.pages());
    return [...pages].reverse().find((p) => p.url() !== 'about:blank') || pages[pages.length - 1] || null;
  };
  // Pages outside this context aren't held by the lock: the run must not make one.
  s.contexts = () => browser.contexts().length;
  s.unlock = () => {
    s.locked = false;
  };
  s.screenshot = async () => {
    const page = s.page();
    if (!page) return null;
    return { buffer: await page.screenshot({ type: 'jpeg', quality: 70 }), url: page.url(), title: await page.title().catch(() => '') };
  };
  s.close = async () => {
    clearTimeout(s.timer);
    sessions.delete(id);
    await browser.close().catch(() => {});
    kill();
  };
  s.timer = setTimeout(() => {
    log.info(`web browser ${id} closed: open too long`);
    s.close();
  }, MAX_OPEN_MS);
  sessions.set(id, s);
  log.info(`web browser ${id} opened`);
  return s;
}

const get = (id) => sessions.get(id) || null;

// What the run gets: Playwright's MCP server on this browser. Not: evaluating
// or running code, uploading files, installing, saving PDFs, network or
// console dumps, tabs (a new tab stays held; a new context would not).
const TOOLS = [
  'browser_navigate', 'browser_navigate_back', 'browser_snapshot', 'browser_click', 'browser_type', 'browser_fill_form',
  'browser_select_option', 'browser_press_key', 'browser_hover', 'browser_wait_for', 'browser_take_screenshot', 'browser_handle_dialog',
].map((t) => `mcp__web__${t}`);

const mcpFor = (s) => ({
  mcpServers: {
    web: {
      command: '/usr/bin/node',
      args: ['/mcp/node_modules/@playwright/mcp/cli.js', '--cdp-endpoint', s.cdp, '--output-dir', '/tmp/web-out', '--image-responses', 'allow'],
    },
  },
});

module.exports = { open, get, TOOLS, mcpFor, publicAddress, startProxy, MAX_OPEN_MS };
