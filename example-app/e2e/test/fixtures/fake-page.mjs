// A stand-in for the WebView's DevTools endpoint, enough of it for android-camerax.mjs to get past
// its start-up: the list of pages over HTTP, and one WebSocket on which Runtime.enable and
// Runtime.evaluate are answered - the harness is "there", the backdrop is "drawn". What the run
// asks of the device after that (a screenshot) is answered by the simulated adb with something
// that is no picture, and the run ends the way a run that fails ends: through its clean-up. That
// is what the tests using this are about - what a real run of the real runner writes to which
// device before and after that point. No WebSocket library: the handshake and the two frame
// directions the client uses are written out here.
//
// A test that needs more of a page - one that answers the plugin calls of a case - passes `answer`:
// it is asked first, and what it returns is the value unless it returns undefined
// (fixtures/fake-app.mjs). `dropConnections()` closes the sockets the way an app that dies does;
// the endpoint stays, so that a run which starts the app again finds a page.
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';

const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

/** What the page "evaluates" an expression of the runner to. */
function valueOf(expression) {
  if (expression.includes('__cameraPreviewHarness ? ')) {
    return 1;
  }
  if (expression.includes('data-testid="backdrop"')) {
    return expression.includes('!== true');
  }
  if (expression.includes('.environment(')) {
    return { devicePixelRatio: 2.75, platform: 'android' };
  }
  if (expression.includes('window.innerWidth')) {
    return { width: 393, height: 698 };
  }
  return null;
}

function frame(text) {
  const payload = Buffer.from(text, 'utf8');
  const head = payload.length < 126 ? Buffer.from([0x81, payload.length]) : Buffer.from([0x81, 126, payload.length >> 8, payload.length & 0xff]);
  return Buffer.concat([head, payload]);
}

/**
 * @param {{ answer?: (expression: string) => unknown }} [options]
 * @returns {Promise<{ port: number, evaluated: string[], connections: () => number, dropConnections: () => void, close: () => Promise<void> }>}
 *   listening on a free local port; `evaluated` are the expressions it was asked to evaluate,
 *   `connections()` how many sockets were opened so far
 */
export function startFakePage({ answer = () => undefined } = {}) {
  const evaluated = [];
  let opened = 0;
  const sockets = new Set();
  const server = createServer((request, response) => {
    const { port } = server.address();
    response.setHeader('content-type', 'application/json');
    response.end(JSON.stringify([{ type: 'page', url: 'http://localhost/', webSocketDebuggerUrl: `ws://127.0.0.1:${port}/devtools/page/1` }]));
  });
  server.on('upgrade', (request, socket) => {
    sockets.add(socket);
    opened += 1;
    socket.on('close', () => sockets.delete(socket));
    socket.on('error', () => sockets.delete(socket));
    const accept = createHash('sha1').update(`${request.headers['sec-websocket-key']}${GUID}`).digest('base64');
    socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
    let pending = Buffer.alloc(0);
    socket.on('data', (chunk) => {
      pending = Buffer.concat([pending, chunk]);
      for (;;) {
        if (pending.length < 2) {
          return;
        }
        const opcode = pending[0] & 0x0f;
        let length = pending[1] & 0x7f;
        let offset = 2;
        if (length === 126) {
          if (pending.length < 4) {
            return;
          }
          length = pending.readUInt16BE(2);
          offset = 4;
        } else if (length === 127) {
          if (pending.length < 10) {
            return;
          }
          length = Number(pending.readBigUInt64BE(2));
          offset = 10;
        }
        // A client masks what it sends.
        if (pending.length < offset + 4 + length) {
          return;
        }
        const mask = pending.subarray(offset, offset + 4);
        const payload = Buffer.from(pending.subarray(offset + 4, offset + 4 + length));
        pending = pending.subarray(offset + 4 + length);
        for (let index = 0; index < payload.length; index++) {
          payload[index] ^= mask[index % 4];
        }
        if (opcode === 8) {
          socket.end();
          return;
        }
        if (opcode !== 1) {
          continue;
        }
        const message = JSON.parse(payload.toString('utf8'));
        if (message.method === 'Runtime.evaluate') {
          evaluated.push(message.params.expression);
          const own = answer(message.params.expression);
          socket.write(frame(JSON.stringify({ id: message.id, result: { result: { type: 'object', value: own === undefined ? valueOf(message.params.expression) : own } } })));
        } else {
          socket.write(frame(JSON.stringify({ id: message.id, result: {} })));
        }
      }
    });
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({
        port: server.address().port,
        evaluated,
        connections: () => opened,
        dropConnections: () => sockets.forEach((socket) => socket.destroy()),
        close: () =>
          new Promise((closed) => {
            sockets.forEach((socket) => socket.destroy());
            server.close(() => closed());
          }),
      });
    });
  });
}
