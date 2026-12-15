"""Fold simulated fluence spectra with the Zero response and H*(10); validate against reference
air-kerma coefficients; write compact results for the explorer."""
import numpy as np, json, math, xraylib as x

R = json.load(open('response.json'))
RE_, RI_ = np.array(R['E']), np.array(R['Riso'])          # counts per unit fluence (cm^2), threshold 20 keV, Cs-anchored
GAM = math.log(8.0/7.57)/math.log(1250/661.7)            # small tilt so that Co-60 also reads 8 (device dose correction)
HS = np.array([[10,0.061],[15,0.83],[20,1.05],[30,0.81],[40,0.64],[50,0.55],[60,0.51],[80,0.53],[100,0.61],[150,0.89],[200,1.2],[300,1.8],[400,2.38],[500,2.93],[600,3.44],[800,4.38],[1000,5.2],[1500,6.9],[2000,8.6],[3000,11.1],[4000,13.4]])
def hstar(E): return np.exp(np.interp(np.log(E), np.log(HS[:,0]), np.log(HS[:,1])))
def resp(E):
    r = np.exp(np.interp(np.log(np.maximum(E, 30)), np.log(RE_), np.log(np.maximum(RI_, 1e-12))))
    return np.where(E < 30, 0.0, r)
def tilt(E): return (np.maximum(E, 100)/661.7)**GAM        # device dose reading = true / tilt
# air mass energy-absorption coefficient (cm2/g): xraylib below 600 keV, NIST table above
AIRW = {6: .0001, 7: .7553, 8: .2318, 18: .0128}
NIST = np.array([[600, .02953], [800, .02882], [1000, .02789], [1250, .02666], [1500, .02547], [2000, .02345], [3000, .02057]])
def muen_air(E):
    out = np.empty_like(E)
    for i, e in enumerate(E):
        out[i] = sum(w*x.CS_Energy(Z, e) for Z, w in AIRW.items()) if e < 600 else np.interp(e, NIST[:,0], NIST[:,1])
    return out

def read_blocks(fn):
    blocks, cur = {}, None
    for line in open(fn):
        if line.startswith('#'):
            cur = line.split()[1] + ' ' + line.split()[2]; blocks[cur] = []
        else:
            blocks[cur].append([float(v) for v in line.split()])
    return {k: np.array(v) for k, v in blocks.items()}
def yields(s): return np.loadtxt(f'lines/{s}.txt', ndmin=2)[:,1].sum()/100

def fold(spec, S, tag=None):
    """spec: rows E, per-photon score (total, uncollided); S: photons/s normalisation; returns dict"""
    E, tot, unc = spec[:,0], spec[:,1]*S, spec[:,2]*S
    dose = (tot*hstar(E)).sum()*3600e-6                    # µSv/h, true H*(10)
    dev = (tot*hstar(E)/tilt(E)).sum()*3600e-6             # what the Zero would display
    cps = (tot*resp(E)).sum()
    kerma = (tot*E*1.602176634e-16*muen_air(E)*1000).sum()*3600*1e9   # nGy/h
    dose_u = (unc*hstar(E)/tilt(E)).sum()*3600e-6; cps_u = (unc*resp(E)).sum()
    return dict(dose=dose, dev=dev, cps=cps, kerma=kerma, k=cps/dev, k_unc=cps_u/dose_u, scat=1-(unc*hstar(E)).sum()/(tot*hstar(E)).sum(), E=E, phi=tot)

OUT = {}
# ---- soil half-space, per Bq/kg ----
soil = {s: read_blocks(f'out/soil_{s}.txt') for s in ('K', 'U', 'Th')}
per = {}
for s in ('K', 'U', 'Th'):
    for h in ('100', '3'):
        S = 1.6/1000*100*yields(s)        # photons /cm^2/s per Bq/kg (100 cm deep column)
        per[(s, h)] = fold(soil[s]['height '+h], S)
