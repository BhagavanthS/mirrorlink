const { app, BrowserWindow, ipcMain, Notification, clipboard, dialog, desktopCapturer, shell, nativeImage, Tray, Menu } = require('electron');
const path = require('path');
const fs = require('fs');
const os = require('os');
const dgram = require('dgram');
const { execFile, spawn } = require('child_process');
const WebSocket = require('ws');
const QRCode = require('qrcode');

const WS_PORT = 8765;
const UDP_PORT = 8766;
const RECEIVED_DIR = path.join(os.homedir(), 'Downloads', 'MirrorLink');
const ICON_PATH = path.join(__dirname, 'icon.png');

let win = null;
let tray = null;
let wss = null;
let udpServer = null;
let phoneSocket = null;
let lastClipboard = '';
let clipboardTimer = null;
let inputHelper = null;
let screenOffProc = null;
let phoneOnWifi = false;
let phoneWirelessDebug = false;
let phoneConnected = false;
let phoneCasting = false;
let lastLiveActivity = null;
let isAlwaysOnTop = false;
const SCRCPY_BIN = fs.existsSync('/opt/homebrew/bin/scrcpy') ? '/opt/homebrew/bin/scrcpy' : 'scrcpy';
const ADB_BIN = fs.existsSync('/opt/homebrew/bin/adb') ? '/opt/homebrew/bin/adb' : 'adb';

const WINDOW_PRESETS = {
  small: { width: 390, height: 700 },
  medium: { width: 500, height: 850 },
  large: { width: 620, height: 1000 }
};

function applyWindowPreset(preset) {
  if (!win || win.isDestroyed()) return false;
  const size = WINDOW_PRESETS[preset] || WINDOW_PRESETS.medium;
  if (win.isFullScreen()) win.setFullScreen(false);
  win.setSize(size.width, size.height, true);
  return true;
}

function toggleAlwaysOnTopState() {
  if (!win || win.isDestroyed()) return false;
  isAlwaysOnTop = !win.isAlwaysOnTop();
  win.setAlwaysOnTop(isAlwaysOnTop, 'floating');
  sendToUI('always-on-top-changed', { on: isAlwaysOnTop });
  updateTrayMenu();
  return isAlwaysOnTop;
}

function updateTrayMenu() {
  if (!tray) return;
  const statusLabel = phoneConnected ? (phoneCasting ? 'Phone: Mirroring Live' : 'Phone: Connected') : 'Phone: Offline';
  const template = [
    { label: statusLabel, enabled: false }
  ];
  if (lastLiveActivity && lastLiveActivity.title) {
    const laText = `${lastLiveActivity.app ? lastLiveActivity.app + ': ' : ''}${lastLiveActivity.title}`.slice(0, 42);
    template.push({
      label: `● ${laText}`,
      click: () => {
        if (win && !win.isDestroyed()) { win.show(); win.focus(); }
        sendToUI('focus-tab', 'mirror');
        if (lastLiveActivity.package) {
          sendToPhone({ type: 'control', action: 'open_app', package: lastLiveActivity.package });
        }
      }
    });
  }
  template.push(
    { type: 'separator' },
    {
      label: 'Show MirrorLink',
      click: () => { if (win && !win.isDestroyed()) { win.show(); win.focus(); } }
    },
    {
      label: phoneCasting ? 'Stop Mirroring' : 'Start Mirroring',
      enabled: phoneConnected,
      click: () => sendToPhone({ type: phoneCasting ? 'stop_cast_request' : 'start_cast_request' })
    },
    {
      label: 'Always on Top',
      type: 'checkbox',
      checked: isAlwaysOnTop,
      click: () => toggleAlwaysOnTopState()
    },
    {
      label: 'Window Size',
      submenu: [
        { label: 'Smaller (⌘-)', click: () => applyWindowPreset('small') },
        { label: 'Actual Size (⌘0)', click: () => applyWindowPreset('medium') },
        { label: 'Larger (⌘=)', click: () => applyWindowPreset('large') }
      ]
    },
    { type: 'separator' },
    { label: 'Home (⌘1)', enabled: phoneConnected, click: () => sendToPhone({ type: 'control', action: 'home' }) },
    { label: 'App Switcher (⌘2)', enabled: phoneConnected, click: () => sendToPhone({ type: 'control', action: 'recents' }) },
    { label: 'Search (⌘3)', enabled: phoneConnected, click: () => sendToPhone({ type: 'control', action: 'search' }) },
    { label: 'Notifications (⌘N)', enabled: phoneConnected, click: () => sendToPhone({ type: 'control', action: 'notifications' }) },
    {
      label: 'Send Clipboard to Phone',
      enabled: phoneConnected,
      click: () => {
        const text = clipboard.readText();
        if (text) {
          lastClipboard = text;
          sendToPhone({ type: 'clipboard', text });
        }
      }
    },
    { type: 'separator' },
    { label: 'Open Received Folder', click: () => shell.openPath(ensureReceivedDir()) },
    { type: 'separator' },
    { label: 'Quit MirrorLink', click: () => app.quit() }
  );
  tray.setContextMenu(Menu.buildFromTemplate(template));
  if (process.platform === 'darwin') {
    const pill = lastLiveActivity && lastLiveActivity.title
      ? ` ${lastLiveActivity.title.slice(0, 14)}`
      : '';
    try { tray.setTitle(pill); } catch (_) {}
  }
}

