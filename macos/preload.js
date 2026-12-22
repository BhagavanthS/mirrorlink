const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('mirrorLink', {
  getPairingQr: () => ipcRenderer.invoke('get-pairing-qr'),
  getScreenSource: () => ipcRenderer.invoke('get-screen-source'),
  sendMacFrame: (dataUrl) => ipcRenderer.send('mac-screen-frame', dataUrl),
  sendMacAudio: (b64) => ipcRenderer.send('mac-audio-chunk', b64),
  toggleFullscreen: () => ipcRenderer.invoke('toggle-fullscreen'),
  sendControl: (cmd) => ipcRenderer.invoke('send-control', cmd),
  requestCast: (start) => ipcRenderer.invoke('request-cast', start),
  setAudioOption: (opts) => ipcRenderer.invoke('set-audio-option', opts),
  sendFile: (filePath) => ipcRenderer.invoke('send-file', filePath),
  openFile: (filePath) => ipcRenderer.invoke('open-file', filePath),
  revealFile: (filePath) => ipcRenderer.invoke('reveal-file', filePath),
  openReceivedFolder: () => ipcRenderer.invoke('open-received-folder'),
  onPhoneStatus: (cb) => ipcRenderer.on('phone-status', (_, d) => cb(d)),
  onPhoneInfo: (cb) => ipcRenderer.on('phone-info', (_, d) => cb(d)),
  onScreenFrame: (cb) => ipcRenderer.on('screen-frame', (_, d) => cb(d)),
  onCastState: (cb) => ipcRenderer.on('cast-state', (_, d) => cb(d)),
  onMacCastCommand: (cb) => ipcRenderer.on('mac-cast-command', (_, d) => cb(d)),
  onNotification: (cb) => ipcRenderer.on('phone-notification', (_, d) => cb(d)),
  onBattery: (cb) => ipcRenderer.on('phone-battery', (_, d) => cb(d)),
  onClipboard: (cb) => ipcRenderer.on('phone-clipboard', (_, d) => cb(d)),
  onFileStatus: (cb) => ipcRenderer.on('file-status', (_, d) => cb(d)),
  onPhoneFileReceived: (cb) => ipcRenderer.on('phone-file-received', (_, d) => cb(d)),
  onPhoneAudio: (cb) => ipcRenderer.on('phone-audio', (_, d) => cb(d))
});