print('Validation, outdoor air kerma at 1 m per Bq/kg (reference UNSCEAR: K 0.0417, U 0.462, Th 0.604 nGy/h):')
for s in ('K', 'U', 'Th'): print('  %-3s %.4f nGy/h' % (s, per[(s,'100')]['kerma']))
# my line lists hold only the main lines; scale U and Th so the outdoor air kerma matches UNSCEAR
FIX = {'K': 1.0, 'U': 0.462/per[('U','100')]['kerma'], 'Th': 0.604/per[('Th','100')]['kerma']}
print('  line-completeness factors:', {k: round(v, 3) for k, v in FIX.items()})
def scaled(d, f):
    e = dict(d); 
    for k in ('dose', 'dev', 'cps', 'kerma'): e[k] = d[k]*f
    e['phi'] = d['phi']*f; return e
for key in list(per): per[key] = scaled(per[key], FIX[key[0]])
# ---- rooms, per Bq/kg ----
def shellV(t): L, W, H = 400, 500, 280; return (L+2*t)*(W+2*t)*(H+2*t) - L*W*H
room = {}
for mat, dens, t in (('conc', 2.3, 20), ('brick', 1.8, 24)):
    for s in ('K', 'U', 'Th'):
        b = read_blocks(f'out/{mat}_{s}.txt')
        S = dens/1000*shellV(t)*yields(s)
        for key, r, pos in (('sphere 0', 25, 'centre'), ('sphere 1', 4, 'wall')):
            V = 4/3*math.pi*r**3
            room[(mat, s, pos)] = scaled(fold(b[key], S/V), FIX[s])
print('Validation, concrete room centre per Bq/kg (reference RP 112 standard room: K 0.080, Ra 0.92, Th 1.1 nGy/h):')
for s in ('K', 'U', 'Th'): print('  %-3s %.3f nGy/h' % (s, room[('conc', s, 'centre')]['kerma']))

def combine(parts):  # list of (result, weight)
    d = {k: sum(r[k]*w for r, w in parts) for k in ('dose', 'dev', 'cps', 'kerma')}
    d['k'] = d['cps']/d['dev']
    d['share'] = {name: r['dose']*w/d['dose'] for (r, w), name in zip(parts, ('K-40', 'U/Ra series', 'Th series'))}
    E = parts[0][0]['E']; grid = np.unique(np.concatenate([r['E'] for r, w in parts]))
    phi = sum(np.interp(grid, r['E'], r['phi'], left=0, right=0)*w for r, w in parts)
    d['E'], d['phi'] = grid, phi
    d['scat'] = sum(r['scat']*r['dose']*w for r, w in parts)/d['dose']
    return d
MAT = {'soil': (400, 35, 30), 'concrete': (400, 40, 30), 'brick': (670, 50, 50), 'granite': (1200, 90, 80)}
SC = []
def add(name, d, note):
    d['name'], d['note'] = name, note; SC.append(d)
