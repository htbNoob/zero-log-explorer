"""Compact gamma/X-ray table of every nuclide in the IAEA IsotopeBrowser database (MIT, IAEA NDS).
Output: iaea.json = {n:[names], h:[half-life text], s:[half-life s], L:[ 'E:I,E:I' ], d:[[[idx,branch],...]]}
Lines: G and X with E >= 20 keV and I >= 0.05 %, or the 3 strongest. d = short-lived daughters for equilibrium."""
import sqlite3, json, re, math, sys
db = sqlite3.connect(sys.argv[1])
q = lambda s, *a: db.execute(s, a).fetchall()
U = {'Y':31556926,'D':86400,'H':3600,'M':60,'S':1,'MS':1e-3,'US':1e-6,'NS':1e-9,'PS':1e-12}
def name(nucid, sym):
    m = re.match(r'(\d+)([A-Za-z]+?)(m\d*)?$', nucid)
    a, iso = m.group(1), m.group(3) or ''
    return f"{sym}-{a}{'m' if iso in ('m', 'm1') else iso}"
nuc = {}
for nucid, sym, hl, unit, hs in q("select nucid,symbol,half_life,half_life_unit,half_life_sec from nuclides"):
    if not hs or hs <= 0: continue
    nuc[nucid] = dict(id=nucid, name=name(nucid, sym), hs=hs, h=f"{hl} {unit.lower() if unit else ''}".strip())
# lines per parent (all decay modes; intensities are per 100 decays of the parent)
raw = {}
for p, typ, e, i in q("select parent_nucid,type_a,energy_num,intensity_num from decay_radiations where type_a in ('G','X') and energy_num>=20 and intensity_num>0"):
    raw.setdefault(p, []).append((e, i))
# the tables spell some isomers both '99TCm' and '99TCm1'; take one spelling per nuclide
def res(i):
    if i in nuc: return i
    if i + '1' in nuc: return i + '1'
    return i
lines = {}
for n in nuc:
    r = raw.get(n) or (raw.get(n[:-1]) if n.endswith('m1') else None)
    if r: lines[n] = r
# daughters with branching
dau = {}
for p, perc, d in q("select nucid,perc_num,daughter_nucid from l_decays where daughter_nucid is not null"):
    p, d = res(p), res(d)
    if p in nuc and perc and (d, perc/100) not in dau.get(p, []): dau.setdefault(p, []).append((d, perc/100))
def keep(L):
    L = sorted(L, key=lambda x: -x[1])
    k = [x for x in L if x[1] >= 0.1]
    return k if len(k) >= 3 else L[:3]
for k, L in lines.items():
    # merge duplicate energies (K-alpha1/2 listed separately)
    # the detector can't resolve anything; merge lines closer than 1 % (X-ray groups), intensity-weighted
    L = sorted(L); g = []
    for e, i in L:
        if g and e - g[-1][0] / g[-1][1] < 0.01 * e:
            g[-1][0] += e * i; g[-1][1] += i
        else: g.append([e * i, i])
    lines[k] = keep([(round(a / b, 1), b) for a, b in g])[:15]
# equilibrium daughters: shorter than parent/10 and at most 60 days
# isomers fed by a decay are not linked in l_decays (daughter = ground state); the common ones:
ISO = {'234TH': [('234PAm1', 0.9984)], '99MO': [('99TCm', 0.8775)], '125SB': [('125TEm', 0.232)],
       '137CS': [('137BAm', 0.944)], '109CD': [('109AGm', 1.0)], '87Y': [('87SRm', 0.987)],
       '113SN': [('113INm', 0.976)], '81RB': [('81KRm', 0.3)], '133XE': [], '242AMm': []}
for p, L in ISO.items():
    for d, b in L:
        d = res(d)
        if p in nuc and d in nuc:
            g = [x for x in dau.get(p, []) if x[0] == d[:len(d)-len(d.lstrip('0123456789'))] + d.lstrip('0123456789').rstrip('m1').upper()]
            dau.setdefault(p, []).insert(0, (d, b))
            # the ground-state branch keeps the rest
            gs = d[:-2] if d.endswith('m1') else d[:-1]
            dau[p] = [(x, (bb - b) if x == gs else bb) for x, bb in dau[p]]
def near(L1, L2):  # daughter's main line already listed under the parent?
    if not L1 or not L2: return False
    e = max(L2, key=lambda x: x[1])[0]
    return any(abs(e - x[0]) < 0.3 for x in L1)
def chain(head, p, br, depth, out):
    if depth > 12: return
    Th = nuc[head]['hs']
    for d, b in dau.get(p, []):
        if d not in nuc or b <= 0: continue
        Td = nuc[d]['hs']
        if Td > min(Th/10, 60*86400): continue
        if near(lines.get(p), lines.get(d)): continue
        f = br*b*Th/(Th-Td)
        out[d] = out.get(d, 0) + f
        chain(head, d, f, depth+1, out)
need = set(n for n in nuc if n in lines)
D = {}
for p in list(nuc):
    if nuc[p]['hs'] < 60: continue
    o = {}; chain(p, p, 1.0, 0, o)
    o = {d: f for d, f in o.items() if d in lines and f > 1e-4}
    if o: D[p] = o; need |= set(o) | {p}
order = sorted(need, key=lambda n: (int(re.match(r'\d+', n).group()), n))
idx = {n: i for i, n in enumerate(order)}
out = dict(n=[], h=[], s=[], L=[], d=[], v=[])
for n in order:
    o = nuc[n]
    out['n'].append(o['name']); out['h'].append(o['h']); out['s'].append(float('%.4g' % o['hs']))
    out['L'].append(','.join(f"{e:g}:{float('%.3g'%i):g}" for e, i in lines.get(n, [])))
    out['d'].append([[idx[d], float('%.4g' % f)] for d, f in sorted(D.get(n, {}).items(), key=lambda x: -x[1])])
    out['v'].append(1 if o['hs'] >= 60 else 0)   # listed on its own (half-life >= 1 min)
json.dump(out, open('iaea.json', 'w'), separators=(',', ':'), ensure_ascii=False)
print(len(order), 'nuclides,', sum(out['v']), 'listed;', len(D), 'with daughters;', round(len(json.dumps(out, separators=(',', ':'), ensure_ascii=False))/1024), 'KB')
for t in ['Tc-99m','Sn-113','Mo-99','Ce-144','Cs-137','Co-60','K-40','Am-241','Ra-226','U-238','Th-232','Ru-106','Ba-137m','I-131','Eu-152','U-235','Pa-234m','Am-242m']:
    i = out['n'].index(t)
    print(t, out['h'][i], out['L'][i][:110], [(out['n'][j], f) for j, f in out['d'][i]][:8])
