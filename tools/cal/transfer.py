"""Transfers BYD's reverse guide lines into our raw rear-camera image.

BYD's reverse pane is a re-projection of the same rear fisheye camera. Matching image features between
the two (same second, parked) gives a smooth map BYD-pane pixel -> raw pixel; the coloured guide-line
pixels BYD drew are then carried through that map. Output: raw-image points per steering angle.
Usage: transfer.py <cal dir>   (files: <hhmmss>.png screenshots, raw_<hhmmss>.png rear tiles)
"""
import json, sys
import cv2
import numpy as np
from scipy.interpolate import RBFInterpolator

D = sys.argv[1]
PANE = (818, 86, 1918, 900)  # BYD reverse pane on the 1920x1080 screen, above its view buttons

def pane(shot):
    x0, y0, x1, y1 = PANE
    return cv2.imread(f"{D}/{shot}.png")[y0:y1, x0:x1]

def line_mask(img):
    hsv = cv2.cvtColor(img, cv2.COLOR_BGR2HSV)
    h, s, v = hsv[..., 0].astype(int), hsv[..., 1].astype(int), hsv[..., 2].astype(int)
    sat = (s > 150) & (v > 120)
    red = sat & ((h < 8) | (h > 172))
    yellow = sat & (h >= 22) & (h <= 34)
    green = sat & (h >= 45) & (h <= 75)
    return red, yellow, green

def build_map(shot):
    byd = pane(shot)
    raw = cv2.imread(f"{D}/raw_{shot}.png")
    byd_m = cv2.flip(byd, 1)  # BYD shows the rear camera mirrored; the raw tile is not
    red, yel, grn = line_mask(byd_m)
    overlay = (red | yel | grn).astype(np.uint8)
    overlay = cv2.dilate(overlay, np.ones((9, 9), np.uint8))
    mask_b = np.full(byd_m.shape[:2], 255, np.uint8)
    mask_b[overlay > 0] = 0
    mask_b[:110, :] = 0  # labels at the top
    sift = cv2.SIFT_create(6000)
    gb = cv2.cvtColor(byd_m, cv2.COLOR_BGR2GRAY)
    gr = cv2.cvtColor(raw, cv2.COLOR_BGR2GRAY)
    kb, db = sift.detectAndCompute(gb, mask_b)
    kr, dr = sift.detectAndCompute(gr, None)
    m = cv2.BFMatcher().knnMatch(db, dr, k=2)
    good = [a for a, b in m if a.distance < 0.75 * b.distance]
    pb = np.float32([kb[g.queryIdx].pt for g in good])
    pr = np.float32([kr[g.trainIdx].pt for g in good])
    # Robust smooth fit: drop matches the smooth map cannot explain, refit.
    keep = np.ones(len(pb), bool)
    for _ in range(6):
        f = RBFInterpolator(pb[keep], pr[keep], kernel="thin_plate_spline", smoothing=50.0)
        err = np.linalg.norm(f(pb) - pr, axis=1)
        new = err < max(4.0, np.percentile(err[keep], 80) * 1.5)
        if (new == keep).all():
            break
        keep = new
    f = RBFInterpolator(pb[keep], pr[keep], kernel="thin_plate_spline", smoothing=50.0)
    err = np.linalg.norm(f(pb[keep]) - pr[keep], axis=1)
    print(f"{shot}: {len(good)} matches, {keep.sum()} kept, median error {np.median(err):.1f}px")
    return f, (red, yel, grn), raw, pb[keep]

out = {}
steer = json.load(open(f"{D}/steer.json"))
for shot, angle in steer.items():
    f, (red, yel, grn), raw, support = build_map(shot)
    vis = raw.copy()
    entry = {"angle": angle}
    for name, mask, col in (("red", red, (0, 0, 255)), ("yellow", yel, (0, 255, 255)), ("green", grn, (0, 255, 0))):
        ys, xs = np.nonzero(mask)
        pts = np.stack([xs, ys], 1).astype(np.float64)[::3]
        mapped = f(pts) if len(pts) else pts
        entry[name] = mapped.round(1).tolist()
        for x, y in mapped:
            cv2.circle(vis, (int(x), int(y)), 2, col, -1)
    hull = cv2.convexHull(support.astype(np.float32))
    cv2.imwrite(f"{D}/transfer_{shot}.png", vis)
    out[shot] = entry
json.dump(out, open(f"{D}/byd_lines_raw.json", "w"))
