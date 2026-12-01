const http = require('http');
const path = require('path');
const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = parseInt(process.env.PORT || '8787', 10);
const ACCESS_TOKEN = process.env.OZIDESK_TOKEN || '';

const app = express();
app.use(express.json());
app.use(express.static(path.join(__dirname, 'public')));

app.get('/api/health', (_req, res) => {
  res.json({
    ok: true,
    uptime: Math.floor(process.uptime()),
    devicesOnline: agents.size,
    viewersConnected: viewers.size,
  });
});

app.get('/api/devices', (_req, res) => {
  res.json({ devices: serializeDevices() });
});

const server = http.createServer(app);

// Disable perMessageDeflate for lowest possible video latency
const wss = new WebSocketServer({
  noServer: true,
  perMessageDeflate: false,
  maxPayload: 8 * 1024 * 1024,
});

/**
 * Map<deviceId, {
 *   ws: WebSocket,
 *   info: object,
 *   spsPps: Buffer | null,
 *   videoInfo: object | null,
 *   viewers: Set<WebSocket>,
 *   lastSeen: number,
 *   pin: string
 * }>
 */
const agents = new Map();

/**
 * Map<WebSocket, {
 *   deviceId: string | null,
 *   id: string
 * }>
 */
const viewers = new Map();

let viewerSeq = 1;

function serializeDevices() {
  const list = [];
  for (const [deviceId, agent] of agents.entries()) {
    list.push({
      deviceId,
      name: agent.info.name || agent.info.model || 'Android Device',
      model: agent.info.model || '',
      manufacturer: agent.info.manufacturer || '',
      androidVersion: agent.info.androidVersion || '',
      width: agent.info.width || 1080,
      height: agent.info.height || 1920,
      battery: agent.info.battery ?? -1,
      accessibilityReady: !!agent.info.accessibilityReady,
      screenReady: !!agent.info.screenReady,
      streaming: !!agent.info.streaming,
      requiresPin: !!(agent.pin && agent.pin.length > 0),
      viewersCount: agent.viewers.size,
      online: agent.ws.readyState === WebSocket.OPEN,
      lastSeen: agent.lastSeen,
    });
  }
  return list;
}

function broadcastDeviceList() {
  const payload = JSON.stringify({ type: 'devices', list: serializeDevices() });
  for (const ws of viewers.keys()) {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(payload);
    }
  }
}

function sendJson(ws, obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
  }
}

function detachViewer(viewerWs) {
  const state = viewers.get(viewerWs);
  if (!state || !state.deviceId) return;
  const agent = agents.get(state.deviceId);
  state.deviceId = null;
  if (agent) {
    agent.viewers.delete(viewerWs);
    if (agent.viewers.size === 0) {
      sendJson(agent.ws, { type: 'stop_stream' });
      agent.info.streaming = false;
    }
    broadcastDeviceList();
  }
}

server.on('upgrade', (request, socket, head) => {
  // Disable Nagle's algorithm for minimal latency
  socket.setNoDelay(true);

  const url = new URL(request.url, `http://${request.headers.host || 'localhost'}`);
  if (ACCESS_TOKEN) {
    const token = url.searchParams.get('token') || request.headers['x-ozidesk-token'];
    if (token !== ACCESS_TOKEN) {
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }
  }

  if (url.pathname === '/ws/agent') {
    wss.handleUpgrade(request, socket, head, (ws) => handleAgentConnection(ws, request));
  } else if (url.pathname === '/ws/viewer') {
    wss.handleUpgrade(request, socket, head, (ws) => handleViewerConnection(ws, request));
  } else {
    socket.destroy();
  }
});

