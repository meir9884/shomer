import test from "node:test";
import assert from "node:assert/strict";
import { acceptMac, hashPin, checkPin, resetNonces, sign } from "../src/security.mjs";
import { encodeServer, decode, acceptKey } from "../src/ws.mjs";

test("PIN hashes with PBKDF2 and rejects a wrong code", () => {
  const stored = hashPin("4821", 2_000);
  assert.equal(checkPin(stored, "4821"), true);
  assert.equal(checkPin(stored, "0000"), false);
});

test("car MAC is single-use and time-bounded", () => {
  resetNonces();
  const token = Buffer.from("a".repeat(32));
  const ts = Date.now();
  const nonce = "n".repeat(16);
  const mac = sign(token, "shomer", ts, nonce);
  assert.equal(acceptMac(token, "shomer", ts, nonce, mac, ts), true);
  assert.equal(acceptMac(token, "shomer", ts, nonce, mac, ts), false);
  resetNonces();
  assert.equal(acceptMac(token, "shomer", ts - 120_000, nonce, mac, ts), false);
});

test("websocket accept key matches the RFC sample", () => {
  assert.equal(acceptKey("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
});

test("server frames round-trip", () => {
  const frame = encodeServer(1, "שלום");
  const msg = decode(frame);
  assert.equal(msg.opcode, 1);
  assert.equal(msg.data.toString("utf8"), "שלום");
});
