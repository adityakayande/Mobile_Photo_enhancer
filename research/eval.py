import sys, glob, os, torch, numpy as np
from common import *
from PIL import Image
torch.set_num_threads(2)
M = 8
def psnr(a, b):
    a = a[M:-M, M:-M].astype(np.float64); b = b[M:-M, M:-M].astype(np.float64)
    return 10 * np.log10(255 ** 2 / ((a - b) ** 2).mean())
net = Net(int(sys.argv[2]), int(sys.argv[3])); net.load_state_dict(torch.load(sys.argv[1])); net.eval()
names = sorted(os.listdir('ev/truth'))
SC = [(0.5, 0.5), (0.8, 1.0), (1.0, 2.0), (1.3, 3.0), (0.7, 0.0)]
print('scenario (blur,noise) | degraded | java pipeline | network | network + java sharpen')
for s, sc in enumerate(SC):
    r = [[], [], []]
    for n in names:
        t = np.asarray(Image.open('ev/truth/' + n)); d = np.asarray(Image.open(f'ev/deg{s}/{n}')); j = np.asarray(Image.open(f'ev/java{s}/{n}'))
        with torch.no_grad():
            o = net(torch.from_numpy(d.copy()).permute(2, 0, 1)[None].float() / 255)[0].permute(1, 2, 0).clamp(0, 1).numpy()
        o = (o * 255).round().astype(np.uint8)
        r[0].append(psnr(t, d)); r[1].append(psnr(t, j)); r[2].append(psnr(t, o))
    print(sc, ' %.2f  %.2f  %.2f   (network vs java %+.2f dB, wins on %d/%d images)' % (np.mean(r[0]), np.mean(r[1]), np.mean(r[2]), np.mean(r[2]) - np.mean(r[1]), sum(a > b for a, b in zip(r[2], r[1])), len(names)))
