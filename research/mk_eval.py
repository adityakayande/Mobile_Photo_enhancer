import os, sys, torch, numpy as np
from common import *
from PIL import Image
torch.manual_seed(1)
_, test = split()
SC = [(0.5, 0.5), (0.8, 1.0), (1.0, 2.0), (1.3, 3.0), (0.7, 0.0)]
os.makedirs('ev/truth', exist_ok=True)
names = []
for i, p in enumerate(test):
    im = load(p)
    h, w = im.shape[:2]
    S = 320
    if h < S or w < S: continue
    y0, x0 = (h - S) // 2, (w - S) // 2
    c = im[y0:y0 + S, x0:x0 + S]
    n = f'{i:03d}.png'; names.append(n)
    Image.fromarray(c).save('ev/truth/' + n)
    x = torch.from_numpy(c.copy()).permute(2, 0, 1)[None].float() / 255
    for s, (b, nz) in enumerate(SC):
        g = torch.Generator().manual_seed(100 * s + i)
        d = degrade(x, blur=b, noise=nz, gen=g)
        os.makedirs(f'ev/deg{s}', exist_ok=True)
        Image.fromarray((d[0].permute(1, 2, 0).numpy() * 255).round().astype(np.uint8)).save(f'ev/deg{s}/{n}')
print(len(names), 'images x', len(SC), 'scenarios')
