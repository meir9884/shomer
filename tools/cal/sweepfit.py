import sys, os, re, json, numpy as np, cv2
from scipy.optimize import minimize
os.environ['CAM']='rear'; SD=sys.argv[1]
sys.argv=['x','/Users/meir1/Claude/shomer-builds/cal']
src=open('/Users/meir1/Claude/shomer/tools/cal/guidefit.py').read().split('# ---- step 1')[0]
exec(src); D=SD
LENS=json.load(open('/Users/meir1/Claude/shomer/tools/cal/lens_rear.json')); BY=LENS['byd']; RR=np.array(LENS['R'])
P=json.load(open('/Users/meir1/Claude/shomer/tools/cal/guides_rear.json')); h,p,yw,rl,ylat=P['h'],P['pitch'],P['yaw'],P['roll'],P['ylat']
def b2r(px): return kb_project(kb_unproject(px,*BY)@RR.T,*RAW)
t0=float(open(f'{D}/rec.txt').read().split()[0]); st=[]
for l in open(f'{D}/steer.txt'):
    m=re.match(r'(\d+\.\d+) .*Value\(1\)\S* (?:= |\S+ -> )?(-?[\d.]+)',l)
    if m: st.append((float(m[1])-t0,float(m[2])))
st=np.array(st)
frames=sorted(os.listdir(f'{D}/fr'))
data=[]
for i,f in enumerate(frames[::2]):
    img=cv2.imread(f'{D}/fr/{f}')
    hs=cv2.cvtColor(img[65:110,330:770],cv2.COLOR_BGR2HSV).astype(int)
    if ((hs[...,2]>220)&(hs[...,1]<40)).sum()<500: continue
    hsv=cv2.cvtColor(img,cv2.COLOR_BGR2HSV).astype(int); H_,S,V=hsv[...,0],hsv[...,1],hsv[...,2]
    m=(S>120)&(V>110)&(((H_>=20)&(H_<=36))|((H_>=45)&(H_<=80))); m[:150]=0; m[700:]=0
    ys,xs=np.nonzero(m)
    if len(xs)<200: continue
    sel=np.random.default_rng(i).choice(len(xs),min(600,len(xs)),replace=False)
    px=np.stack([1100-xs[sel],ys[sel]],1).astype(float)   # un-mirror the pane
    g=to_ground(b2r(px),h,p,yw,rl); g=g[~np.isnan(g[:,0])&(g[:,0]>1.1)&(g[:,0]<4.5)]
    g[:,1]-=ylat
    data.append((i*2/10.0,g))
print('frames',len(data))
OFF=np.array([0.975,0.91,0.75,-0.75,-0.91,-0.975])
def err(q,lag):
    ratio,oh=q; tot=[]
    for t,g in data:
        a=np.interp(t+lag,st[:,0],st[:,1]); d=np.radians(a/ratio)
        if abs(d)<1e-5: e=np.min(np.abs(g[:,1][:,None]-OFF[None]),1)
        else:
            R=2.765/np.tan(d); dist=np.hypot(g[:,0]+oh,g[:,1]-R); rr=np.abs(OFF-R)
            e=np.min(np.abs(dist[:,None]-rr[None]),1)
        tot.append(np.median(e))
    return float(np.mean(tot))
best=None
for lag in np.arange(-0.6,1.21,0.15):
    for r0 in (16,20,24):
        for o0 in (0.2,0.6,1.0):
            r=minimize(lambda q:err(q,lag),[r0,o0],method='Nelder-Mead',options=dict(xatol=1e-3,fatol=1e-6,maxiter=200))
            if best is None or r.fun<best[0]: best=(r.fun,lag,r.x)
    print('lag',round(lag,2),'best so far',best[0],best[1],best[2])
c,lag,(ratio,oh)=best
r=minimize(lambda q:err(q[:2],q[2]),[ratio,oh,lag],method='Nelder-Mead',options=dict(xatol=1e-3,fatol=1e-7,maxiter=600))
print('FINAL ratio,oh,lag',r.x,'mean median err (m)',r.fun)
json.dump(dict(ratio=float(r.x[0]),oh=float(r.x[1]),lag=float(r.x[2])),open(f'{D}/fit.json','w'))
