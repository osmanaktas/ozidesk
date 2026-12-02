(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);

  const serverBadge = $('serverBadge');
  const deviceListEl = $('deviceList');
  const deviceCountEl = $('deviceCount');
  const quickDeviceId = $('quickDeviceId');
  const quickPin = $('quickPin');
  const quickConnectBtn = $('quickConnectBtn');

  const activeDeviceName = $('activeDeviceName');
  const statsLatency = $('statsLatency');
  const statsFps = $('statsFps');
  const statsRes = $('statsRes');
  const qualitySelect = $('qualitySelect');
  const btnKeyframe = $('btnKeyframe');
  const btnFullscreen = $('btnFullscreen');
  const btnDisconnect = $('btnDisconnect');
  const permBanner = $('permBanner');

  const canvasStage = $('canvasStage');
  const idleOverlay = $('idleOverlay');
  const screenWrapper = $('screenWrapper');
  const videoCanvas = $('videoCanvas');
  const ctx = videoCanvas.getContext('2d', { alpha: false, desynchronized: true });
  const touchRipple = $('touchRipple');
  const textInputBar = $('textInputBar');
  const sendTextBtn = $('sendTextBtn');
  const toastEl = $('toast');

  const QUALITY_PRESETS = {
    low: { maxSize: 720, bitrate: 1500000, fps: 30 },
    balanced: { maxSize: 960, bitrate: 2500000, fps: 30 },
    high: { maxSize: 1280, bitrate: 5000000, fps: 60 },
  };

  let ws = null;
  let devices = [];
  let connectedDeviceId = null;

  // WebCodecs H.264 decoder state
  let decoder = null;
  let cachedSpsPps = null;
  let waitingForKeyframe = true;
  let currentCodec = 'avc1.42E01F';
  let frameCount = 0;
  let lastFpsTick = performance.now();

  // Pointer / gesture state
  let isPointerDown = false;
  let downTime = 0;
  let downPos = { x: 0, y: 0 };
  let lastMoveSend = 0;
  let movedFar = false;

  let toastTimer = null;
  function showToast(msg) {
    toastEl.textContent = msg;
    toastEl.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.add('hidden'), 3200);
  }

  function wsUrl() {
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${proto}//${location.host}/ws/viewer`;
  }

  function sendJson(obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
    }
  }

  // Extract H.264 avc1.PPCCLL codec string from Annex-B SPS NAL unit
  function parseCodecFromSps(buf) {
    for (let i = 0; i < buf.length - 7; i++) {
      let startCodeLen = 0;
      if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 1) startCodeLen = 3;
      else if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 0 && buf[i + 3] === 1) startCodeLen = 4;
      if (startCodeLen > 0) {
        const nalIdx = i + startCodeLen;
        const nalType = buf[nalIdx] & 0x1f;
        if (nalType === 7 && nalIdx + 3 < buf.length) {
          const p = buf[nalIdx + 1].toString(16).padStart(2, '0');
          const c = buf[nalIdx + 2].toString(16).padStart(2, '0');
          const l = buf[nalIdx + 3].toString(16).padStart(2, '0');
          return `avc1.${p}${c}${l}`;
        }
      }
    }
    return 'avc1.42E01F';
  }

  function resetDecoder(codecString) {
    if (decoder) {
      try { decoder.close(); } catch {}
      decoder = null;
    }
    if (typeof VideoDecoder === 'undefined') {
      showToast('Your browser does not support WebCodecs. Please use Chrome or Edge.');
      return;
    }

    currentCodec = codecString || currentCodec;
    waitingForKeyframe = true;

    decoder = new VideoDecoder({
      output: (frame) => {
        if (videoCanvas.width !== frame.displayWidth || videoCanvas.height !== frame.displayHeight) {
          videoCanvas.width = frame.displayWidth;
          videoCanvas.height = frame.displayHeight;
          statsRes.textContent = `${frame.displayWidth}×${frame.displayHeight}`;
        }
        ctx.drawImage(frame, 0, 0, videoCanvas.width, videoCanvas.height);
        frame.close();

        frameCount++;
        const now = performance.now();
        if (now - lastFpsTick >= 1000) {
          const fps = Math.round((frameCount * 1000) / (now - lastFpsTick));
          statsFps.textContent = `${fps} FPS`;
          frameCount = 0;
          lastFpsTick = now;
        }
      },
      error: (err) => {
        console.warn('VideoDecoder error, requesting keyframe:', err);
        waitingForKeyframe = true;
        sendJson({ type: 'request_keyframe' });
      },
    });

    decoder.configure({
      codec: currentCodec,
      optimizeForLatency: true,
      hardwareAcceleration: 'prefer-hardware',
    });
  }

  function handleBinaryVideoFrame(arrayBuffer) {
    const bytes = new Uint8Array(arrayBuffer);
    if (bytes.length < 2) return;

    const packetType = bytes[0];

    // 0x01 = SPS/PPS codec config
    if (packetType === 0x01) {
      cachedSpsPps = bytes.slice(1);
      const detectedCodec = parseCodecFromSps(cachedSpsPps);
      resetDecoder(detectedCodec);
      return;
    }

    if (packetType !== 0x02 && packetType !== 0x03) return;
    if (bytes.length < 10) return;

    const isKey = packetType === 0x02;
    if (!decoder || decoder.state === 'closed') {
      resetDecoder(currentCodec);
    }

    if (waitingForKeyframe && !isKey) {
      return;
    }

    // Read 64-bit big-endian timestamp (microseconds)
    const view = new DataView(arrayBuffer);
    const hi = view.getUint32(1, false);
    const lo = view.getUint32(5, false);
    const timestamp = hi * 4294967296 + lo;

    const nalPayload = bytes.subarray(9);
    let chunkData = nalPayload;

    // Prepend Annex-B SPS/PPS to every IDR keyframe so WebCodecs can recover instantly
    if (isKey && cachedSpsPps && cachedSpsPps.length > 0) {
      const combined = new Uint8Array(cachedSpsPps.length + nalPayload.length);
      combined.set(cachedSpsPps, 0);
      combined.set(nalPayload, cachedSpsPps.length);
      chunkData = combined;
      waitingForKeyframe = false;
    } else if (isKey) {
      waitingForKeyframe = false;
    }

    // Drop delta frames if decoder queue builds up (>4 frames) to keep latency ultra-low
    if (!isKey && decoder.decodeQueueSize > 4) {
      return;
    }

    try {
      const chunk = new EncodedVideoChunk({
        type: isKey ? 'key' : 'delta',
        timestamp,
        data: chunkData,
      });
      decoder.decode(chunk);
    } catch (e) {
      console.warn('Decode failed:', e);
      waitingForKeyframe = true;
      sendJson({ type: 'request_keyframe' });
    }
  }

  function renderDeviceList() {
    deviceCountEl.textContent = String(devices.length);
    if (devices.length === 0) {
      deviceListEl.innerHTML = `
        <div class="empty-state">
          <div class="empty-icon">📱</div>
          <p>No devices connected yet.</p>
          <small>Launch the oziDesk app on your Android device and it will appear here automatically.</small>
        </div>`;
      return;
    }

    deviceListEl.innerHTML = '';
    for (const dev of devices) {
      const card = document.createElement('div');
      card.className = 'device-card' + (dev.deviceId === connectedDeviceId ? ' active' : '');
      const bat = dev.battery >= 0 ? `🔋 ${dev.battery}%` : '';
      const accTag = dev.accessibilityReady
        ? '<span class="tag ok">Control Ready</span>'
        : '<span class="tag warn">Accessibility Off</span>';
      const scrTag = dev.screenReady
        ? '<span class="tag ok">Screen Ready</span>'
        : '<span class="tag warn">Screen Permission Needed</span>';

      card.innerHTML = `
        <div class="device-card-top">
          <div class="device-name">${escapeHtml(dev.name)}</div>
          <span class="tag">${bat || 'Android ' + escapeHtml(dev.androidVersion)}</span>
        </div>
        <div class="device-id">${escapeHtml(dev.deviceId)} ${dev.requiresPin ? '🔒' : ''}</div>
        <div class="device-meta">
          ${accTag}
          ${scrTag}
        </div>
      `;
      card.addEventListener('click', () => connectToDevice(dev.deviceId));
      deviceListEl.appendChild(card);
    }
  }

  function escapeHtml(str) {
    return String(str || '').replace(/[&<>"']/g, (m) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
    }[m]));
  }

  function connectToDevice(deviceId, pinOverride) {
    if (!deviceId) return;
    const preset = QUALITY_PRESETS[qualitySelect.value] || QUALITY_PRESETS.balanced;
    sendJson({
      type: 'connect',
      deviceId: deviceId.trim(),
      pin: pinOverride ?? quickPin.value.trim(),
      ...preset,
    });
  }

  function disconnectSession(notifyServer = true) {
    if (notifyServer && connectedDeviceId) {
      sendJson({ type: 'disconnect' });
    }
    connectedDeviceId = null;
    cachedSpsPps = null;
    if (decoder) {
      try { decoder.close(); } catch {}
      decoder = null;
    }
    activeDeviceName.textContent = 'No Device Selected';
    statsFps.textContent = '0 FPS';
    statsRes.textContent = '--×--';
    statsLatency.textContent = '-- ms';
    btnDisconnect.disabled = true;
    idleOverlay.classList.remove('hidden');
    screenWrapper.classList.add('hidden');
    permBanner.classList.add('hidden');
    renderDeviceList();
  }

  function updatePermissionBanner(info) {
    const warnings = [];
    if (info.screenReady === false) {
      warnings.push('Screen capture permission is not granted yet (tap "Start Automatic Access" in the app).');
    }
    if (info.accessibilityReady === false) {
      warnings.push('Enable oziDesk Accessibility Service on the device for mouse & keyboard control.');
    }
    if (warnings.length > 0) {
      permBanner.textContent = '⚠️ ' + warnings.join(' • ');
      permBanner.classList.remove('hidden');
    } else {
      permBanner.classList.add('hidden');
    }
  }

  // Normalized canvas coordinates (0.0 .. 1.0)
  function getNormCoords(e) {
    const rect = videoCanvas.getBoundingClientRect();
    const x = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
    const y = Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height));
    return { x, y, px: e.clientX - rect.left, py: e.clientY - rect.top };
  }

  function showRipple(px, py) {
    touchRipple.style.left = `${px}px`;
    touchRipple.style.top = `${py}px`;
    touchRipple.classList.add('show');
    setTimeout(() => touchRipple.classList.remove('show'), 180);
  }

  // Mouse Events on Canvas
  videoCanvas.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    if (!connectedDeviceId) return;
    sendJson({ type: 'input', action: 'system', cmd: 'back' });
  });

  videoCanvas.addEventListener('pointerdown', (e) => {
    if (!connectedDeviceId) return;
    if (document.activeElement && document.activeElement !== canvasStage) {
      document.activeElement.blur?.();
    }
    canvasStage.focus();

    // Middle click -> Home
    if (e.button === 1) {
      e.preventDefault();
      sendJson({ type: 'input', action: 'system', cmd: 'home' });
      return;
    }
    if (e.button !== 0) return;

    e.preventDefault();
    videoCanvas.setPointerCapture(e.pointerId);
    const pos = getNormCoords(e);
    isPointerDown = true;
    downTime = performance.now();
    downPos = pos;
    movedFar = false;
    showRipple(pos.px, pos.py);

    sendJson({ type: 'input', action: 'touch_down', x: pos.x, y: pos.y });
  });

  videoCanvas.addEventListener('pointermove', (e) => {
    if (!isPointerDown || !connectedDeviceId) return;
    const pos = getNormCoords(e);
    const dist = Math.hypot(pos.x - downPos.x, pos.y - downPos.y);
    if (!movedFar) {
      // Ignore tiny mouse jitter so holding still triggers Android/Termux long-press reliably
      if (dist <= 0.005) return;
      movedFar = true;
    }

    const now = performance.now();
    if (now - lastMoveSend < 16) return; // ~60Hz cap
    lastMoveSend = now;

    sendJson({ type: 'input', action: 'touch_move', x: pos.x, y: pos.y });
  });

  function finishPointer(e) {
    if (!isPointerDown) return;
    isPointerDown = false;
    const pos = movedFar && e ? getNormCoords(e) : downPos;
    const duration = Math.round(performance.now() - downTime);
    sendJson({
      type: 'input',
      action: 'touch_up',
      x: pos.x,
      y: pos.y,
      x1: downPos.x,
      y1: downPos.y,
      durationMs: duration,
      isTap: !movedFar && duration < 350,
    });
  }

  videoCanvas.addEventListener('pointerup', finishPointer);
  videoCanvas.addEventListener('pointercancel', finishPointer);
  videoCanvas.addEventListener('lostpointercapture', () => finishPointer(null));
  window.addEventListener('blur', () => finishPointer(null));

  // Mouse wheel -> Smooth scroll gesture
  let wheelCooldown = 0;
  videoCanvas.addEventListener('wheel', (e) => {
    if (!connectedDeviceId) return;
    e.preventDefault();
    const now = performance.now();
    if (now - wheelCooldown < 90) return;
    wheelCooldown = now;

    const pos = getNormCoords(e);
    const dy = e.deltaY > 0 ? -0.18 : 0.18;
    const dx = Math.abs(e.deltaX) > 5 ? (e.deltaX > 0 ? -0.15 : 0.15) : 0;
    sendJson({ type: 'input', action: 'scroll', x: pos.x, y: pos.y, dx, dy });
  }, { passive: false });

  // Direct Keyboard Input when stage is focused
  window.addEventListener('keydown', (e) => {
    if (!connectedDeviceId) return;
    const tag = document.activeElement?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;

    if (e.ctrlKey && !e.altKey && !e.metaKey) {
      const k = e.key.toLowerCase();
      if (k === 'v') {
        e.preventDefault();
        navigator.clipboard?.readText().then((txt) => {
          if (txt) sendJson({ type: 'input', action: 'text', text: txt });
        }).catch(() => {});
        return;
      }
      if (/^[a-z]$/.test(k)) {
        e.preventDefault();
        sendJson({ type: 'input', action: 'ctrl_key', key: k });
        return;
      }
    }

    const specialKeys = [
      'Enter', 'Backspace', 'Delete', 'Tab', 'Escape',
      'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight',
      'Home', 'End', 'PageUp', 'PageDown',
    ];
    if (specialKeys.includes(e.key)) {
      e.preventDefault();
      sendJson({ type: 'input', action: 'key', key: e.key });
      return;
    }

    if (e.key.length === 1 && !e.ctrlKey && !e.metaKey && !e.altKey) {
      e.preventDefault();
      sendJson({ type: 'input', action: 'text', text: e.key });
    }
  });

  // Navigation bar buttons
  document.querySelectorAll('[data-sys]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (!connectedDeviceId) return;
      sendJson({ type: 'input', action: 'system', cmd: btn.dataset.sys });
      canvasStage.focus();
    });
  });

  // Quick text bar
  function sendQuickText() {
    if (!connectedDeviceId) return;
    const txt = textInputBar.value;
    if (!txt) return;
    sendJson({ type: 'input', action: 'text', text: txt });
    textInputBar.value = '';
    canvasStage.focus();
  }
  sendTextBtn.addEventListener('click', sendQuickText);
  textInputBar.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      sendQuickText();
    }
  });

  quickConnectBtn.addEventListener('click', () => connectToDevice(quickDeviceId.value));
  quickDeviceId.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') connectToDevice(quickDeviceId.value);
  });

  qualitySelect.addEventListener('change', () => {
    if (!connectedDeviceId) return;
    const preset = QUALITY_PRESETS[qualitySelect.value];
    if (preset) sendJson({ type: 'stream_config', ...preset });
  });

  btnKeyframe.addEventListener('click', () => {
    if (!connectedDeviceId) return;
    waitingForKeyframe = true;
    sendJson({ type: 'request_keyframe' });
  });

  btnFullscreen.addEventListener('click', () => {
    if (!document.fullscreenElement) {
      canvasStage.requestFullscreen?.();
    } else {
      document.exitFullscreen?.();
    }
  });

  btnDisconnect.addEventListener('click', () => disconnectSession(true));

  // WebSocket Connection with Auto-Reconnect
  function connectWs() {
    ws = new WebSocket(wsUrl());
    ws.binaryType = 'arraybuffer';

    ws.onopen = () => {
      serverBadge.className = 'status-pill online';
      serverBadge.innerHTML = '<span class="dot"></span> Server Online';
    };

    ws.onmessage = (ev) => {
      if (ev.data instanceof ArrayBuffer) {
        handleBinaryVideoFrame(ev.data);
        return;
      }
      let msg;
      try { msg = JSON.parse(ev.data); } catch { return; }

      if (msg.type === 'devices') {
        devices = msg.list || [];
        renderDeviceList();

        // Auto-connect if ?device=ID in URL
        const paramId = new URLSearchParams(location.search).get('device');
        if (paramId && !connectedDeviceId && devices.some((d) => d.deviceId === paramId)) {
          connectToDevice(paramId);
        }
      } else if (msg.type === 'connected') {
        connectedDeviceId = msg.deviceId;
        activeDeviceName.textContent = `${msg.name} (${msg.deviceId})`;
        btnDisconnect.disabled = false;
        idleOverlay.classList.add('hidden');
        screenWrapper.classList.remove('hidden');
        updatePermissionBanner(msg);
        renderDeviceList();
        canvasStage.focus();
      } else if (msg.type === 'device_status') {
        if (msg.deviceId === connectedDeviceId) {
          updatePermissionBanner(msg);
        }
      } else if (msg.type === 'disconnected') {
        showToast(msg.reason || 'Disconnected');
        disconnectSession(false);
      } else if (msg.type === 'agent_pong') {
        const rtt = Math.max(1, Math.round(Date.now() - msg.ts));
        statsLatency.textContent = `${rtt} ms`;
      } else if (msg.type === 'error') {
        showToast(msg.message || 'An error occurred');
      }
    };

    ws.onclose = () => {
      serverBadge.className = 'status-pill offline';
      serverBadge.innerHTML = '<span class="dot"></span> Reconnecting...';
      disconnectSession(false);
      setTimeout(connectWs, 1800);
    };

    ws.onerror = () => {};
  }

  // Latency ping every 2.5s
  setInterval(() => {
    if (ws && ws.readyState === WebSocket.OPEN && connectedDeviceId) {
      sendJson({ type: 'ping', ts: Date.now() });
    }
  }, 2500);

  connectWs();
})();