K, U, T = MAT['soil'];   add('Outdoors on typical soil, 1 m', combine([(per[('K','100')], K), (per[('U','100')], U), (per[('Th','100')], T)]), 'soil K 400, Ra 35, Th 30 Bq/kg')
add('Device lying on soil', combine([(per[('K','3')], K), (per[('U','3')], U), (per[('Th','3')], T)]), 'same soil, 3 cm above ground')
K, U, T = MAT['granite']; add('Granite paving, 1 m', combine([(per[('K','100')], K), (per[('U','100')], U), (per[('Th','100')], T)]), 'K 1200, Ra 90, Th 80 Bq/kg')
K, U, T = MAT['concrete']
add('Concrete room, centre', combine([(room[('conc','K','centre')], K), (room[('conc','U','centre')], U), (room[('conc','Th','centre')], T)]), '4 × 5 × 2.8 m, 20 cm walls; K 400, Ra 40, Th 30 Bq/kg')
add('Concrete room, 6 cm from a wall', combine([(room[('conc','K','wall')], K), (room[('conc','U','wall')], U), (room[('conc','Th','wall')], T)]), 'same room')
K, U, T = MAT['brick']
add('Brick room, centre', combine([(room[('brick','K','centre')], K), (room[('brick','U','centre')], U), (room[('brick','Th','centre')], T)]), '24 cm clay brick; K 670, Ra 50, Th 50 Bq/kg')
add('Brick room, 6 cm from a wall', combine([(room[('brick','K','wall')], K), (room[('brick','U','wall')], U), (room[('brick','Th','wall')], T)]), 'same room')
# radon daughters in room air: 50 Bq/m3 radon, equilibrium factor 0.4 -> 20 Bq/m3 of Pb-214 and of Bi-214
b = read_blocks('out/room_Rn.txt'); Vin = 400*500*280
Srn = 20e-6*Vin*yields('Rn')
rn = scaled(fold(b['sphere 0'], Srn/(4/3*math.pi*25**3)), FIX['U']); rn['share'] = {'radon daughters': 1.0}
add('Radon daughters in room air', rn, '50 Bq/m³ radon, equilibrium factor 0.4 (German average)')
b = read_blocks('out/fallout_Cs.txt')
cs = fold(b['height 100'], 0.1*0.851*10); cs['share'] = {'Cs-137': 1.0}   # 10 kBq/m2
add('Chernobyl Cs-137 in soil, 1 m', cs, 'per 10 kBq/m², relaxation depth 5 g/cm²')

COS_DOSE, COS_K = 0.030, 0.9   # µSv/h ionising cosmic component near sea level; k measured on your flights
print('\n%-34s %8s %8s %7s %6s %6s %7s' % ('scenario', 'µSv/h', 'cps', 'k', 'k+cos', 'k1st', 'scat%'))
for d in SC:
    kc = (d['cps']+COS_DOSE*COS_K)/(d['dev']+COS_DOSE) if 'radon' not in d['name'].lower() and 'cs-137' not in d['name'].lower() else None
    d['k_cos'] = kc
    print('%-34s %8.4f %8.3f %7.2f %6s %6s %6.0f%%' % (d['name'], d['dev'], d['cps'], d['k'], '%.1f' % kc if kc else '–', '', 100*d['scat']))
# per-series k with and without scatter (concrete room centre and soil)
print('\nk per series, scattered field vs primary lines only:')
SER = {}
for s in ('K', 'U', 'Th'):
    a, r = per[(s,'100')], room[('conc', s, 'centre')]
    SER[s] = dict(soil=a['k'], soil_unc=a['k_unc'], room=r['k'], room_unc=r['k_unc'])
    print('  %-3s soil %.2f (unscattered %.2f) | room %.2f (unscattered %.2f)' % (s, a['k'], a['k_unc'], r['k'], r['k_unc']))

# compact output: rebin spectra to 60 log bins, E*phi per bin
edges = np.logspace(np.log10(20), np.log10(3000), 61)
def rebin(E, phi):
    idx = np.digitize(E, edges)-1; out = np.zeros(60)
    for i, p in zip(idx, phi):
        if 0 <= i < 60: out[i] += p
    centers = np.sqrt(edges[:-1]*edges[1:]); width = np.log(edges[1:]/edges[:-1])
    return centers, out/width                                # fluence per unit ln E (cm^-2 s^-1)
res = []
for d in SC:
    c, y = rebin(d['E'], d['phi'])
    res.append({'name': d['name'], 'note': d['note'], 'dose': round(d['dev'], 4), 'doseTrue': round(d['dose'], 4), 'cps': round(d['cps'], 4),
                'k': round(d['k'], 2), 'kCos': round(d['k_cos'], 2) if d['k_cos'] else None, 'scat': round(d['scat'], 3),
                'share': {k: round(v, 3) for k, v in d['share'].items()}, 'spec': [round(v, 5) for v in y]})
json.dump({'E': [round(v, 1) for v in c], 'scenarios': res, 'series': SER,
           'resp': {'E': R['E'], 'kFront': R['kFront'], 'lo': R['lo'], 'hi': R['hi']}, 'tiltGamma': GAM, 'threshold': R['threshold']},
          open('sim_results.json', 'w'))
print('\nwrote sim_results.json')