function handleAgentConnection(ws, req) {
  let boundDeviceId = null;
  ws.isAlive = true;

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (data, isBinary) => {
    if (isBinary) {
      if (!boundDeviceId) return;
      const agent = agents.get(boundDeviceId);
      if (!agent || agent.ws !== ws) return;

      const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
      if (buf.length < 2) return;

      const packetType = buf[0];
      if (packetType === 0x01) {
        // Cache SPS/PPS codec config
        agent.spsPps = Buffer.from(buf);
      }

      // Zero-copy fan-out to all attached viewers, dropping frames for slow consumers
      for (const viewerWs of agent.viewers) {
        if (viewerWs.readyState !== WebSocket.OPEN) continue;
        // Backpressure protection: if viewer buffer > 1.5MB and this is a delta frame (0x03), skip it
        if (packetType === 0x03 && viewerWs.bufferedAmount > 1500000) {
          continue;
        }
        viewerWs.send(buf, { binary: true });
      }
      return;
    }

    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch {
      return;
    }

    if (msg.type === 'register') {
      const deviceId = String(msg.deviceId || '').trim();
      if (!deviceId) return;

      // Replace old socket if same device reconnected
      const existing = agents.get(deviceId);
      const preservedViewers = existing ? existing.viewers : new Set();
      if (existing && existing.ws !== ws) {
        try { existing.ws.terminate(); } catch {}
      }

      boundDeviceId = deviceId;
      const agentRecord = {
        ws,
        info: {
          name: msg.name || msg.model || 'Android',
          model: msg.model || '',
          manufacturer: msg.manufacturer || '',
          androidVersion: msg.androidVersion || '',
          width: msg.width || 1080,
          height: msg.height || 1920,
          battery: msg.battery ?? -1,
          accessibilityReady: !!msg.accessibilityReady,
          screenReady: !!msg.screenReady,
          streaming: !!msg.streaming,
        },
        pin: typeof msg.pin === 'string' ? msg.pin : '',
        spsPps: null,
        videoInfo: null,
        viewers: preservedViewers,
        lastSeen: Date.now(),
      };
      agents.set(deviceId, agentRecord);

      console.log(`[AGENT] Connected: ${deviceId} (${agentRecord.info.manufacturer} ${agentRecord.info.model}) from ${req.socket.remoteAddress}`);
      sendJson(ws, { type: 'registered', deviceId, serverTime: Date.now() });

      // If viewers were waiting/reconnecting, resume stream automatically
      if (agentRecord.viewers.size > 0) {
        sendJson(ws, { type: 'start_stream', maxSize: 960, bitrate: 2500000, fps: 30 });
      }
      broadcastDeviceList();
      return;
    }

    if (!boundDeviceId) return;
    const agent = agents.get(boundDeviceId);
    if (!agent || agent.ws !== ws) return;
    agent.lastSeen = Date.now();

    if (msg.type === 'status') {
      Object.assign(agent.info, {
        width: msg.width ?? agent.info.width,
        height: msg.height ?? agent.info.height,
        battery: msg.battery ?? agent.info.battery,
        accessibilityReady: msg.accessibilityReady ?? agent.info.accessibilityReady,
        screenReady: msg.screenReady ?? agent.info.screenReady,
        streaming: msg.streaming ?? agent.info.streaming,
      });
      broadcastDeviceList();
      for (const viewerWs of agent.viewers) {
        sendJson(viewerWs, { type: 'device_status', deviceId: boundDeviceId, ...agent.info });
      }
    } else if (msg.type === 'video_info') {
      agent.videoInfo = msg;
      for (const viewerWs of agent.viewers) {
        sendJson(viewerWs, msg);
      }
    } else if (msg.type === 'pong') {
      for (const viewerWs of agent.viewers) {
        sendJson(viewerWs, { type: 'agent_pong', ts: msg.ts });
      }
    } else if (msg.type === 'error') {
      for (const viewerWs of agent.viewers) {
        sendJson(viewerWs, { type: 'error', message: msg.message || 'Device error' });
      }
    }
  });

  ws.on('close', () => {
    if (!boundDeviceId) return;
    const agent = agents.get(boundDeviceId);
    if (!agent || agent.ws !== ws) return;
    console.log(`[AGENT] Disconnected: ${boundDeviceId}`);
    for (const viewerWs of agent.viewers) {
      sendJson(viewerWs, { type: 'disconnected', deviceId: boundDeviceId, reason: 'Device disconnected' });
      const vState = viewers.get(viewerWs);
      if (vState) vState.deviceId = null;
    }
    agents.delete(boundDeviceId);
    broadcastDeviceList();
  });

  ws.on('error', () => {});
}

