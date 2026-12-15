"""Photon interaction tables for the transport code.
Photoelectric and Compton (incoherent, with binding) mass coefficients from xraylib below 1 MeV;
above, Compton from Klein-Nishina and photoelectric extrapolated as a power law. Rayleigh is left
out (it barely changes direction or energy above ~50 keV); pair production is ignored (a few %
of interactions at 2.6 MeV in light materials)."""
import math, xraylib as x

NA = 6.02214076e23
RE = 2.8179403262e-13

def kn_per_electron(E):
    k = E / 511.0
    return 2*math.pi*RE**2*((1+k)/k**2*(2*(1+k)/(1+2*k)-math.log(1+2*k)/k)+math.log(1+2*k)/(2*k)-(1+3*k)/(1+2*k)**2)

def elem(Z, E):
    if E < 795.0:
        return x.CS_Photo(Z, E), x.CS_Compt(Z, E)
    A = x.AtomicWeight(Z)
    co = kn_per_electron(E) * Z * NA / A
    p1, p2 = x.CS_Photo(Z, 600.0), x.CS_Photo(Z, 790.0)
    slope = math.log(p2/p1) / math.log(790.0/600.0)
    pe = p2 * (E/790.0) ** slope
    return pe, co

MATS = {
    'polystyrene':   (1.05,  {1: 0.0774, 6: 0.9226}),
    'polycarbonate': (1.20,  {1: 0.0555, 6: 0.7558, 8: 0.1887}),
    'soil':          (1.60,  {1: .021, 6: .016, 8: .577, 13: .050, 14: .271, 19: .013, 20: .041, 26: .011}),
    'concrete':      (2.30,  {1: .0221, 6: .0025, 8: .5749, 11: .0152, 12: .0013, 13: .0200, 14: .3046, 19: .0100, 20: .0430, 26: .0064}),
    'air':           (0.001205, {6: .0001, 7: .7553, 8: .2318, 18: .0128}),
}
NE = 400
E0, E1 = 10.0, 3200.0
grid = [E0*(E1/E0)**(i/(NE-1)) for i in range(NE)]
with open('xs.txt', 'w') as f:
    f.write(f'{len(MATS)} {NE}\n')
    for name, (rho, w) in MATS.items():
        tot = sum(w.values())
        f.write(f'{name} {rho}\n')
        for E in grid:
            pe = co = 0.0
            for Z, frac in w.items():
                a, b = elem(Z, E); pe += frac/tot*a; co += frac/tot*b
            f.write(f'{E:.6g} {pe:.6e} {co:.6e}\n')
print('wrote xs.txt')
# quick check against well-known values (cm2/g, total without Rayleigh)
import subprocess
for n in ('polystyrene', 'concrete'):
    rho, w = MATS[n]
    for E in (662.0, 1250.0):
        s = sum(fr*sum(elem(Z, E)) for Z, fr in w.items())/sum(w.values())
        print(n, E, round(s, 5))
