"""Fits our own guide-line generator to BYD's lines (carried into the raw image by lensfit.py).

Ground frame: X backward from the camera's foot point (m), Y to the car's left, Z up.
Step 1 (steering straight): BYD's lengthwise lines are four parallel lines on the road, so back-projecting
  their pixels to the ground fixes the camera's pitch/yaw/roll and, with the car's 1.89 m width, its height.
Step 2 (steering turned): with the camera fixed, the steering ratio is what bends the arcs.
While reversing the car turns about C = (-overhang, R), R = wheelbase / tan(steer / ratio).
"""
import json, sys
import numpy as np
from scipy.optimize import least_squares
import cv2

D = sys.argv[1]
import os
CAM = os.environ.get("CAM", "rear")
RAW = json.load(open(f"{D}/lens_{CAM}.json"))["raw"]
L, OH, W_OUT = 2.765, 1.0, 1.89
# ground -> camera nominal. Rear: X = backward, image right = car's left (raw tile, not mirrored).
# Front: X = forward, image right = car's right.
B = np.array([[0, 1, 0], [0, 0, -1], [1, 0, 0]], float) if CAM == "rear" else np.array([[0, -1, 0], [0, 0, -1], [1, 0, 0]], float)

def rot(pitch, yaw, roll):
    R = lambda v: cv2.Rodrigues(np.array(v, float))[0]
    return R([pitch, 0, 0]) @ R([0, yaw, 0]) @ R([0, 0, roll]) @ B

def kb_project(v, f, cx, cy, k1, k2):
    v = v / np.linalg.norm(v, axis=1, keepdims=True)
    th = np.arccos(np.clip(v[:, 2], -1, 1)); phi = np.arctan2(v[:, 1], v[:, 0])
    rd = th * (1 + k1 * th**2 + k2 * th**4)
    return np.stack([f * rd * np.cos(phi) + cx, f * rd * np.sin(phi) + cy], 1)

def kb_unproject(p, f, cx, cy, k1, k2):
    x = (p[:, 0] - cx) / f; y = (p[:, 1] - cy) / f
    rd = np.hypot(x, y); th = rd.copy()
    for _ in range(10):
        th -= (th * (1 + k1 * th**2 + k2 * th**4) - rd) / (1 + 3 * k1 * th**2 + 5 * k2 * th**4)
    phi = np.arctan2(y, x); s = np.sin(th)
    return np.stack([s * np.cos(phi), s * np.sin(phi), np.cos(th)], 1)

def to_ground(px, h, pitch, yaw, roll):
    """Image pixels -> ground (X, Y); rays not hitting the ground ahead get NaN."""
    rays = kb_unproject(px, *RAW) @ rot(pitch, yaw, roll)  # camera -> ground (R^T)
    t = h / -rays[:, 2]
    g = rays[:, :2] * t[:, None]
    g[(rays[:, 2] >= -1e-3) | (t > 30)] = np.nan
    return g

def to_image(g, h, pitch, yaw, roll):
    P = np.stack([g[:, 0], g[:, 1], np.full(len(g), -h)], 1)
    return kb_project(P @ rot(pitch, yaw, roll).T, *RAW)

YMAX = 820 if CAM == "front" else 700
data = json.load(open(f"{D}/byd_lines_raw.json"))
straight = min(data.values(), key=lambda e: abs(e["angle"]))
lengthwise = np.array(straight["yellow"] + straight["green"]); lengthwise = lengthwise[lengthwise[:, 1] < YMAX]
red = np.array(straight["red"]); red = red[red[:, 1] < YMAX]

# ---- step 1: camera pose from the straight lines (h = 1 here, rescaled at the end) ----
PAIRS = 3 if CAM == "front" else 2
YMAX = 820 if CAM == "front" else 700   # below this the picture shows our own bumper   # BYD draws three lines a side in front, two at the rear

