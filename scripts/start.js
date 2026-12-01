#!/usr/bin/env node
'use strict';

const { spawn, spawnSync } = require('child_process');
const fs = require('fs');
const https = require('https');
const path = require('path');

const rootDir = path.resolve(__dirname, '..');
const serverDir = path.join(rootDir, 'server');
const localOnly = process.argv.includes('--local');
const port = process.env.PORT || '8787';

function ensureServerDeps() {
  if (!fs.existsSync(path.join(serverDir, 'node_modules'))) {
    console.log('\n📦 Installing server dependencies (first run)...\n');
    const npmCmd = process.platform === 'win32' ? 'npm.cmd' : 'npm';
    const res = spawnSync(npmCmd, ['install'], { cwd: serverDir, stdio: 'inherit', shell: true });
    if (res.status !== 0) {
      process.exit(res.status || 1);
    }
  }
}

function downloadFile(url, dest) {
  return new Promise((resolve, reject) => {
    const req = https.get(url, (res) => {
      if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        return downloadFile(res.headers.location, dest).then(resolve, reject);
      }
      if (res.statusCode !== 200) {
        return reject(new Error(`Download failed with status ${res.statusCode}`));
      }
      const file = fs.createWriteStream(dest);
      res.pipe(file);
      file.on('finish', () => file.close(resolve));
      file.on('error', reject);
    });
    req.on('error', reject);
  });
}

async function resolveCloudflared() {
  const probe = spawnSync('cloudflared', ['--version'], { stdio: 'ignore', shell: true });
  if (probe.status === 0) return 'cloudflared';

  if (process.platform === 'win32') {
    const localBin = path.join(__dirname, 'cloudflared.exe');
    if (fs.existsSync(localBin)) return localBin;
    console.log('\n🌐 Downloading cloudflared.exe for instant Cloudflare Tunnel...');
    await downloadFile(
      'https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe',
      localBin
    );
    return localBin;
  }

  console.log('\n⚠️  cloudflared is not installed in PATH. Running in local-only mode.');
  console.log('   Install cloudflared: https://developers.cloudflare.com/cloudflare-one/connections/connect-apps/install-and-setup/installation/\n');
  return null;
}

async function main() {
  ensureServerDeps();

  const serverProc = spawn(process.execPath, ['server.js'], {
    cwd: serverDir,
    env: { ...process.env, PORT: port },
    stdio: 'inherit',
  });

  let cfProc = null;

  const shutdown = () => {
    if (cfProc && !cfProc.killed) {
      try { cfProc.kill(); } catch {}
    }
    if (serverProc && !serverProc.killed) {
      try { serverProc.kill(); } catch {}
    }
    process.exit(0);
  };

  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);

  serverProc.on('exit', (code) => {
    if (cfProc && !cfProc.killed) {
      try { cfProc.kill(); } catch {}
    }
    process.exit(code || 0);
  });

  if (localOnly) {
    return;
  }

  const cfBin = await resolveCloudflared();
  if (!cfBin) return;

  setTimeout(() => {
    console.log('\n🌐 Opening encrypted Cloudflare Tunnel (HTTP/2 + IPv4)...');
    console.log('   Paste the generated https://*.trycloudflare.com URL into your Android oziDesk app.\n');
    cfProc = spawn(
      cfBin,
      ['tunnel', '--protocol', 'http2', '--edge-ip-version', '4', '--url', `http://localhost:${port}`],
      { stdio: 'inherit' }
    );
    cfProc.on('exit', () => shutdown());
  }, 800);
}

main().catch((err) => {
  console.error('Failed to start oziDesk:', err.message);
  process.exit(1);
});
