const { app, BrowserWindow, ipcMain, Notification, clipboard, dialog } = require('electron');
const path = require('path');
const fs = require('fs');
const os = require('os');
const dgram = require('dgram');
const WebSocket = require('ws');
const QRCode = require('qrcode');

const WS_PORT = 8765;
const UDP_PORT = 8766;

let win = null;
let wss = null;
let udpServer = null;
let phoneSocket = null;
let lastClipboard = '';
let clipboardTimer = null;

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
        const b64 = raw.toString('base64');
        sendToUI('screen-frame', `data:image/jpeg;base64,${b64}`);
        return;
      }

      try {
        const msg = JSON.parse(raw.toString());
        if (msg.type === 'hello') {
          sendToUI('phone-info', {
            model: msg.model || 'Android Phone',
            controlEnabled: Boolean(msg.controlEnabled)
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
        } else if (msg.type === 'cast_state') {
          sendToUI('cast-state', { casting: Boolean(msg.casting) });
        }
      } catch (_) {}
    });

    ws.on('close', () => {
      if (phoneSocket === ws) phoneSocket = null;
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
  win = new BrowserWindow({
    width: 480,
    height: 820,
    minWidth: 420,
    minHeight: 700,
    titleBarStyle: 'hiddenInset',
    trafficLightPosition: { x: 18, y: 18 },
    transparent: process.platform === 'darwin',
    vibrancy: 'under-window',
    visualEffectState: 'active',
    backgroundColor: '#00000000',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js')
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

ipcMain.handle('send-control', (_, cmd) => {
  return sendToPhone({ type: 'control', ...cmd });
});

ipcMain.handle('request-cast', (_, start) => {
  return sendToPhone({ type: start ? 'start_cast_request' : 'stop_cast_request' });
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
  startBridgeServer();
  startUdpDiscovery();
  createWindow();
});

app.on('window-all-closed', () => {
  if (clipboardTimer) clearInterval(clipboardTimer);
  if (udpServer) udpServer.close();
  if (wss) wss.close();
  if (process.platform !== 'darwin') app.quit();
});
