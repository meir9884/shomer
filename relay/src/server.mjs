import { createServer } from "node:http";
import { randomBytes } from "node:crypto";
import { readFileSync, writeFileSync, mkdirSync, existsSync } from "node:fs";
import { dirname, join, extname } from "node:path";
import { fileURLToPath } from "node:url";
import { acceptMac, CSP } from "./security.mjs";
import { writeUpgrade, decode, encodeServer } from "./ws.mjs";

const TYPES = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
  ".svg": "image/svg+xml", ".png": "image/png", ".json": "application/json; charset=utf-8",
  ".webmanifest": "application/manifest+json", ".ttf": "font/ttf",
};

export function start(opts = {}) {
  const web = opts.web || join(dirname(fileURLToPath(import.meta.url)), "../../app/src/main/assets/web");
  const data = opts.data || join(dirname(fileURLToPath(import.meta.url)), "../data");
  mkdirSync(data, { recursive: true, mode: 0o700 });
  const token = loadToken(data, opts.deviceToken);
  let car = null;
  const pending = new Map();

  const server = createServer((req, res) => {
    try { route(req, res); }
    catch { send(res, 500, { error: "שגיאה פנימית" }); }
  });

  server.on("upgrade", (req, socket) => {
    const url = new URL(req.url, "http://relay");
    if (!req.headers["sec-websocket-key"]) { socket.destroy(); return; }
    if (url.pathname === "/ws/car") {
      writeUpgrade(socket, req.headers["sec-websocket-key"]);
      attachCar(socket);
      return;
    }
    socket.destroy();
  });

  function attachCar(socket) {
    let acc = Buffer.alloc(0);
    let authed = false;
    socket.on("data", (chunk) => {
      acc = Buffer.concat([acc, chunk]);
      while (true) {
        const msg = decode(acc);
        if (!msg) break;
        acc = acc.subarray(msg.used);
        if (msg.opcode === 8) { socket.end(); return; }
        if (msg.opcode === 9) { socket.write(encodeServer(10, msg.data)); continue; }
        if (msg.opcode !== 1) continue;
        let j;
        try { j = JSON.parse(msg.data.toString("utf8")); } catch { continue; }
        if (!authed) {
          if (j.op !== "hello" || !acceptMac(token, j.device, j.ts, j.nonce, j.mac)) {
            socket.end();
            return;
          }
          authed = true;
          car = socket;
          continue;
        }
        if (j.op === "res" && pending.has(j.id)) {
          pending.get(j.id)(j);
          pending.delete(j.id);
        }
      }
    });
    socket.on("close", () => { if (car === socket) car = null; });
    socket.on("error", () => { if (car === socket) car = null; });
  }

  function route(req, res) {
    const url = new URL(req.url, "http://relay");
    if (req.method === "GET" && !url.pathname.startsWith("/api/") && url.pathname !== "/ws/car") {
      return file(res, web, url.pathname);
    }
    if (!car) return send(res, 503, { error: "הרכב לא מחובר לריליי" });
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const id = randomBytes(8).toString("hex");
      const body = Buffer.concat(chunks);
      const headers = {};
      for (const [k, v] of Object.entries(req.headers)) if (typeof v === "string") headers[k] = v;
      const timer = setTimeout(() => {
        pending.delete(id);
        send(res, 504, { error: "הרכב לא ענה" });
      }, 15_000);
      pending.set(id, (j) => {
        clearTimeout(timer);
        const buf = j.body ? Buffer.from(j.body, "base64") : Buffer.alloc(0);
        res.writeHead(j.status || 502, {
          "Content-Type": j.type || "application/octet-stream",
          "Content-Security-Policy": CSP,
          "X-Content-Type-Options": "nosniff",
          "Cache-Control": "no-store",
        });
        res.end(buf);
      });
      car.write(encodeServer(1, JSON.stringify({
        op: "req", id, method: req.method, path: url.pathname + url.search, headers,
        body: body.length ? body.toString("base64") : "",
      })));
    });
  }

  function file(res, root, path) {
    const name = path === "/" ? "index.html" : path.replace(/^\//, "");
    if (!/^(?:font\/)?[a-z0-9_.-]+\.(html|js|css|svg|json|png|webmanifest|ttf)$/.test(name)) {
      return send(res, 404, { error: "לא נמצא" });
    }
    const f = join(root, name);
    if (!existsSync(f)) return send(res, 404, { error: "לא נמצא" });
    const buf = readFileSync(f);
    res.writeHead(200, { "Content-Type": TYPES[extname(name)] || "application/octet-stream", "Content-Security-Policy": CSP });
    res.end(buf);
  }

  function send(res, status, obj) {
    const buf = Buffer.from(JSON.stringify(obj));
    res.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Content-Security-Policy": CSP });
    res.end(buf);
  }

  const port = opts.port ?? Number(process.env.SHOMER_RELAY_PORT || 8787);
  server.listen(port, opts.host || "0.0.0.0");
  return { server, token, close: () => server.close() };
}

function loadToken(data, given) {
  if (given) return Buffer.from(String(given));
  const f = join(data, "device.token");
  if (existsSync(f)) return Buffer.from(readFileSync(f, "utf8").trim(), "hex");
  const t = randomBytes(32);
  writeFileSync(f, t.toString("hex"), { mode: 0o600 });
  return t;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) start();
