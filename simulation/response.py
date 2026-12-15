"""Turn the detector scan into k(E) and fit the unknown threshold and scale to the device spec
(16 cps per µSv/h at Cs-137, 8 at Co-60, frontal irradiation)."""
import numpy as np, json

# H*(10)/fluence, pSv cm^2 (ICRP 74)
HS = np.array([[10,0.061],[15,0.83],[20,1.05],[30,0.81],[40,0.64],[50,0.55],[60,0.51],[80,0.53],[100,0.61],[150,0.89],[200,1.2],[300,1.8],[400,2.38],[500,2.93],[600,3.44],[800,4.38],[1000,5.2],[1500,6.9],[2000,8.6],[3000,11.1],[4000,13.4]])
def hstar(E):
    return np.exp(np.interp(np.log(E), np.log(HS[:,0]), np.log(HS[:,1])))
CONV = 1e6/3600   # (cm^2 / pSv cm^2) -> cps per µSv/h

def load(fn):
    d = np.loadtxt(fn); return d[:,0], d[:,1:42], d[:,42]   # E, R(E,T) for T=0..200 by 5, mean deposit
E, Rf, depf = load('det_0.txt'); _, Ri, depi = load('det_1.txt')
T = np.arange(41)*5.0
kf = Rf/hstar(E)[:,None]*CONV; ki = Ri/hstar(E)[:,None]*CONV
def at(k, e):  # interpolate in log E for every threshold
    return np.array([np.exp(np.interp(np.log(e), np.log(E), np.log(k[:,t]))) for t in range(k.shape[1])])
kCs = at(kf, 661.7); kCo = (at(kf,1173.2)*hstar(1173.2)+at(kf,1332.5)*hstar(1332.5))/(hstar(1173.2)+hstar(1332.5))
ratio = kCs/kCo
# The spec says photons from 30 keV are still detected, which needs a pulse threshold below ~25 keV.
# Use 20 keV (band 10-30 keV) and scale so Cs-137 reads 16 exactly; whatever is left at Co-60 is the
# device's own dose correction, which the spec allows to be off by +-20 %.
Tfit = 20.0
kCsT = np.interp(Tfit, T, kCs); scale = 16.0/kCsT
print('ratio Cs/Co at T=0: %.3f; threshold %.0f keV; scale %.3f' % (ratio[0], Tfit, scale))
print('check: Cs %.2f  Co %.2f (spec 8)' % (scale*kCsT, scale*np.interp(Tfit, T, kCo)))
def curve(k):
    return scale*np.array([np.interp(Tfit, T, k[j]) for j in range(len(E))])
kF, kI = curve(kf), curve(ki)
# sensitivity band: thresholds 30 and 80 keV, each rescaled to Cs = 16
def band(Tx):
    s = 16.0/np.interp(Tx, T, kCs); return s*np.array([np.interp(Tx, T, kf[j]) for j in range(len(E))])
lo, hi = band(10.0), band(30.0)
# power law used so far
pl = 16*(E/662.0)**(-1.09)
print('\n  E keV   k front  k iso   (T10..T30)   power law')
for j, e in enumerate(E):
    print('%7.0f  %7.2f %7.2f   %6.2f-%-6.2f  %7.2f' % (e, kF[j], kI[j], min(lo[j],hi[j]), max(lo[j],hi[j]), pl[j]))
RI = np.array([np.interp(Tfit, T, Ri[j]) for j in range(len(E))])*scale   # counts per unit fluence, isotropic, cm^2
json.dump({'E': E.tolist(), 'kFront': kF.tolist(), 'kIso': kI.tolist(), 'lo': lo.tolist(), 'hi': hi.tolist(),
           'Riso': RI.tolist(), 'threshold': Tfit, 'scale': scale}, open('response.json', 'w'))
with open('zero_response_simulated.csv', 'w') as f:
    f.write('energy_keV,k_front,k_isotropic\n')
    for j, e in enumerate(E): f.write(f'{e:g},{kF[j]:.4g},{kI[j]:.4g}\n')
