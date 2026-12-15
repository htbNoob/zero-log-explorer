"""OpenMC model of the Radiacode Zero detector, for a local cross-check of the explorer's simulated response.

What it does
  response : fires a parallel photon beam at the front of a 14 x 14 x 14 mm polystyrene cube inside a
             1.5 mm polycarbonate case, for energies 60 keV - 3 MeV, with a pulse-height tally.
             It writes zero_response_openmc.csv (energy_keV,k) that the explorer can import.
  room     : a 4 x 5 x 2.8 m room with 20 cm concrete walls (K-40, U and Th series), photon flux in a
             25 cm sphere at the centre, folded with the response to give dose rate, count rate and k.

Setup (not on PyPI):
  conda install -c conda-forge openmc
  download a cross-section library (e.g. ENDF/B-VIII.0 HDF5 from openmc.org) and set
  OPENMC_CROSS_SECTIONS=/path/to/cross_sections.xml
Run:
  python openmc_zero.py response
  python openmc_zero.py room
This script was written alongside a simpler in-house Monte Carlo and has not been run against OpenMC here;
if an API call has changed in your OpenMC version, the error message usually names the new spelling.
"""
import sys, os, math
import numpy as np
import openmc

THRESHOLD_KEV = 20.0          # pulse threshold of the Zero (unknown; 10-30 keV is plausible)
PARTICLES = 200_000           # photons per energy
ENERGIES = [60, 80, 100, 120, 150, 186, 200, 250, 300, 352, 400, 500, 609, 662, 800, 911, 1000,
            1250, 1461, 1764, 2000, 2614, 3000]   # keV

# H*(10)/fluence in pSv cm^2 (ICRP 74)
HS = np.array([[10,0.061],[15,0.83],[20,1.05],[30,0.81],[40,0.64],[50,0.55],[60,0.51],[80,0.53],[100,0.61],[150,0.89],
               [200,1.2],[300,1.8],[400,2.38],[500,2.93],[600,3.44],[800,4.38],[1000,5.2],[1500,6.9],[2000,8.6],[3000,11.1],[4000,13.4]])
def hstar(E_keV):
    return np.exp(np.interp(np.log(E_keV), np.log(HS[:, 0]), np.log(HS[:, 1])))

def materials():
    ps = openmc.Material(name='polystyrene'); ps.add_element('C', 0.9226, 'wo'); ps.add_element('H', 0.0774, 'wo'); ps.set_density('g/cm3', 1.05)
    pc = openmc.Material(name='polycarbonate')
    for el, w in (('C', 0.7558), ('H', 0.0555), ('O', 0.1887)): pc.add_element(el, w, 'wo')
    pc.set_density('g/cm3', 1.20)
    conc = openmc.Material(name='concrete')
    for el, w in (('H', .0221), ('C', .0025), ('O', .5749), ('Na', .0152), ('Mg', .0013), ('Al', .0200), ('Si', .3046),
                  ('K', .0100), ('Ca', .0430), ('Fe', .0064)): conc.add_element(el, w, 'wo')
    conc.set_density('g/cm3', 2.3)
    return ps, pc, conc

def response():
    ps, pc, _ = materials()
    a, b = 0.7, 0.85
    cube = openmc.model.RectangularParallelepiped(-a, a, -a, a, -a, a)
    case = openmc.model.RectangularParallelepiped(-b, b, -b, b, -b, b)
    world = openmc.Sphere(r=5.0, boundary_type='vacuum')
    scint = openmc.Cell(name='scintillator', fill=ps, region=-cube)
    shell = openmc.Cell(name='case', fill=pc, region=-case & +cube)
    void = openmc.Cell(name='void', region=-world & +case)
    geom = openmc.Geometry([scint, shell, void])
    half = b + 0.05; area = (2*half)**2
    rows = []
    for E in ENERGIES:
        s = openmc.Settings(); s.run_mode = 'fixed source'; s.photon_transport = True
        s.batches = 10; s.particles = PARTICLES // 10
        s.source = openmc.IndependentSource(
            space=openmc.stats.Box((-b-0.02, -half, -half), (-b-0.01, half, half)),
            angle=openmc.stats.Monodirectional((1.0, 0.0, 0.0)),
            energy=openmc.stats.Discrete([E*1e3], [1.0]), particle='photon')
        t = openmc.Tally(name='ph')
        edges = np.linspace(0.0, E*1e3*1.001, 401)
        t.filters = [openmc.CellFilter([scint]), openmc.EnergyFilter(edges)]
        t.scores = ['pulse-height']
        model = openmc.Model(geom, openmc.Materials([ps, pc]), s, openmc.Tallies([t]))
        d = f'run_{E}'; os.makedirs(d, exist_ok=True)
        sp = model.run(cwd=d, output=False)
        with openmc.StatePoint(sp) as st:
            prob = st.get_tally(name='ph').mean.ravel()      # probability per source photon in each deposit bin
        lo = edges[:-1]
        p_count = prob[lo >= THRESHOLD_KEV*1e3].sum()
        R = p_count*area                                      # counts per unit fluence, cm^2
        k = R/hstar(E)*1e6/3600
        rows.append((E, k)); print(f'{E:6.0f} keV  counts/fluence {R:.4f} cm2  k {k:.2f}')
    rows = np.array(rows)
    kcs = np.exp(np.interp(np.log(661.7), np.log(rows[:, 0]), np.log(rows[:, 1])))
    rows[:, 1] *= 16.0/kcs                                    # anchor to the spec: 16 cps per µSv/h at Cs-137
    np.savetxt('zero_response_openmc.csv', rows, delimiter=',', header='energy_keV,k', comments='', fmt='%.5g')
    print('wrote zero_response_openmc.csv (anchored to Cs-137 = 16)')

