"""Camera pose and turning point from real reversing (not from BYD's lines).
Ground texture is tracked between frames of the rear tile; on a flat road every point must move as one rigid
turn about a centre on the rear-axle line. 
Each step gives travel, sideways slope at the camera and curvature: slope = yaw error - arm * curvature, and with the
wheel angle saved in the clip's .jsonl (since 0.33.1): curvature = tan(steer / ratio) / wheelbase.
Usage: drivefit.py clip.mp4:start:end [...]   (R only, moving, daylight)"""
import sys, json, subprocess, numpy as np, cv2
from scipy.optimize import least_squares
F,CX,CY,K1,K2=350.6593,636.3759,497.4888,1.900855,-1.335138
H=1.04189; P0=np.array([0.509797,0.0072705,0.0243297])   # pitch, yaw, roll in GuidePainter
B=np.array([[0,1,0],[0,0,-1],[1,0,0]],float)
def rot(p):
    a,b,c=p; ca,sa,cb,sb,cc,sc=np.cos(a),np.sin(a),np.cos(b),np.sin(b),np.cos(c),np.sin(c)
    return np.array([[1,0,0],[0,ca,-sa],[0,sa,ca]])@np.array([[cb,0,sb],[0,1,0],[-sb,0,cb]])@np.array([[cc,-sc,0],[sc,cc,0],[0,0,1]])@B
def project(g,p):
    q=np.c_[g,np.full(len(g),-H)]@rot(p).T
    th=np.arccos(np.clip(q[:,2]/np.linalg.norm(q,axis=1),-1,1)); ph=np.arctan2(q[:,1],q[:,0])
    r=F*th*(1+K1*th**2+K2*th**4)
    return np.c_[r*np.cos(ph)+CX,r*np.sin(ph)+CY]
TH=np.linspace(0,1.0,4000); RD=TH*(1+K1*TH**2+K2*TH**4); M=np.argmax(RD); 
def ground(px,p):
    d=(px-[CX,CY])/F; r=np.hypot(*d.T); th=np.interp(r,RD[:M+1],TH[:M+1]); ph=np.arctan2(d[:,1],d[:,0])
    v=np.c_[np.sin(th)*np.cos(ph),np.sin(th)*np.sin(ph),np.cos(th)]@rot(p)
    return v[:,:2]*(-H/v[:,2:3])
def frames(f,a,b,fps=12.5):
    p=subprocess.Popen(['ffmpeg','-v','error','-ss',str(a),'-to',str(b),'-i',f,'-vf',f'fps={fps},crop=1280:960:1280:0,format=gray','-f','rawvideo','-'],stdout=subprocess.PIPE)
    while True:
        d=p.stdout.read(1280*960)
        if len(d)<1280*960: return
        yield np.frombuffer(d,np.uint8).reshape(960,1280)
X0,X1,Y1,RES=0.75,5.0,2.2,100.0
xs=np.arange(X0,X1,1/RES); ys=np.arange(-Y1,Y1,1/RES)
gx,gy=np.meshgrid(xs,ys,indexing='ij'); mp=project(np.c_[gx.ravel(),gy.ravel()],P0).astype(np.float32)
MX,MY=mp[:,0].reshape(gx.shape),mp[:,1].reshape(gx.shape)
def bev(im): return cv2.createCLAHE(3,(8,8)).apply(cv2.remap(im,MX,MY,cv2.INTER_LINEAR))
def tracks(f,a,b,step):
    fr=[bev(i) for i in frames(f,a,b)]; out=[]
    for i in range(0,len(fr)-step,max(1,step//2)):
        p0=cv2.goodFeaturesToTrack(fr[i],500,0.01,12)
        if p0 is None: continue
        q=p0; ok=np.ones(len(p0),bool)
        for k in range(step):
            q,st,_=cv2.calcOpticalFlowPyrLK(fr[i+k],fr[i+k+1],q,None,winSize=(31,31),maxLevel=3); ok&=st.ravel()==1
        r=q
        for k in range(step,0,-1): r,st,_=cv2.calcOpticalFlowPyrLK(fr[i+k],fr[i+k-1],r,None,winSize=(31,31),maxLevel=3); ok&=st.ravel()==1
        ok&=np.linalg.norm(r-p0,axis=2).ravel()<1.0
        A=p0[ok,0]; Bq=q[ok,0]
        if len(A)<40: continue
        g=lambda z: np.c_[z[:,1]/RES+X0,z[:,0]/RES-Y1]
        ga,gb=g(A),g(Bq)
        T,inl=cv2.estimateAffinePartial2D(ga.astype(np.float32),gb.astype(np.float32),ransacReprojThreshold=0.03)
        if T is None or inl.sum()<40 or np.linalg.norm(np.median(gb-ga,0))<0.08: continue
        m=inl.ravel()==1; out.append((project(ga[m],P0),project(gb[m],P0),i/12.5+a))
    return out
def turn(a,b):
    ma,mb=a.mean(0),b.mean(0); U,_,V=np.linalg.svd((a-ma).T@(b-mb))
    R=V.T@np.diag([1,np.linalg.det(V.T@U.T)])@U.T; t=mb-R@ma
    return np.arctan2(R[1,0],R[0,0]),t,np.median(np.linalg.norm((a-ma)@R.T-(b-mb),axis=1))
def steer(f):
    rows=[json.loads(l) for l in open(f[:-4]+'.jsonl') if l.strip().endswith('}')]
    st=np.array([x for r in rows for x in r.get('steer',[])],float)
    return (st[:,0]-rows[0]['t'])/1000 if len(st) else None, st[:,1] if len(st) else None
def main():
    out=[]
    for a in sys.argv[1:]:
        f,s,e=a.rsplit(':',2); tt,ang=steer(f)
        for ga,gb,t in tracks(f,float(s),float(e),8):
            th,tr,err=turn(ground(ga,P0),ground(gb,P0)); ds=-tr[0]
            if ds<.15: continue
            out.append((t,ds,tr[1]/ds,th/ds,err,np.interp(t+.32,tt,ang) if tt is not None else np.nan))
            print(f'{t:6.1f}s {ds:.2f} m  slope {np.degrees(out[-1][2]):+6.2f} deg  curvature {out[-1][3]:+.4f}/m  err {err*1000:.0f} mm  wheel {out[-1][5]:.0f}')
    o=np.array(out)
    r=least_squares(lambda z:z[0]+z[1]*o[:,3]-o[:,2],[0,-1],loss='soft_l1',f_scale=.02).x
    print(f'yaw error {np.degrees(r[0]):+.2f} deg, camera behind the turning axle {-r[1]-np.median(o[:,1])/2:.2f} m')
    if np.isfinite(o[:,5]).all() and np.ptp(o[:,5])>90:
        q=least_squares(lambda z:np.tan(np.radians(o[:,5]-z[1])/z[0])/2.765*z[2]-o[:,3],[18.35,0,np.sign(np.corrcoef(o[:,5],o[:,3])[0,1])],loss='soft_l1',f_scale=.01).x
        print(f'steering ratio {q[0]/abs(q[2]):.2f}, straight-ahead reading {q[1]:+.1f} deg')
if __name__=='__main__': main()
