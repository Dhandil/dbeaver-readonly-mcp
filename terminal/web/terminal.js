(() => {
  const term = new Terminal({
    fontFamily: 'Menlo, Monaco, "Courier New", monospace',
    fontSize: 13,
    lineHeight: 1.2,
    cursorBlink: true,
    minimumContrastRatio: 4.5,
    theme: {
      background: '#ffffff', foreground: '#192638',
      cursor: '#195eae', cursorAccent: '#ffffff',
      selectionBackground: '#cce3ff', selectionForeground: '#10243d',
      selectionInactiveBackground: '#e2eaf4',
      black: '#192638', red: '#b42318', green: '#13734b', yellow: '#885400',
      blue: '#195eae', magenta: '#853e98', cyan: '#006972', white: '#e5e9ef',
      brightBlack: '#586777', brightRed: '#ce2c23', brightGreen: '#087d4d',
      brightYellow: '#966000', brightBlue: '#1269c2', brightMagenta: '#9a39af',
      brightCyan: '#007681', brightWhite: '#ffffff'
    }
  });
  const fit = new FitAddon.FitAddon();
  term.loadAddon(fit);
  term.open(document.getElementById('screen'));
  fit.fit();

  const token = new URLSearchParams(location.search).get('token') || '';
  history.replaceState(null, '', '/');
  const encoder = new TextEncoder();
  const ws = new WebSocket(`ws://${location.host}/ws?token=${encodeURIComponent(token)}`);
  ws.binaryType = 'arraybuffer';

  function sendSize() {
    if (ws.readyState !== 1) return;
    ws.send(JSON.stringify({ type: 'resize', cols: term.cols, rows: term.rows }));
  }

  ws.onopen = () => { sendSize(); term.focus(); };
  ws.onmessage = event => term.write(new Uint8Array(event.data));
  ws.onclose = () => term.write('\r\n\x1b[31m[终端已关闭，请关闭视图后重新打开]\x1b[0m\r\n');
  ws.onerror = () => term.write('\r\n\x1b[31m[连接失败]\x1b[0m\r\n');

  term.onData(data => {
    if (ws.readyState === 1) ws.send(encoder.encode(data));
  });

  new ResizeObserver(() => { fit.fit(); sendSize(); }).observe(document.getElementById('screen'));
  window.addEventListener('focus', () => term.focus());
  window.addEventListener('pagehide', () => ws.close());
})();