function createTray() {
  try {
    const icon = fs.existsSync(ICON_PATH)
      ? nativeImage.createFromPath(ICON_PATH).resize({ width: 18, height: 18 })
      : nativeImage.createEmpty();
    tray = new Tray(icon);
    tray.setToolTip('MirrorLink');
    tray.on('click', () => {
      if (!win || win.isDestroyed()) return;
      if (win.isVisible()) win.focus();
      else win.show();
    });
    updateTrayMenu();
  } catch (err) {
    console.error('[tray]', err.message);
  }
}

function stopHeadlessScreenOff() {
  if (screenOffProc) {
    try { screenOffProc.kill('SIGTERM'); } catch (_) {}
    screenOffProc = null;
  }
}

function startHeadlessScreenOff() {
  if (!phoneOnWifi || !phoneWirelessDebug || screenOffProc) return;
  execFile(ADB_BIN, ['devices'], (err, stdout) => {
    if (err || !stdout) return;
    const hasDevice = stdout.split('\n').some((line) => /\tdevice$/.test(line.trim()));
    if (!hasDevice || screenOffProc) return;
    try {
      const proc = spawn(SCRCPY_BIN, [
        '--no-video',
        '--no-audio',
        '--no-window',
        '--turn-screen-off',
        '--stay-awake'
      ], { stdio: 'ignore' });
      screenOffProc = proc;
      proc.on('error', () => { if (screenOffProc === proc) screenOffProc = null; });
      proc.on('exit', () => { if (screenOffProc === proc) screenOffProc = null; });
    } catch (_) {
      screenOffProc = null;
    }
  });
}

function ensureReceivedDir() {
  if (!fs.existsSync(RECEIVED_DIR)) {
    fs.mkdirSync(RECEIVED_DIR, { recursive: true });
  }
  return RECEIVED_DIR;
}

