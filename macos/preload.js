const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('mirrorLink', {
  getPairingQr: () => ipcRenderer.invoke('get-pairing-qr'),
  sendControl: (cmd) => ipcRenderer.invoke('send-control', cmd),
  requestCast: (start) => ipcRenderer.invoke('request-cast', start),
  sendFile: (filePath) => ipcRenderer.invoke('send-file', filePath),
  onPhoneStatus: (cb) => ipcRenderer.on('phone-status', (_, d) => cb(d)),
  onPhoneInfo: (cb) => ipcRenderer.on('phone-info', (_, d) => cb(d)),
  onScreenFrame: (cb) => ipcRenderer.on('screen-frame', (_, d) => cb(d)),
  onCastState: (cb) => ipcRenderer.on('cast-state', (_, d) => cb(d)),
  onNotification: (cb) => ipcRenderer.on('phone-notification', (_, d) => cb(d)),
  onBattery: (cb) => ipcRenderer.on('phone-battery', (_, d) => cb(d)),
  onClipboard: (cb) => ipcRenderer.on('phone-clipboard', (_, d) => cb(d)),
  onFileStatus: (cb) => ipcRenderer.on('file-status', (_, d) => cb(d))
});
