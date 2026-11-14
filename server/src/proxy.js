const http = require('http');

// Passes a request on to another pocket-claude server on this machine, body
// and all, and streams the answer back. This is how a beta server shares the
// one address the phone can reach: this server listens on the forwarded port
// and hands /pc/beta/api/* to the beta, and the beta hands back to this one
// whatever it doesn't serve itself.
//
// Mounted with app.use(prefix, …), so req.url is what follows the prefix and
// goes under `path` on the other side. No body parser may run before it.
//
// Every passed request gets a Via header. The JWT mint only trusts a request
// that carries no proxy headers (auth.js, fromLan), and a proxied one reaches
// the other server from loopback, so without the header a request from
// anywhere would look like it came from the home network.
function proxyTo(target, path = '/pc/api') {
  const { hostname, port } = new URL(target);
  return (req, res) => {
    const via = [req.headers.via, '1.1 pocket-claude'].filter(Boolean).join(', ');
    const forwardedFor = [req.headers['x-forwarded-for'], req.socket.remoteAddress].filter(Boolean).join(', ');
    const out = http.request(
      {
        hostname,
        port,
        method: req.method,
        path: path + req.url,
        headers: { ...req.headers, host: `${hostname}:${port}`, via, 'x-forwarded-for': forwardedFor },
      },
      (answer) => {
        res.writeHead(answer.statusCode, answer.headers);
        answer.pipe(res);
      }
    );
    out.on('error', () => {
      if (res.headersSent) return res.destroy();
      res.status(502).json({ error: `the server at ${hostname}:${port} is not answering` });
    });
    res.on('close', () => out.destroy());
    req.pipe(out);
  };
}

module.exports = { proxyTo };