function uniqueDestPath(dir, rawName) {
  const safeName = path.basename(rawName || 'file').replace(/[\\/:*?"<>|]/g, '_');
  const ext = path.extname(safeName);
  const base = path.basename(safeName, ext);
  let candidate = path.join(dir, safeName);
  let counter = 1;
  while (fs.existsSync(candidate)) {
    candidate = path.join(dir, `${base} (${counter})${ext}`);
    counter++;
  }
  return candidate;
}

let inputHelperRetryAt = 0;

function getInputHelperScriptPath() {
  const rawPath = path.join(__dirname, 'mac_input.py');
  return rawPath.includes('app.asar') && !rawPath.includes('app.asar.unpacked')
    ? rawPath.replace('app.asar', 'app.asar.unpacked')
    : rawPath;
}

function startInputHelper() {
  if (inputHelper) return;
  const now = Date.now();
  if (now < inputHelperRetryAt) return;

  const scriptPath = getInputHelperScriptPath();
  if (!fs.existsSync(scriptPath)) {
    console.error('[mac_input missing]', scriptPath);
    inputHelperRetryAt = now + 5000;
    return;
  }

  try {
    const proc = spawn('/usr/bin/python3', [scriptPath], {
      stdio: ['pipe', 'ignore', 'pipe']
    });
    inputHelper = proc;
    proc.on('error', (err) => {
      console.error('[mac_input spawn error]', err.message);
      if (inputHelper === proc) inputHelper = null;
      inputHelperRetryAt = Date.now() + 2000;
    });
    proc.stdin.on('error', (err) => {
      if (err && err.code !== 'EPIPE') {
        console.error('[mac_input stdin error]', err.message);
      }
      if (inputHelper === proc) inputHelper = null;
      inputHelperRetryAt = Date.now() + 1000;
    });
    proc.stderr.on('data', (chunk) => {
      console.error('[mac_input]', chunk.toString().trim());
    });
    proc.on('exit', () => {
      if (inputHelper === proc) inputHelper = null;
      inputHelperRetryAt = Date.now() + 1000;
    });
  } catch (err) {
    console.error('[mac_input spawn failed]', err.message);
    inputHelperRetryAt = Date.now() + 2000;
  }
}

function sendPointerCmd(cmd) {
  if (!inputHelper || !inputHelper.stdin || inputHelper.stdin.destroyed || !inputHelper.stdin.writable) {
    startInputHelper();
  }
  const proc = inputHelper;
  if (!proc || !proc.stdin || proc.stdin.destroyed || !proc.stdin.writable) return;
  try {
    proc.stdin.write(JSON.stringify(cmd) + '\n', (err) => {
      if (err && inputHelper === proc) {
        inputHelper = null;
        inputHelperRetryAt = Date.now() + 1000;
      }
    });
  } catch (_) {
    if (inputHelper === proc) inputHelper = null;
    inputHelperRetryAt = Date.now() + 1000;
  }
}

function getLocalIp() {
  const nets = os.networkInterfaces();
  const preferred = ['en0', 'en1', 'wlan0'];
  for (const name of preferred) {
    if (!nets[name]) continue;
    for (const net of nets[name]) {
      if (net.family === 'IPv4' && !net.internal) return net.address;
    }
  }
  for (const name of Object.keys(nets)) {
    for (const net of nets[name]) {
      if (net.family === 'IPv4' && !net.internal) return net.address;
    }
  }
  return '127.0.0.1';
}

function sendToUI(channel, payload) {
  if (win && !win.isDestroyed()) {
    win.webContents.send(channel, payload);
  }
}

function sendToPhone(obj) {
  if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
    phoneSocket.send(JSON.stringify(obj));
    return true;
  }
  return false;
}

function runOsascript(script) {
  execFile('/usr/bin/osascript', ['-e', script], (err, _, stderr) => {
    if (err) {
      console.error('[osascript]', stderr || err.message);
    }
  });
}

function handleMacControl(msg) {
  switch (msg.action) {
    case 'vol_up':
      runOsascript('set volume output volume ((output volume of (get volume settings)) + 8)');
      break;
    case 'vol_down':
      runOsascript('set volume output volume ((output volume of (get volume settings)) - 8)');
      break;
    case 'mute':
      runOsascript('set volume output muted (not (output muted of (get volume settings)))');
      break;
    case 'play_pause':
      runOsascript('tell application "System Events" to key code 49');
      break;
    case 'lock':
      execFile('/usr/bin/pmset', ['displaysleepnow'], () => {});
      break;
    case 'key':
      if (msg.key === 'enter') runOsascript('tell application "System Events" to key code 36');
      else if (msg.key === 'backspace') runOsascript('tell application "System Events" to key code 51');
      else if (msg.key === 'escape') runOsascript('tell application "System Events" to key code 53');
      else if (msg.key === 'left') runOsascript('tell application "System Events" to key code 123');
      else if (msg.key === 'right') runOsascript('tell application "System Events" to key code 124');
      else if (msg.key === 'up') runOsascript('tell application "System Events" to key code 126');
      else if (msg.key === 'down') runOsascript('tell application "System Events" to key code 125');
      break;
    case 'text':
      if (typeof msg.text === 'string' && msg.text.length) {
        const escaped = msg.text.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
        runOsascript(`tell application "System Events" to keystroke "${escaped}"`);
      }
      break;
    case 'move':
      sendPointerCmd({ action: 'move', dx: Math.round(msg.dx || 0), dy: Math.round(msg.dy || 0) });
      break;
    case 'down':
      sendPointerCmd({ action: 'down' });
      break;
    case 'up':
      sendPointerCmd({ action: 'up' });
      break;
    case 'click':
      sendPointerCmd({ action: 'click', button: msg.button || (msg.right ? 'right' : 'left') });
      break;
    case 'scroll':
      sendPointerCmd({ action: 'scroll', dy: Math.round(msg.dy || 0), dx: Math.round(msg.dx || 0) });
      break;
    case 'gesture':
      if (msg.name === 'mission_control') runOsascript('tell application "System Events" to key code 126 using control down');
      else if (msg.name === 'app_expose') runOsascript('tell application "System Events" to key code 125 using control down');
      else if (msg.name === 'space_left') runOsascript('tell application "System Events" to key code 123 using control down');
      else if (msg.name === 'space_right') runOsascript('tell application "System Events" to key code 124 using control down');
      else if (msg.name === 'show_desktop') runOsascript('tell application "System Events" to key code 103');
      break;
    case 'start_mac_cast':
      sendToUI('mac-cast-command', { start: true });
      break;
    case 'stop_mac_cast':
      sendToUI('mac-cast-command', { start: false });
      break;
  }
}

function startUdpDiscovery() {
  udpServer = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  udpServer.on('message', (msg, rinfo) => {
    if (msg.toString().trim() === 'MIRRORLINK_DISCOVER') {
      const reply = JSON.stringify({
        type: 'mirrorlink_offer',
        name: os.hostname(),
        ip: getLocalIp(),
        port: WS_PORT
      });
      udpServer.send(Buffer.from(reply), rinfo.port, rinfo.address);
    }
  });
  udpServer.on('error', () => {});
  udpServer.bind(UDP_PORT, '0.0.0.0');
}

function startBridgeServer() {
  const incomingFiles = new Map();
  wss = new WebSocket.Server({ port: WS_PORT, host: '0.0.0.0', maxPayload: 0, perMessageDeflate: false });

  wss.on('connection', (ws) => {
    if (phoneSocket && phoneSocket !== ws) {
      try { phoneSocket.terminate(); } catch (_) {}
    }
    phoneSocket = ws;
    phoneConnected = true;
    updateTrayMenu();
    sendToUI('phone-status', { connected: true });

    ws.on('message', (raw, isBinary) => {
      if (isBinary) {
        if (raw.length > 1 && raw[0] === 0x02) {
          sendToUI('phone-audio', raw.subarray(1).toString('base64'));
          return;
        }
        if (raw.length > 2 && raw[0] === 0x04) {
          const idLen = raw[1];
          if (raw.length > 2 + idLen) {
            const id = raw.subarray(2, 2 + idLen).toString('utf8');
            const entry = incomingFiles.get(id);
            if (entry) {
              const chunk = raw.subarray(2 + idLen);
              entry.stream.write(chunk);
              entry.received += chunk.length;
              if (entry.size > 0) {
                const pct = Math.min(99, Math.floor((entry.received * 100) / entry.size));
                if (pct !== entry.lastPct && (pct === 99 || pct - entry.lastPct >= 5)) {
                  entry.lastPct = pct;
                  sendToUI('file-status', { ok: true, output: `Receiving ${entry.name}… ${pct}%` });
                }
              }
            }
          }
          return;
        }
        sendToUI('screen-frame', `data:image/jpeg;base64,${raw.toString('base64')}`);
        return;
      }

      try {
        const msg = JSON.parse(raw.toString());
        if (msg.type === 'hello') {
          phoneOnWifi = Boolean(msg.onWifi);
          phoneWirelessDebug = Boolean(msg.wirelessDebugEnabled);
          sendToUI('phone-info', {
            model: msg.model || 'Android Phone',
            controlEnabled: Boolean(msg.controlEnabled),
            onWifi: phoneOnWifi,
            wirelessDebugEnabled: phoneWirelessDebug
          });
          // Auto-request mirror on launch when paired phone connects
          sendToPhone({ type: 'start_cast_request' });
        } else if (msg.type === 'notification') {
          const title = msg.app ? `${msg.app}: ${msg.title || ''}` : (msg.title || 'Phone');
          if (Notification.isSupported()) {
            const notif = new Notification({ title, body: msg.text || '' });
            notif.on('click', () => {
              if (win && !win.isDestroyed()) {
                win.show();
                win.focus();
              }
              sendToUI('focus-tab', 'mirror');
              if (msg.package) {
                sendToPhone({ type: 'control', action: 'open_app', package: msg.package });
              }
              if (!phoneCasting) {
                sendToPhone({ type: 'start_cast_request' });
              }
            });
            notif.show();
          }
          sendToUI('phone-notification', msg);
        } else if (msg.type === 'live_activity') {
          lastLiveActivity = msg.active ? msg : null;
          updateTrayMenu();
          sendToUI('live-activity', msg);
        } else if (msg.type === 'clipboard' && typeof msg.text === 'string') {
          if (msg.text !== lastClipboard) {
            lastClipboard = msg.text;
            clipboard.writeText(msg.text);
            sendToUI('phone-clipboard', { text: msg.text });
          }
        } else if (msg.type === 'battery') {
          sendToUI('phone-battery', msg);
        } else if (msg.type === 'file_ack') {
          sendToUI('file-status', { ok: true, output: `Saved on phone: ${msg.name}` });
        } else if (msg.type === 'file_start' && msg.id) {
          try {
            const dir = ensureReceivedDir();
            const destPath = uniqueDestPath(dir, msg.name || 'file');
            const stream = fs.createWriteStream(destPath);
            incomingFiles.set(msg.id, {
              id: msg.id,
              name: path.basename(destPath),
              mime: msg.mime || '',
              size: Number(msg.size || 0),
              destPath,
              stream,
              received: 0,
              lastPct: -1
            });
            sendToUI('file-status', { ok: true, output: `Receiving ${path.basename(destPath)}...` });
          } catch (err) {
            sendToPhone({ type: 'file_sent_ack', name: msg.name || 'file', ok: false, error: err.message });
          }
        } else if (msg.type === 'file_end' && msg.id) {
          const entry = incomingFiles.get(msg.id);
          incomingFiles.delete(msg.id);
          if (entry) {
            entry.stream.end(() => {
              if (Notification.isSupported()) {
                new Notification({ title: 'File Received', body: `Saved ${entry.name} to Downloads/MirrorLink` }).show();
              }
              sendToPhone({ type: 'file_sent_ack', name: msg.name || entry.name, savedName: entry.name, ok: true });
              sendToUI('phone-file-received', {
                name: entry.name,
                size: entry.received || entry.size,
                mime: entry.mime,
                savedPath: entry.destPath,
                receivedAt: Date.now()
              });
              sendToUI('file-status', { ok: true, output: `Saved ${entry.name}` });
            });
          }
        } else if (msg.type === 'file_error' && msg.id) {
          const entry = incomingFiles.get(msg.id);
          incomingFiles.delete(msg.id);
          if (entry) {
            try { entry.stream.destroy(); } catch (_) {}
            try { if (fs.existsSync(entry.destPath)) fs.unlinkSync(entry.destPath); } catch (_) {}
            sendToUI('file-status', { ok: false, output: `Failed: ${msg.name || entry.name}` });
          }
        } else if (msg.type === 'file_from_phone' && typeof msg.data === 'string') {
          try {
            const dir = ensureReceivedDir();
            const destPath = uniqueDestPath(dir, msg.name || 'file');
            const buffer = Buffer.from(msg.data, 'base64');
            fs.writeFileSync(destPath, buffer);
            const savedName = path.basename(destPath);
            if (Notification.isSupported()) {
              new Notification({ title: 'File Received', body: `Saved ${savedName} to Downloads/MirrorLink` }).show();
            }
            sendToPhone({ type: 'file_sent_ack', name: msg.name || savedName, savedName, ok: true });
            sendToUI('phone-file-received', {
              name: savedName,
              size: buffer.length,
              mime: msg.mime || '',
              savedPath: destPath,
              receivedAt: Date.now()
            });
          } catch (err) {
            sendToPhone({ type: 'file_sent_ack', name: msg.name || 'file', ok: false, error: err.message });
          }
        } else if (msg.type === 'cast_state') {
          const casting = Boolean(msg.casting);
          phoneCasting = casting;
          updateTrayMenu();
          if (casting && phoneOnWifi && phoneWirelessDebug) startHeadlessScreenOff();
          else if (!casting) stopHeadlessScreenOff();
          sendToUI('cast-state', { casting });
        } else if (msg.type === 'mac_control') {
          handleMacControl(msg);
        }
      } catch (_) {}
    });

    ws.on('close', () => {
      stopHeadlessScreenOff();
      if (phoneSocket === ws) {
        phoneSocket = null;
        phoneConnected = false;
        phoneCasting = false;
        phoneOnWifi = false;
        phoneWirelessDebug = false;
        lastLiveActivity = null;
        updateTrayMenu();
      }
      sendToUI('phone-status', { connected: false });
      sendToUI('cast-state', { casting: false });
    });
  });

  lastClipboard = clipboard.readText();
  clipboardTimer = setInterval(() => {
    const current = clipboard.readText();
    if (current && current !== lastClipboard) {
      lastClipboard = current;
      sendToPhone({ type: 'clipboard', text: current });
    }
  }, 1000);
}

function createWindow() {
  const iconOpt = fs.existsSync(ICON_PATH) ? { icon: ICON_PATH } : {};
  if (process.platform === 'darwin' && app.dock && fs.existsSync(ICON_PATH)) {
    app.dock.setIcon(nativeImage.createFromPath(ICON_PATH));
  }

  win = new BrowserWindow({
    width: 500,
    height: 850,
    minWidth: 380,
    minHeight: 620,
    titleBarStyle: 'hiddenInset',
    trafficLightPosition: { x: 18, y: 18 },
    transparent: process.platform === 'darwin',
    vibrancy: 'under-window',
    visualEffectState: 'active',
    backgroundColor: '#00000000',
    ...iconOpt,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js')
    }
  });
  win.webContents.session.setDisplayMediaRequestHandler(async (request, callback) => {
    try {
      const sources = await desktopCapturer.getSources({ types: ['screen'] });
      if (sources.length) {
        callback({ video: sources[0], audio: 'loopback' });
      } else {
        callback({});
      }
    } catch (_) {
      callback({});
    }
  });
  win.loadFile('index.html');
}

