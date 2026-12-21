const os = require('os');
const path = require('path');

const HOME = os.homedir();

// Copied from ~/git/wa-bot/src/sandbox.js.
//
// Speech and meeting transcripts are fed straight into a model that holds
// tools, and meetings carry other people's words, so treat every run as
// hostile: give it a throwaway
// home directory and mount in only what `claude` genuinely needs to run.
// Nothing else on the filesystem exists as far as the sandboxed process is
// concerned — no .env, no ssh keys, no project files.
function sandboxArgs({ mediaDir, configCopy, credsDir, guardDir, mcpDir }) {
  const args = [
    // The parent process has POCKET_TOKEN and STT_TOKEN in its
    // environment, and bwrap inherits the environment by default. /proc is
    // mounted, so an injected transcript could otherwise Read
    // /proc/self/environ and get the token echoed back in the reply.
    '--clearenv',
    '--ro-bind', '/usr', '/usr',
    '--ro-bind', '/opt', '/opt',
    '--symlink', 'usr/lib', '/lib',
    '--symlink', 'usr/lib64', '/lib64',
    '--symlink', 'usr/bin', '/bin',
    '--symlink', 'usr/sbin', '/sbin',
    '--ro-bind', '/etc/resolv.conf', '/etc/resolv.conf',
    '--ro-bind', '/etc/ssl', '/etc/ssl',
    '--ro-bind', '/etc/ca-certificates', '/etc/ca-certificates',
    '--ro-bind', '/etc/passwd', '/etc/passwd',
    '--ro-bind', '/etc/nsswitch.conf', '/etc/nsswitch.conf',
    '--ro-bind', '/etc/hosts', '/etc/hosts',
    '--proc', '/proc',
    '--dev', '/dev',
    '--tmpfs', '/tmp',
    // Throwaway HOME: anything claude writes (history, sessions) dies with the run.
    '--tmpfs', HOME,
    '--setenv', 'HOME', HOME,
    '--setenv', 'PATH', '/usr/bin:/bin',
    // Replies are Hebrew; without a UTF-8 locale the output can mangle.
    '--setenv', 'LANG', 'en_US.UTF-8',
    // Wait for the claude.ai connectors before the turn starts. By default they
    // connect in the background, and a short run without hooks started before
    // Gmail was there: from late November every inbox scan saw no Gmail tool
    // and found nothing.
    '--setenv', 'MCP_CONNECTION_NONBLOCKING', 'false',
    '--unshare-pid',
    '--unshare-uts',
    '--unshare-ipc',
    '--die-with-parent',
    '--new-session',
  ];

  // Auth. The OAuth credentials file can't be shared read-only: when its access
  // token expires the sandboxed claude refreshes it in memory, which burns the
  // single-use refresh token in the file without saving the new one — and from
  // then on every claude on the machine is logged out until /login. A
  // long-lived `claude setup-token` token needs no refresh, so prefer it.
  //
  // Except for calendar runs: claude.ai connectors don't load under a
  // setup-token (verified 2026-10-13, the tools list comes back empty). Those
  // runs get a writable directory as ~/.claude holding a copy of the real
  // credentials; a refresh lands in the copy and runClaude syncs it back
  // afterwards. The token must not be set here, since it would take precedence
  // over the file.
  if (credsDir) {
    args.push('--bind', credsDir, `${HOME}/.claude`);
  } else if (process.env.CLAUDE_CODE_OAUTH_TOKEN) {
    args.push('--setenv', 'CLAUDE_CODE_OAUTH_TOKEN', process.env.CLAUDE_CODE_OAUTH_TOKEN);
  } else {
    args.push('--ro-bind', `${HOME}/.claude/.credentials.json`, `${HOME}/.claude/.credentials.json`);
  }

  // Only mounted for trusted senders, since it's what enables the calendar
  // connector. It's a disposable copy, so writes don't touch the real config.
  if (configCopy) {
    args.push('--bind', configCopy, `${HOME}/.claude.json`);
  }

  if (mediaDir) {
    args.push('--ro-bind', mediaDir, mediaDir);
  }

  // A guarded run (claude.js, `guard`): the hook and its rules read-only, and
  // the one directory it writes its log to. Such a run has no file tools, so
  // only the hook can write there.
  if (guardDir) {
    args.push(
      '--ro-bind', path.join(__dirname, 'tool-guard.js'), '/guard/guard.js',
      '--ro-bind', path.join(guardDir, 'rules.json'), '/guard/rules.json',
      '--bind', path.join(guardDir, 'log'), '/guard/log',
    );
    // The values for placeholders, when the run has any: read by the hook only.
    const secrets = path.join(guardDir, 'secrets.json');
    if (require('fs').existsSync(secrets)) args.push('--ro-bind', secrets, '/guard/secrets.json');
  }

  // A run with its own MCP server (claude.js, `mcp`): its config, and the
  // server's node_modules it runs from, both read-only.
  if (mcpDir) {
    args.push(
      '--ro-bind', path.join(mcpDir, 'mcp.json'), '/mcp/mcp.json',
      '--ro-bind', path.join(__dirname, '..', 'node_modules'), '/mcp/node_modules',
    );
  }

  args.push('--chdir', mediaDir || '/tmp');

  return args;
}

module.exports = { sandboxArgs, HOME };
