(() => {
  const term = new Terminal({
    fontFamily: 'Menlo, Monaco, "Courier New", monospace',
    fontSize: 13,
    lineHeight: 1.2,
    cursorBlink: true,
    theme: {
      background: '#1e1e1e', foreground: '#d4d4d4', cursor: '#d4d4d4',
      black: '#1e1e1e', red: '#cd3131', green: '#0dbc79', yellow: '#e5e510',
      blue: '#2472c8', magenta: '#bc3fbc', cyan: '#11a8cd', white: '#e5e5e5'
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