ipcMain.handle('get-pairing-qr', async () => {
  const ip = getLocalIp();
  const payload = `mirrorlink://${ip}:${WS_PORT}`;
  const dataUrl = await QRCode.toDataURL(payload, {
    width: 240,
    margin: 1,
    color: { dark: '#111114', light: '#ffffff' }
  });
  return { ip, port: WS_PORT, host: os.hostname(), payload, dataUrl };
});

ipcMain.handle('get-screen-source', async () => {
  const sources = await desktopCapturer.getSources({ types: ['screen'] });
  return sources.length ? sources[0].id : null;
});

ipcMain.on('mac-audio-chunk', (_, base64) => {
  if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN && typeof base64 === 'string' && base64.length) {
    const pcm = Buffer.from(base64, 'base64');
    const packet = Buffer.allocUnsafe(pcm.length + 1);
    packet[0] = 0x03;
    pcm.copy(packet, 1);
    phoneSocket.send(packet, { binary: true });
  }
});

ipcMain.on('mac-screen-frame', (_, dataUrl) => {
  if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN && typeof dataUrl === 'string') {
    const base64 = dataUrl.split(',')[1];
    if (base64) {
      phoneSocket.send(JSON.stringify({ type: 'mac_frame', data: base64 }));
    }
  }
});

