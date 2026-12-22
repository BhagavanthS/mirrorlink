const { app, BrowserWindow, ipcMain, Notification, clipboard, dialog, desktopCapturer, shell, nativeImage } = require('electron');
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
let wss = null;
let udpServer = null;
let phoneSocket = null;
let lastClipboard = '';
let clipboardTimer = null;
let inputHelper = null;
let screenOffProc = null;
let phoneOnWifi = false;
let phoneWirelessDebug = false;
const SCRCPY_BIN = fs.existsSync('/opt/homebrew/bin/scrcpy') ? '/opt/homebrew/bin/scrcpy' : 'scrcpy';
const ADB_BIN = fs.existsSync('/opt/homebrew/bin/adb') ? '/opt/homebrew/bin/adb' : 'adb';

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
  wss = new WebSocket.Server({ port: WS_PORT, host: '0.0.0.0', maxPayload: 50 * 1024 * 1024 });

  wss.on('connection', (ws) => {
    phoneSocket = ws;
    sendToUI('phone-status', { connected: true });

    ws.on('message', (raw, isBinary) => {
      if (isBinary) {
        if (raw.length > 1 && raw[0] === 0x02) {
          sendToUI('phone-audio', raw.subarray(1).toString('base64'));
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
        } else if (msg.type === 'notification') {
          const title = msg.app ? `${msg.app}: ${msg.title || ''}` : (msg.title || 'Phone');
          if (Notification.isSupported()) {
            new Notification({ title, body: msg.text || '' }).show();
          }
          sendToUI('phone-notification', msg);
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
        phoneOnWifi = false;
        phoneWirelessDebug = false;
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
    minWidth: 420,
    minHeight: 680,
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
  if (!phoneSocket || phoneSocket.readyState !== WebSocket.OPEN) {
    return { ok: false, output: 'Connect your phone first' };
  }
  try {
    const name = path.basename(target);
    const data = fs.readFileSync(target).toString('base64');
    phoneSocket.send(JSON.stringify({ type: 'file', name, data }));
    return { ok: true, output: `Sending ${name}...` };
  } catch (err) {
    return { ok: false, output: err.message };
  }
});

app.whenReady().then(() => {
  startInputHelper();
  startBridgeServer();
  startUdpDiscovery();
  createWindow();
});

app.on('window-all-closed', () => {
  if (clipboardTimer) clearInterval(clipboardTimer);
  stopHeadlessScreenOff();
  if (inputHelper) inputHelper.kill();
  if (udpServer) udpServer.close();
  if (wss) wss.close();
  if (process.platform !== 'darwin') app.quit();
});
