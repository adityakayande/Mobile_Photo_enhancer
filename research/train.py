import sys, time, torch, numpy as np, random
from common import *
C = int(sys.argv[1]); L = int(sys.argv[2]); STEPS = int(sys.argv[3]); out = sys.argv[4]
torch.set_num_threads(2); torch.manual_seed(0); random.seed(0); np.random.seed(0)
train, test = split()
imgs = [load(p) for p in train]
print(len(train), 'train images,', len(test), 'test images', flush=True)
weights = np.array([im.shape[0] * im.shape[1] for im in imgs], float); weights /= weights.sum()
P = 72; B = 24; M = 6
net = Net(C, L)
opt = torch.optim.Adam(net.parameters(), lr=1e-3)
sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, STEPS, eta_min=5e-5)
t0 = time.time()
for step in range(1, STEPS + 1):
    crops = []
    for _ in range(B):
        im = imgs[np.random.choice(len(imgs), p=weights)]
        y = np.random.randint(0, im.shape[0] - P + 1); x = np.random.randint(0, im.shape[1] - P + 1)
        c = im[y:y + P, x:x + P]
        if random.random() < .5: c = c[:, ::-1]
        if random.random() < .5: c = c[::-1]
        crops.append(np.ascontiguousarray(c))
    x = torch.from_numpy(np.stack(crops)).permute(0, 3, 1, 2).float() / 255
    d = degrade(x)
    y = net(d)
    loss = (y - x)[:, :, M:-M, M:-M].abs().mean()
    opt.zero_grad(); loss.backward(); opt.step(); sched.step()
    if step % 100 == 0:
        print(f'step {step} loss {loss.item():.4f} {time.time() - t0:.0f}s', flush=True)
    if step % 500 == 0: torch.save(net.state_dict(), out)
torch.save(net.state_dict(), out)
print('done', flush=True)