ipcMain.handle('toggle-fullscreen', () => {
  if (!win) return false;
  const next = !win.isFullScreen();
  win.setFullScreen(next);
  return next;
});

ipcMain.handle('set-window-size', (_, preset) => applyWindowPreset(preset));

ipcMain.handle('toggle-always-on-top', () => toggleAlwaysOnTopState());

ipcMain.on('start-drag', (event, filePath) => {
  if (!filePath || !fs.existsSync(filePath)) return;
  try {
    const icon = fs.existsSync(ICON_PATH)
      ? nativeImage.createFromPath(ICON_PATH).resize({ width: 32, height: 32 })
      : nativeImage.createEmpty();
    event.sender.startDrag({ file: filePath, icon });
  } catch (err) {
    console.error('[start-drag]', err.message);
  }
});

ipcMain.handle('send-clipboard-now', () => {
  const text = clipboard.readText();
  if (!text) return { ok: false, output: 'Mac clipboard is empty' };
  if (!phoneSocket || phoneSocket.readyState !== WebSocket.OPEN) {
    return { ok: false, output: 'Connect your phone first' };
  }
  lastClipboard = text;
  sendToPhone({ type: 'clipboard', text });
  return { ok: true, output: `Sent clipboard (${text.length} chars) to phone` };
});