function handleViewerConnection(ws, req) {
  const id = `V${viewerSeq++}`;
  ws.isAlive = true;
  viewers.set(ws, { deviceId: null, id });
  console.log(`[VIEWER] Connected: ${id} from ${req.socket.remoteAddress}`);

  sendJson(ws, { type: 'devices', list: serializeDevices() });

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (data, isBinary) => {
    if (isBinary) return;
    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch {
      return;
    }

    const vState = viewers.get(ws);
    if (!vState) return;

    if (msg.type === 'connect') {
      const targetId = String(msg.deviceId || '').trim();
      const agent = agents.get(targetId);
      if (!agent || agent.ws.readyState !== WebSocket.OPEN) {
        sendJson(ws, { type: 'error', message: 'Device is offline or not found.' });
        return;
      }

      if (agent.pin && agent.pin.length > 0 && msg.pin !== agent.pin) {
        sendJson(ws, { type: 'error', code: 'PIN_REQUIRED', message: 'Device PIN is required or invalid.' });
        return;
      }

      detachViewer(ws);
      vState.deviceId = targetId;
      agent.viewers.add(ws);

      sendJson(ws, {
        type: 'connected',
        deviceId: targetId,
        name: agent.info.name,
        model: agent.info.model,
        manufacturer: agent.info.manufacturer,
        width: agent.info.width,
        height: agent.info.height,
        accessibilityReady: agent.info.accessibilityReady,
        screenReady: agent.info.screenReady,
      });

      if (agent.videoInfo) {
        sendJson(ws, agent.videoInfo);
      }

      if (agent.viewers.size === 1) {
        sendJson(agent.ws, {
          type: 'start_stream',
          maxSize: msg.maxSize || 960,
          bitrate: msg.bitrate || 2500000,
          fps: msg.fps || 30,
        });
      } else {
        if (agent.spsPps) {
          ws.send(agent.spsPps, { binary: true });
        }
        sendJson(agent.ws, { type: 'request_keyframe' });
      }

      broadcastDeviceList();
      return;
    }

    if (msg.type === 'disconnect') {
      detachViewer(ws);
      return;
    }

    if (msg.type === 'ping') {
      sendJson(ws, { type: 'pong', ts: msg.ts });
      if (vState.deviceId) {
        const agent = agents.get(vState.deviceId);
        if (agent) sendJson(agent.ws, { type: 'ping', ts: msg.ts });
      }
      return;
    }

    if (!vState.deviceId) return;
    const agent = agents.get(vState.deviceId);
    if (!agent || agent.ws.readyState !== WebSocket.OPEN) return;

    if (msg.type === 'input' || msg.type === 'stream_config' || msg.type === 'request_keyframe') {
      sendJson(agent.ws, msg);
    }
  });

  ws.on('close', () => {
    detachViewer(ws);
    viewers.delete(ws);
    console.log(`[VIEWER] Disconnected: ${id}`);
  });

  ws.on('error', () => {});
}

// Keep-alive ping every 15s (keeps connections alive through NAT / Cloudflare / 4G)
setInterval(() => {
  for (const agent of agents.values()) {
    if (!agent.ws.isAlive) {
      agent.ws.terminate();
      continue;
    }
    agent.ws.isAlive = false;
    try { agent.ws.ping(); } catch {}
  }
  for (const ws of viewers.keys()) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
}, 15000);

server.listen(PORT, '0.0.0.0', () => {
  console.log(`\n🚀 oziDesk Relay & PC Control Server running at http://localhost:${PORT}`);
  console.log(`   Agent WebSocket : ws://0.0.0.0:${PORT}/ws/agent`);
  console.log(`   Viewer WebSocket: ws://0.0.0.0:${PORT}/ws/viewer\n`);
});
