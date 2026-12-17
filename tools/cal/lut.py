"""Builds BYD's own guide-line drawing per steering angle, warped into our overlay's space (mirrored raw tile)."""
import sys, os, re, json, numpy as np, cv2
D, CAM, OUT = sys.argv[1], sys.argv[2], sys.argv[3]
LENS = json.load(open(sys.argv[4]))
RAW, BY, R = LENS['raw'], LENS['byd'], np.array(LENS['R'])
W, H = 1280, 960          # texture size = the raw tile
def kb_unproject(p, f, cx, cy, k1, k2):
    x = (p[:, 0] - cx) / f; y = (p[:, 1] - cy) / f
    rd = np.hypot(x, y); th = rd.copy()
    for _ in range(12): th -= (th*(1+k1*th**2+k2*th**4)-rd)/(1+3*k1*th**2+5*k2*th**4)
    phi = np.arctan2(y, x); s = np.sin(th)
    return np.stack([s*np.cos(phi), s*np.sin(phi), np.cos(th)], 1)
def kb_project(v, f, cx, cy, k1, k2):
    v = v/np.linalg.norm(v, axis=1, keepdims=True)
    th = np.arccos(np.clip(v[:, 2], -1, 1)); phi = np.arctan2(v[:, 1], v[:, 0])
    rd = th*(1+k1*th**2+k2*th**4)
    return np.stack([f*rd*np.cos(phi)+cx, f*rd*np.sin(phi)+cy], 1)
# display pixel (u,v) in texture -> raw tile pixel -> BYD pane pixel
uu, vv = np.meshgrid(np.arange(W)+0.5, np.arange(H)+0.5)
rx = uu; ry = vv
if CAM == 'rear': rx = 1280 - rx           # display is mirrored raw
raw = np.stack([rx.ravel(), ry.ravel()], 1)
ray = kb_unproject(raw, *RAW) @ R           # inverse of byd->raw (raw = proj(unproj_byd @ R.T))
pb = kb_project(ray, *BY)
back = kb_project(kb_unproject(pb, *BY) @ R.T, *RAW)
bad = (ray[:, 2] < 0.05) | (np.hypot(*(back - raw).T) > 2) | (pb[:, 0] < 2) | (pb[:, 0] > 1098) | (pb[:, 1] < 60) | (pb[:, 1] > float(os.environ.get('YMAXP', '740')))
mx = pb[:, 0].reshape(H, W).astype(np.float32); my = pb[:, 1].reshape(H, W).astype(np.float32)
if CAM == 'rear': mx = 1100 - mx           # BYD pane is mirrored; lens model was fitted on the un-mirrored pane
mx[bad.reshape(H, W)] = -1
# steering timeline
t0 = float(open(f'{D}/rec.txt').read().split()[0])
st = []
for l in open(f'{D}/steer.txt'):
    m = re.match(r'(\d+\.\d+) .*Value\(1\)\S* (?:= |\S+ -> )?(-?[\d.]+)', l)
    if m: st.append((float(m[1]) - t0, float(m[2])))
st = np.array(st)
frames = sorted(os.listdir(f'{D}/fr'))
COL = {'red': (212, 32, 33), 'yellow': (255, 248, 32), 'green': (54, 221, 59)}
bins = {}
LAG = float(os.environ.get('LAG', '0.3'))
for i, f in enumerate(frames):
    t = i / 10.0 + LAG
    if t < st[0, 0] or t > st[-1, 0]: continue
    a = float(np.interp(t, st[:, 0], st[:, 1]))
    img = cv2.imread(f'{D}/fr/{f}')
    hs = cv2.cvtColor(img[65:110, 330:770], cv2.COLOR_BGR2HSV).astype(int)
    if ((hs[..., 2] > 220) & (hs[..., 1] < 40)).sum() < 500: continue   # BYD's own view not on screen (ours was)
    hsv = cv2.cvtColor(img, cv2.COLOR_BGR2HSV).astype(int)
    h, s, v = hsv[..., 0], hsv[..., 1], hsv[..., 2]
    sat = (s > 120) & (v > 110)
    lab = np.zeros(img.shape[:2], np.uint8)
    lab[sat & ((h < 8) | (h > 172))] = 1
    lab[sat & (h >= 20) & (h <= 36)] = 2
    lab[sat & (h >= 45) & (h <= 80)] = 3
    lab[:60] = 0                                       # BYD's own labels at the top
    b = int(round(a / 5.0)) * 5
    bins.setdefault(b, []).append((abs(a - b), lab))
os.makedirs(OUT, exist_ok=True)
index = []
for b in sorted(bins):
    stack = bins[b]
    lab = min(stack, key=lambda e: e[0])[1].copy()      # the frame nearest this angle
    # BYD tints the band between each pair of wheel-track lines. Per row, lines that sit close together form a
    # side's group (outer line + two tracks); the tint fills the wider of the gaps inside a group of three,
    # or the gap of a group of two yellow tracks.
    fill = np.zeros_like(lab)
    for y_ in range(60, lab.shape[0]):
        row = lab[y_]; nz = np.nonzero(row)[0]
        if len(nz) == 0: continue
        runs = np.split(nz, np.nonzero(np.diff(nz) > 1)[0] + 1)
        runs = [(r[0], r[-1], int(np.bincount(row[r]).argmax())) for r in runs if r[-1] - r[0] <= 14]
        groups, cur = [], [runs[0]] if runs else []
        for r in runs[1:]:
            if r[0] - cur[-1][1] < 75: cur.append(r)
            else: groups.append(cur); cur = [r]
        if cur: groups.append(cur)
        for g in groups:
            if len(g) == 3:
                gaps = [g[1][0] - g[0][1], g[2][0] - g[1][1]]
                k = int(np.argmax(gaps)); fill[y_, g[k][1] + 1:g[k + 1][0]] = 4
            elif len(g) == 2 and g[0][2] == 2 and g[1][2] == 2:
                fill[y_, g[0][1] + 1:g[1][0]] = 4
    fill = cv2.morphologyEx(fill, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (7, 7)))
    lab[(lab == 0) & (fill == 4)] = 4
    acc = np.zeros((H, W, 3), np.float32); alpha = np.zeros((H, W), np.float32)
    for c, name, op in ((4, 'yellow', 0.30), (1, 'red', 1.0), (2, 'yellow', 1.0), (3, 'green', 1.0)):
        a_ = cv2.remap((lab == c).astype(np.float32), mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=0) * op
        acc = acc * (1 - a_[..., None]) + np.array(COL[name], np.float32) * a_[..., None]
        alpha = alpha * (1 - a_) + a_
    rgba = np.zeros((H, W, 4), np.uint8)
    col = acc / np.maximum(alpha[..., None], 1e-4)
    rgba[..., :3] = np.clip(col, 0, 255); rgba[..., 3] = np.clip(alpha * 255, 0, 255)
    cv2.imwrite(f'{OUT}/{CAM}_{b:+05d}.png', cv2.cvtColor(rgba, cv2.COLOR_RGBA2BGRA))
    index.append((b, len(stack)))
print('bins', len(index), index[0], index[-1])
print([b for b, n in index])
