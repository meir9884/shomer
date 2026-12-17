"""Shared bits: BYD pane crop (mirrored back to the raw orientation), line masks, feature matches."""
import os
import cv2
import numpy as np

CAM = os.environ.get("CAM", "rear")   # rear: BYD shows it mirrored; front: as is

PANE = (818, 86, 1918, 900)  # BYD reverse pane on the 1920x1080 screen, above its view buttons

def pane(D, shot):
    x0, y0, x1, y1 = PANE
    img = cv2.imread(f"{D}/{shot}.png")[y0:y1, x0:x1]
    return cv2.flip(img, 1) if CAM == "rear" else img

def line_masks(D, shot):
    hsv = cv2.cvtColor(pane(D, shot), cv2.COLOR_BGR2HSV)
    h, s, v = (hsv[..., i].astype(int) for i in range(3))
    sat = (s > 150) & (v > 120)
    return {"red": sat & ((h < 8) | (h > 172)), "yellow": sat & (h >= 22) & (h <= 34), "green": sat & (h >= 45) & (h <= 75)}

def matches(D, shot):
    byd = pane(D, shot)
    raw = cv2.imread(f"{D}/raw_{shot}.png")
    m = line_masks(D, shot)
    over = cv2.dilate((m["red"] | m["yellow"] | m["green"]).astype(np.uint8), np.ones((9, 9), np.uint8))
    mask = np.full(byd.shape[:2], 255, np.uint8); mask[over > 0] = 0; mask[:110, :] = 0
    sift = cv2.SIFT_create(8000)
    kb, db = sift.detectAndCompute(cv2.cvtColor(byd, cv2.COLOR_BGR2GRAY), mask)
    kr, dr = sift.detectAndCompute(cv2.cvtColor(raw, cv2.COLOR_BGR2GRAY), None)
    good = [a for a, b in cv2.BFMatcher().knnMatch(db, dr, k=2) if a.distance < 0.75 * b.distance]
    return (np.float64([kb[g.queryIdx].pt for g in good]), np.float64([kr[g.trainIdx].pt for g in good]))
