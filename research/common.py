import glob, os, math, random
import numpy as np, torch, torch.nn as nn, torch.nn.functional as F
from PIL import Image

ROOT = '/tmp/claude-0/-home-claude/c2b980ab-8616-543f-966d-5b3d595000ca/scratchpad/nn/sx/data'

def image_paths():
    seen = {}
    for p in sorted(glob.glob(ROOT + '/*/image_SRF_*/*_HR.png')):
        key = (p.split('/')[-3], os.path.basename(p).replace('_SRF_2_HR', '').replace('_SRF_3_HR', '').replace('_SRF_4_HR', '').replace('_SRF_8_HR', ''))
        seen.setdefault(key, p)
    return seen

def split():
    seen = image_paths()
    train, test = [], []
    for (ds, name), p in sorted(seen.items()):
        h = (hash(ds + name) % 1000) if False else sum(ord(c) for c in ds + name) % 10
        (test if (ds == 'Set14' or h == 0) else train).append(p)
    return train, test

def load(p, maxside=1024):
    im = Image.open(p).convert('RGB')
    if max(im.size) > maxside:
        s = maxside / max(im.size); im = im.resize((int(im.width * s), int(im.height * s)), Image.LANCZOS)
    return np.asarray(im, dtype=np.uint8)

def kernels(sx, sy, th, r=5):
    ax = torch.arange(-r, r + 1, dtype=torch.float32)
    yy, xx = torch.meshgrid(ax, ax, indexing='ij')
    c, s = torch.cos(th), torch.sin(th)
    u = xx[None] * c[:, None, None] + yy[None] * s[:, None, None]
    v = -xx[None] * s[:, None, None] + yy[None] * c[:, None, None]
    k = torch.exp(-0.5 * ((u / sx[:, None, None]) ** 2 + (v / sy[:, None, None]) ** 2))
    return k / k.sum((1, 2), keepdim=True)

def blur_batch(x, k):
    B, C, H, W = x.shape
    r = k.shape[-1] // 2
    kk = k[:, None].repeat_interleave(C, 0)          # (B*C,1,K,K)
    y = F.conv2d(F.pad(x.reshape(1, B * C, H, W), (r, r, r, r), mode='replicate'), kk, groups=B * C)
    return y.reshape(B, C, H, W)

def degrade(x, blur=None, noise=None, gen=None):
    """x: sharp (B,3,H,W) in 0..1. Returns what the merge would hand over: blurred, a little noisy, 8-bit."""
    B = x.shape[0]
    g = gen
    if blur is None:
        sig = torch.exp(torch.empty(B).uniform_(math.log(0.3), math.log(1.7), generator=g))
        sig = torch.where(torch.rand(B, generator=g) < 0.1, torch.full((B,), 0.25), sig)
    else:
        sig = torch.full((B,), float(blur))
    asp = torch.where(torch.rand(B, generator=g) < 0.3, torch.empty(B).uniform_(1.0, 1.7, generator=g), torch.ones(B))
    th = torch.rand(B, generator=g) * math.pi
    y = blur_batch(x, kernels(sig * asp.sqrt(), sig / asp.sqrt(), th))
    if noise is None:
        sn = torch.exp(torch.empty(B).uniform_(math.log(0.4), math.log(4.5), generator=g))
        sn = torch.where(torch.rand(B, generator=g) < 0.15, torch.zeros(B), sn)
    else:
        sn = torch.full((B,), float(noise))
    n = torch.randn(y.shape, generator=g)
    cs = torch.where(torch.rand(B, generator=g) < 0.6, torch.empty(B).uniform_(0.3, 0.8, generator=g), torch.zeros(B))
    nb = blur_batch(n, kernels(cs.clamp(min=0.05), cs.clamp(min=0.05), torch.zeros(B)))
    nb = torch.where((cs > 0)[:, None, None, None], nb / nb.std((1, 2, 3), keepdim=True), n)   # smooth noise, same strength
    lum = y.mean(1, keepdim=True)
    gain = 0.7 + 0.6 * (1 - lum)                                         # dark areas are noisier
    y = y + nb * (sn / 255.0)[:, None, None, None] * gain
    return (y.clamp(0, 1) * 255).round() / 255

class Net(nn.Module):
    """Small residual CNN: reads the merged picture, adds a correction. Input is centred and scaled first."""
    def __init__(self, c=16, layers=3):
        super().__init__()
        self.inp = nn.Conv2d(3, c, 3, padding=1)
        self.mid = nn.ModuleList([nn.Conv2d(c, c, 3, padding=1) for _ in range(layers)])
        self.out = nn.Conv2d(c, 3, 3, padding=1)
    def forward(self, x):
        h = F.leaky_relu(self.inp((x - 0.45) / 0.25), 0.1)
        for m in self.mid: h = F.leaky_relu(m(h), 0.1)
        return x + 0.1 * self.out(h)
