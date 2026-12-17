"""Fits one physical model to BYD-pane <-> raw-fisheye matches.

Both pictures come from the same lens, so every pixel is a ray from the same centre:
  BYD pane pixel --(BYD virtual camera, Kannala-Brandt)--> ray --(rotation)--> ray --(raw fisheye, KB)--> raw pixel
That holds on feature-poor asphalt too, unlike a free-form warp. Saves the model and carries BYD's
guide-line pixels into the raw image.
"""
import json, sys
import cv2
import numpy as np
from scipy.optimize import least_squares
sys.path.insert(0, sys.argv[0].rsplit('/', 1)[0])
import transfer_common as tc

D = sys.argv[1]
steer = json.load(open(f"{D}/steer.json"))

def kb_unproject(p, f, cx, cy, k1, k2):
    x = (p[:, 0] - cx) / f; y = (p[:, 1] - cy) / f
    rd = np.hypot(x, y)
    th = rd.copy()
    for _ in range(8):  # invert θd = θ(1 + k1θ² + k2θ⁴)
        g = th * (1 + k1 * th**2 + k2 * th**4) - rd
        dg = 1 + 3 * k1 * th**2 + 5 * k2 * th**4
        th = th - g / dg
    phi = np.arctan2(y, x)
    s = np.sin(th)
    return np.stack([s * np.cos(phi), s * np.sin(phi), np.cos(th)], 1)

def kb_project(v, f, cx, cy, k1, k2):
    v = v / np.linalg.norm(v, axis=1, keepdims=True)
    th = np.arccos(np.clip(v[:, 2], -1, 1))
    phi = np.arctan2(v[:, 1], v[:, 0])
    rd = th * (1 + k1 * th**2 + k2 * th**4)
    return np.stack([f * rd * np.cos(phi) + cx, f * rd * np.sin(phi) + cy], 1)

import os
FIX = os.environ.get("FIX_RAW")  # a lens json whose raw f, k1, k2 are kept (same camera model); centre stays free
FIXED = json.load(open(FIX))["raw"] if FIX else None

def unpack(q):
    raw = q[0:5].copy(); byd = q[5:10]; rvec = q[10:13]
    if FIXED is not None:
        raw[0], raw[3], raw[4] = FIXED[0], FIXED[3], FIXED[4]
    return raw, byd, cv2.Rodrigues(rvec)[0]

def model(q, pb):
    raw, byd, R = unpack(q)
    return kb_project(kb_unproject(pb, *byd) @ R.T, *raw)

pb_all, pr_all = [], []
for shot in steer:
    pb, pr = tc.matches(D, shot)
    pb_all.append(pb); pr_all.append(pr)
pb = np.concatenate(pb_all); pr = np.concatenate(pr_all)

q0 = np.array([360, 640, 480, 0, 0,   600, 550, 400, 0, 0,   0, 0, 0], float)
res = lambda q: (model(q, pb) - pr).ravel()
r = least_squares(res, q0, loss="soft_l1", f_scale=3.0, max_nfev=4000)
err = np.linalg.norm(model(r.x, pb) - pr, axis=1)
keep = err < 6
r = least_squares(lambda q: (model(q, pb[keep]) - pr[keep]).ravel(), r.x, loss="soft_l1", f_scale=2.0, max_nfev=4000)
err = np.linalg.norm(model(r.x, pb[keep]) - pr[keep], axis=1)
raw, byd, R = unpack(r.x)
print(f"matches {len(pb)}, inliers {keep.sum()}, median {np.median(err):.2f}px, 90% {np.percentile(err,90):.2f}px")
print("raw  f cx cy k1 k2:", np.round(raw, 4).tolist())
print("byd  f cx cy k1 k2:", np.round(byd, 4).tolist())
print("rot (deg):", np.round(np.degrees(cv2.Rodrigues(R)[0].ravel()), 2).tolist())
json.dump({"raw": raw.tolist(), "byd": byd.tolist(), "R": R.tolist()}, open(f"{D}/lens_{tc.CAM}.json", "w"))

out = {}
for shot, angle in steer.items():
    masks = tc.line_masks(D, shot)
    img = cv2.imread(f"{D}/raw_{shot}.png")
    entry = {"angle": angle}
    for name, col in (("red", (0, 0, 255)), ("yellow", (0, 255, 255)), ("green", (0, 255, 0))):
        ys, xs = np.nonzero(masks[name])
        pts = np.stack([xs, ys], 1).astype(float)[::2]
        m = model(r.x, pts) if len(pts) else pts
        entry[name] = m.round(1).tolist()
        for x, y in m: cv2.circle(img, (int(x), int(y)), 2, col, -1)
    cv2.imwrite(f"{D}/fit_{shot}.png", img)
    out[shot] = entry
json.dump(out, open(f"{D}/byd_lines_raw.json", "w"))