def res1(q):
    pitch, yaw, roll, y0 = q[:4]; ws = q[4:]
    g = to_ground(lengthwise, 1.0, pitch, yaw, roll)
    Y = g[:, 1] - y0
    d = np.min(np.abs(Y[:, None] - np.concatenate([ws, -ws])[None]), 1)
    return np.nan_to_num(d, nan=1.0) / (np.nan_to_num(g[:, 0], nan=1.0) * 0.1 + 0.3)

best = None
for pitch0 in np.radians([15, 25, 35, 45]):
  for scale in (0.8, 1.2, 1.7, 2.4):
    for yaw0 in (-0.05, 0.05):
        r = least_squares(res1, [pitch0, yaw0, 0, 0] + [scale * f for f in (1, 0.9, 0.78)][:PAIRS], loss="soft_l1", f_scale=0.05, max_nfev=2000)
        c = np.median(np.abs(r.fun))
        if best is None or c < best[0]: best = (c, r.x)
pitch, yaw, roll, y0 = best[1][:4]
ws = sorted(np.abs(best[1][4:]), reverse=True)
h = (W_OUT / 2) / ws[0]  # outer lines are the car's width
widths = [2 * w * h for w in ws]; w_in = widths[1]; ylat = y0 * h
print("line widths (m):", [round(w, 3) for w in widths])
g = to_ground(red, h, pitch, yaw, roll)
cross = g[np.abs(g[:, 1] - ylat) < W_OUT / 2 - 0.15]
d0 = float(np.nanmedian(cross[:, 0]))
gl = to_ground(lengthwise, h, pitch, yaw, roll)
d3 = float(np.nanpercentile(gl[:, 0], 99))
print(f"camera height {h:.3f} m, pitch {np.degrees(pitch):.1f}°, yaw {np.degrees(yaw):.1f}°, roll {np.degrees(roll):.1f}°, lateral {ylat:+.3f} m")
print(f"inner width {w_in:.3f} m, red cross at {d0:.2f} m, lines end at {d3:.2f} m")
# colour sections along the outer lines
for name in ("red", "yellow", "green"):
    pts = np.array(straight[name]).reshape(-1, 2); pts = pts[pts[:, 1] < YMAX]
    if len(pts) == 0: continue
    gg = to_ground(pts, h, pitch, yaw, roll)
    outer = gg[np.abs(np.abs(gg[:, 1] - ylat) - W_OUT / 2) < 0.08]
    if len(outer): print(f"  outer {name}: {np.nanpercentile(outer[:,0],3):.2f} .. {np.nanpercentile(outer[:,0],97):.2f} m")

# ---- step 2: steering ratio from the turned pictures ----
MODE = sys.argv[2] if len(sys.argv) > 2 else "bumper"

def arc(y, steer, ratio, s0, s1, n=80, OH=OH):
    if MODE == "axle":
        return arc_axle(y, steer, ratio, s0, s1, n, OH)
    s = np.linspace(s0, s1, n)
    delta = np.radians(steer / ratio)
    if abs(delta) < 1e-4: return np.stack([s, np.full_like(s, y)], 1)
    R = L / np.tan(delta); C = np.array([-OH, R])
    r = np.hypot(OH, y - R); phi0 = np.arctan2(y - R, OH)
    phi = phi0 - np.sign(y - R) * s / r
    return C + r * np.stack([np.cos(phi), np.sin(phi)], 1)

def arc_axle(y, steer, ratio, s0, s1, n, OH):
    """Path of the rear-axle point at offset y (a wheel track), shown where it is d0..d3 behind."""
    s = np.linspace(0, OH + s1, n * 2)
    delta = np.radians(steer / ratio)
    if abs(delta) < 1e-4:
        p = np.stack([s - OH, np.full_like(s, y)], 1)
    else:
        R = L / np.tan(delta); C = np.array([-OH, R]); r = abs(y - R)
        phi0 = np.arctan2(y - R, 0.0)
        phi = phi0 - np.sign(y - R) * s / r
        p = C + r * np.stack([np.cos(phi), np.sin(phi)], 1)
    q = p[p[:, 0] >= s0]
    return q if len(q) > 1 else p[-2:]