ipcMain.handle('send-control', (_, cmd) => sendToPhone({ type: 'control', ...cmd }));

ipcMain.handle('request-cast', (_, start) => {
  return sendToPhone({ type: start ? 'start_cast_request' : 'stop_cast_request' });
});

ipcMain.handle('set-audio-option', (_, opts) => sendToPhone({ type: 'audio_option', ...opts }));

ipcMain.handle('open-file', (_, filePath) => {
  if (filePath && fs.existsSync(filePath)) return shell.openPath(filePath);
  return '';
});

ipcMain.handle('reveal-file', (_, filePath) => {
  if (filePath && fs.existsSync(filePath)) shell.showItemInFolder(filePath);
});

ipcMain.handle('open-received-folder', () => {
  const dir = ensureReceivedDir();
  return shell.openPath(dir);
});

ipcMain.handle('send-file', async (_, filePath) => {
  let target = filePath;
  if (!target) {
    const res = await dialog.showOpenDialog(win, { properties: ['openFile'] });
    if (res.canceled || !res.filePaths.length) return { ok: false, output: 'Canceled' };
    target = res.filePaths[0];
  }
  const ws = phoneSocket;
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    return { ok: false, output: 'Connect your phone first' };
  }
  try {
    const stat = fs.statSync(target);
    const name = path.basename(target);
    const id = require('crypto').randomBytes(8).toString('hex');
    const idBuf = Buffer.from(id, 'utf8');
    const header = Buffer.allocUnsafe(2 + idBuf.length);
    header[0] = 0x05;
    header[1] = idBuf.length;
    idBuf.copy(header, 2);

    ws.send(JSON.stringify({
      type: 'file_start',
      id,
      name,
      mime: 'application/octet-stream',
      size: stat.size
    }));

    const readStream = fs.createReadStream(target, { highWaterMark: 512 * 1024 });
    let sent = 0;
    let lastPct = -1;
    sendToUI('file-status', { ok: true, output: `Sending ${name}… 0%` });

    (async () => {
      try {
        for await (const chunk of readStream) {
          if (ws.readyState !== WebSocket.OPEN) throw new Error('Phone disconnected');
          while (ws.readyState === WebSocket.OPEN && ws.bufferedAmount > 2 * 1024 * 1024) {
            await new Promise((r) => setTimeout(r, 15));
          }
          const packet = Buffer.concat([header, chunk]);
          ws.send(packet, { binary: true });
          sent += chunk.length;
          if (stat.size > 0) {
            const pct = Math.min(99, Math.floor((sent * 100) / stat.size));
            if (pct !== lastPct && (pct === 99 || pct - lastPct >= 2)) {
              lastPct = pct;
              sendToUI('file-status', { ok: true, output: `Sending ${name}… ${pct}%` });
            }
          }
        }
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'file_end', id, name, size: sent }));
        }
      } catch (err) {
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'file_error', id, name, error: err.message }));
        }
        sendToUI('file-status', { ok: false, output: `Send failed: ${err.message}` });
      }
    })();

    return { ok: true, output: `Sending ${name}…` };
  } catch (err) {
    return { ok: false, output: err.message };
  }
});

app.whenReady().then(() => {
  startInputHelper();
  startBridgeServer();
  startUdpDiscovery();
  createWindow();
  createTray();
});

app.on('window-all-closed', () => {
  if (clipboardTimer) clearInterval(clipboardTimer);
  stopHeadlessScreenOff();
  if (inputHelper) inputHelper.kill();
  if (udpServer) udpServer.close();
  if (wss) wss.close();
  if (process.platform !== 'darwin') app.quit();
});
