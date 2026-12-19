import { pbkdf2Sync, randomBytes, timingSafeEqual, createHmac } from "node:crypto";

export const CSP = [
  "default-src 'self'",
  "script-src 'self'",
  "style-src 'self' 'unsafe-inline'",
  "font-src 'self'",
  "img-src 'self' blob: data:",
  "media-src 'self' blob:",
  "connect-src 'self'",
  "worker-src 'self'",
  "frame-ancestors 'none'",
].join("; ");

export function hashPin(pin, iterations = 100_000) {
  const salt = randomBytes(16);
  const hash = pbkdf2Sync(pin, salt, iterations, 32, "sha256");
  return `pbkdf2:${salt.toString("hex")}:${hash.toString("hex")}:${iterations}`;
}

export function checkPin(stored, pin) {
  const parts = String(stored).split(":");
  if (parts[0] !== "pbkdf2" || parts.length !== 4) return false;
  const iterations = Number(parts[3]);
  if (!Number.isInteger(iterations) || iterations < 1000 || iterations > 2_000_000) return false;
  let got;
  try { got = pbkdf2Sync(pin, Buffer.from(parts[1], "hex"), iterations, 32, "sha256"); }
  catch { return false; }
  const expect = Buffer.from(parts[2], "hex");
  if (got.length !== expect.length) return false;
  return timingSafeEqual(got, expect);
}

export function sign(token, device, ts, nonce) {
  return createHmac("sha256", token).update(`${ts}.${nonce}.${device}`).digest("hex");
}

const seen = new Map();

export function acceptMac(token, device, ts, nonce, given, now = Date.now()) {
  if (!token || !token.length || String(nonce).length < 16) return false;
  if (Math.abs(now - Number(ts)) > 60_000) return false;
  if (seen.has(nonce)) return false;
  const expect = sign(token, device, ts, nonce);
  const a = Buffer.from(expect);
  const b = Buffer.from(String(given).toLowerCase());
  if (a.length !== b.length) return false;
  const ok = timingSafeEqual(a, b);
  if (ok) {
    seen.set(nonce, now);
    for (const [k, t] of seen) if (now - t > 120_000) seen.delete(k);
  }
  return ok;
}

export function resetNonces() {
  seen.clear();
}

export function limiter(now = () => Date.now()) {
  let fails = 0, lockedUntil = 0;
  return {
    mayTry: () => now() >= lockedUntil,
    waitSeconds: () => Math.max(0, Math.ceil((lockedUntil - now()) / 1000)),
    record(ok) {
      if (ok) { fails = 0; lockedUntil = 0; return; }
      fails++;
      if (fails >= 5) lockedUntil = now() + Math.min(3_600_000, 30_000 * 2 ** Math.min(7, fails - 5));
    },
  };
}
