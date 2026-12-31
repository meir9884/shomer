import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";

const read = f => readFileSync(new URL("../app/src/main/assets/web/" + f, import.meta.url), "utf8");
const win = {};
new Function("window", "document", read("diary.js"))(win, undefined);
const D = win.shomerDiary, T = 1798000000000, MIN = 60000;

test("diary tells who locked, in words, and skips signal readings", () => {
  const l = D.build([
    {t: T, event: "auto_lock", source: "phone", ok: true},
    {t: T - MIN, event: "phone_near", source: "phone", ok: true},
    {t: T - 5 * MIN, event: "control", source: "telegram", detail: "המזגן כובה", ok: true},
  ], [], 5);
  assert.deepEqual(l.map(x => x.text), ["הרכב ננעל", "המזגן כובה"]);
  assert.equal(l[0].by, "אוטומטית, לפי הטלפון");
});

test("a failed lock is never told as a lock", () => {
  const l = D.build([{t: T, event: "auto_lock", source: "phone", ok: false}], [], 5);
  assert.equal(l[0].text, "הנעילה לא הצליחה");
  assert.equal(l[0].hot, true);
});

test("a burst of motion clips is one line that opens the newest", () => {
  const ev = [0, 1, 2].map(i => ({name: "e" + i + "_p.mp4", t: T - i * MIN, storage: "sd"}));
  const l = D.build([], ev.concat({name: "old_p.mp4", t: T - 90 * MIN, storage: "sd"}), 5);
  assert.deepEqual(l.map(x => x.n), [3, 1]);
  assert.equal(l[0].clip.name, "e0_p.mp4");
});

test("the strip says guarding only when the guard really runs", () => {
  const s = (state, sentry = true) => ({vehicle: {on: false, power: "OFF", gear: "P"}, recorder: {sentry, sentryState: state}});
  assert.deepEqual(D.strip(s("שומר"), T - 125 * MIN, T), {text: "שומר על הרכב", sub: "2:05 שע׳"});
  assert.equal(D.strip(s("נעצר: סוללה 9%"), T, T).text, "השמירה נעצרה");
  assert.equal(D.strip(s("מתחיל…"), T, T).text, "הרכב חונה");
  assert.equal(D.strip(s("כבוי", false), T, T).sub, "השמירה כבויה");
  assert.equal(D.strip({vehicle: {on: false, power: "UNKNOWN"}}, 0, T).bad, true);
  assert.equal(D.strip(null, 0, T).bad, true);
  const off = {vehicle: {on: false, power: "OFF"}, recorder: {cameras: "off", sentry: true, sentryState: "כבוי: המצלמות כבויות ב-Shomer"}};
  assert.deepEqual(D.strip(off, T, T), {text: "הרכב חונה", sub: "המצלמות כבויות ב-Shomer"});
  assert.equal(D.strip({vehicle: {on: true, gear: "D"}, recorder: {cameras: "off"}}, 0, T).sub, "המצלמות כבויות ב-Shomer");
});

test("the font and the diary are served offline", () => {
  const sw = read("sw.js");
  assert.match(sw, /\/diary\.js/);
  assert.match(sw, /\/font\/fredoka\.ttf/);
  assert.doesNotMatch(read("app.css"), /heebo/i);
});
