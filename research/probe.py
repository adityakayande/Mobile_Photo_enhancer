import sys, time, torch, numpy as np, random
from common import *
import common
torch.set_num_threads(2)
train, test = split()
imgs = [load(p) for p in train[:120]]
P=72; B=24; M=6
def batch(gen=None):
    crops=[]
    for _ in range(B):
        im=imgs[np.random.randint(len(imgs))]
        y=np.random.randint(0,im.shape[0]-P+1); x=np.random.randint(0,im.shape[1]-P+1)
        crops.append(im[y:y+P,x:x+P])
    return torch.from_numpy(np.stack(crops)).permute(0,3,1,2).float()/255
torch.manual_seed(5); np.random.seed(5)
vx=batch(); g=torch.Generator().manual_seed(7); vd=degrade(vx,gen=g)
ident=(vd-vx)[:,:,M:-M,M:-M].abs().mean().item()
print('identity val loss', ident)
class Net2(nn.Module):
    def __init__(s,c=16,l=3,zero=False):
        super().__init__(); s.inp=nn.Conv2d(3,c,3,padding=1); s.mid=nn.ModuleList([nn.Conv2d(c,c,3,padding=1) for _ in range(l)]); s.out=nn.Conv2d(c,3,3,padding=1)
        if zero: nn.init.zeros_(s.out.weight); nn.init.zeros_(s.out.bias)
    def forward(s,x):
        h=F.leaky_relu(s.inp((x-0.45)/0.25),0.1)
        for m in s.mid: h=F.leaky_relu(m(h),0.1)
        return x+0.1*s.out(h)
for name,zero,lr in [('normal head lr1e-3',False,1e-3),('zero head lr1e-3',True,1e-3)]:
    torch.manual_seed(0); net=Net2(16,3,zero); opt=torch.optim.Adam(net.parameters(),lr=lr)
    t=time.time()
    for step in range(400):
        x=batch(); d=degrade(x); y=net(d)
        loss=(y-x)[:,:,M:-M,M:-M].abs().mean(); opt.zero_grad(); loss.backward(); opt.step()
    with torch.no_grad(): v=(net(vd)-vx)[:,:,M:-M,M:-M].abs().mean().item()
    print(name,'val loss after 400 steps', v, f'({time.time()-t:.0f}s)')