U_LINES = [(186.2,3.6),(242.0,7.3),(295.2,18.4),(351.9,35.6),(609.3,45.5),(768.4,4.9),(934.1,3.1),(1120.3,14.9),(1238.1,5.8),
           (1377.7,4.0),(1729.6,2.9),(1764.5,15.3),(2204.2,4.9),(1001.0,0.84)]
TH_LINES = [(209.3,3.9),(238.6,43.6),(241.0,4.1),(300.1,3.3),(338.3,11.3),(510.8,8.1),(583.2,30.4),(727.3,6.7),(794.9,4.3),
            (860.6,4.5),(911.2,25.8),(969.0,15.8),(1588.2,3.2),(2614.5,35.8)]
K_LINES = [(1460.8, 10.7)]
ACTIVITY = {'K-40': (K_LINES, 400.0), 'U/Ra series': (U_LINES, 40.0), 'Th series': (TH_LINES, 30.0)}   # Bq/kg

def room():
    if not os.path.exists('zero_response_openmc.csv'):
        sys.exit('run "python openmc_zero.py response" first')
    resp = np.loadtxt('zero_response_openmc.csv', delimiter=',', skiprows=1)
    _, _, conc = materials()
    L, W, H, t = 400.0, 500.0, 280.0, 20.0
    inner = openmc.model.RectangularParallelepiped(0, L, 0, W, 0, H)
    outer = openmc.model.RectangularParallelepiped(-t, L+t, -t, W+t, -t, H+t)
    for srf in (outer.xmin, outer.xmax, outer.ymin, outer.ymax, outer.zmin, outer.zmax):
        srf.boundary_type = 'vacuum'
    sph = openmc.Sphere(x0=L/2, y0=W/2, z0=100.0, r=25.0)
    det = openmc.Cell(name='detector', region=-sph)
    air = openmc.Cell(name='room', region=-inner & +sph)
    walls = openmc.Cell(name='walls', fill=conc, region=-outer & +inner)
    geom = openmc.Geometry([det, air, walls])
    Vsh = (L+2*t)*(W+2*t)*(H+2*t) - L*W*H; Vdet = 4/3*math.pi*25.0**3
    edges = np.logspace(np.log10(20e3), np.log10(3e6), 301)
    tot = dict(dose=0.0, cps=0.0)
    for name, (lines, A) in ACTIVITY.items():
        E = np.array([l[0] for l in lines]); Y = np.array([l[1] for l in lines])/100
        s = openmc.Settings(); s.run_mode = 'fixed source'; s.photon_transport = True; s.batches = 20; s.particles = 500_000
        kw = dict(space=openmc.stats.Box((-t, -t, -t), (L+t, W+t, H+t)),
                  energy=openmc.stats.Discrete(E*1e3, Y/Y.sum()), particle='photon')
        try:
            src = openmc.IndependentSource(constraints={'domains': [walls]}, **kw)
        except TypeError:                                     # older OpenMC
            src = openmc.IndependentSource(domains=[walls], **kw)
        s.source = src
        tl = openmc.Tally(name='flux'); tl.filters = [openmc.CellFilter([det]), openmc.EnergyFilter(edges)]; tl.scores = ['flux']
        model = openmc.Model(geom, openmc.Materials([conc]), s, openmc.Tallies([tl]))
        d = f'room_{name.split()[0].replace("/", "")}'; os.makedirs(d, exist_ok=True)
        sp = model.run(cwd=d, output=False)
        with openmc.StatePoint(sp) as st:
            flux = st.get_tally(name='flux').mean.ravel()      # track length per source photon in the detector cell
        photons_per_s = A*conc.density/1000*Vsh*Y.sum()
        phi = flux/Vdet*photons_per_s                          # fluence rate per bin, cm^-2 s^-1
        Ec = np.sqrt(edges[:-1]*edges[1:])/1e3
        R = np.exp(np.interp(np.log(Ec), np.log(resp[:, 0]), np.log(resp[:, 1]))) * hstar(Ec)*3600/1e6   # counts per fluence
        dose = (phi*hstar(Ec)).sum()*3600e-6; cps = (phi*R).sum()
        tot['dose'] += dose; tot['cps'] += cps
        print(f'{name:12s} {dose:.4f} µSv/h  {cps:.3f} cps  k {cps/dose:.1f}')
    print(f'total        {tot["dose"]:.4f} µSv/h  {tot["cps"]:.3f} cps  k {tot["cps"]/tot["dose"]:.1f}')

if __name__ == '__main__':
    {'response': response, 'room': room}.get(sys.argv[1] if len(sys.argv) > 1 else '', lambda: print(__doc__))()