def arc_front(y, steer, ratio, s0, s1, n, OH):
    """Driving forward: the front-axle point at offset y (OH behind the camera) turns about the ICR on
    the rear axle line, a wheelbase further back. Shown where it is d0..d3 ahead of the camera."""
    delta = np.radians(steer / ratio)
    s = np.linspace(0, OH + s1 + 1.0, n * 2)
    if abs(delta) < 1e-4:
        p = np.stack([s - OH, np.full_like(s, y)], 1)
    else:
        R = L / np.tan(delta); C = np.array([-OH - L, R])
        r = np.hypot(L, y - R); phi0 = np.arctan2(y - R, L)
        phi = phi0 + np.sign(y - R) * s / r
        p = C + r * np.stack([np.cos(phi), np.sin(phi)], 1)
    q = p[(p[:, 0] >= s0) & (np.cumsum(np.r_[0, np.linalg.norm(np.diff(p, axis=0), axis=1)]) <= OH + s1 + 0.3)]
    return q if len(q) > 1 else p[-2:]

OFFSETS = [s * w / 2 for w in widths for s in (1, -1)]

def curves(steer, ratio, oh=OH):
    if CAM == "front":
        return np.concatenate([arc_front(y + ylat, steer, ratio, d0, d3, 80, oh) for y in OFFSETS])
    return np.concatenate([arc(y + ylat, steer, ratio, d0, d3, OH=oh) for y in OFFSETS])

turned = [e for e in data.values() if abs(e["angle"]) > 100]
def res2(q):
    out = []
    for e in turned:
        px = np.array(e["yellow"] + e["green"]); px = px[px[:, 1] < YMAX]
        m = to_image(curves(e["angle"], q[0], q[1]), h, pitch, yaw, roll)
        d = np.min(np.linalg.norm(px[:, None, :] - m[None, ::2, :], axis=2), 1)
        out.append(d)
    return np.concatenate(out)
best2 = None
for r0 in (-20, -14, -10, 10, 14, 20):
    for oh0 in (0.6, 1.0, 1.6, 2.4):
        r = least_squares(res2, [r0, oh0], loss="soft_l1", f_scale=3, bounds=([-40, 0.0], [40, 4.0]))
        c = np.median(r.fun)
        if best2 is None or c < best2[0]: best2 = (c, r.x[0], r.x[1])
ratio, OH = best2[1], best2[2]
print(f"axle {OH:.2f} m ahead of the camera")
print(f"steering ratio {ratio:.2f}  (max wheel angle {500/abs(ratio):.1f}°), turned-line median error {best2[0]:.2f}px")
e1 = np.abs(res1(np.array(best[1]))); print(f"straight-line fit: median {np.median(e1):.4f}")

json.dump(dict(widths=widths, h=h, pitch=pitch, yaw=yaw, roll=roll, ylat=ylat, w_out=W_OUT, w_in=w_in, d0=d0, d3=d3,
               ratio=ratio, wheelbase=L, overhang=OH, lens=RAW), open(f"{D}/guides_{CAM}.json", "w"), indent=1)
for shot, e in data.items():
    img = cv2.imread(f"{D}/raw_{shot}.png")
    for name, col in (("red", (0, 0, 255)), ("yellow", (0, 255, 255)), ("green", (0, 255, 0))):
        for x, y in e[name]: cv2.circle(img, (int(x), int(y)), 2, col, -1)
    for x, y in to_image(curves(e["angle"], ratio, OH), h, pitch, yaw, roll): cv2.circle(img, (int(x), int(y)), 2, (255, 0, 255), -1)
    cv2.imwrite(f"{D}/guide_{shot}.png", img)
