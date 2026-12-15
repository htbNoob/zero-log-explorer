# Simulations behind the explorer's "Simulations" tab

Two independent ways to model the Radiacode Zero and everyday radiation fields.

## 1. Built-in Monte Carlo (what produced the numbers in the app)

A small photon transport code in C: photoelectric absorption and Compton scattering
(Klein–Nishina angles), cross sections from xraylib (Klein–Nishina above 800 keV),
no Rayleigh scattering or pair production, electrons deposit locally.

```
pip install xraylib numpy
python gen_xs.py                       # material tables -> xs.txt
gcc -O3 -o mc mc.c -lm
# detector scan (0 = frontal beam, 1 = isotropic) -> det_0.txt, det_1.txt
for g in 0 1; do for E in 30 40 50 60 70 80 90 100 120 140 160 186 200 239 250 300 352 400 500 511 609 662 750 800 911 1000 1120 1250 1461 1500 1764 2000 2204 2614 3000; do ./mc det $E 2000000 $g; done > det_$g.txt; done
python response.py                     # k(E), threshold 20 keV, anchored to Cs-137 = 16 -> response.json, zero_response_simulated.csv
mkdir -p out
for s in K U Th; do ./mc half lines/$s.txt 20000000 soil 1.6 0 100 100 3 > out/soil_$s.txt; done
for s in K U Th; do ./mc room lines/$s.txt 40000000 2.3 20 0 > out/conc_$s.txt; done
for s in K U Th; do ./mc room lines/$s.txt 40000000 1.8 24 0 > out/brick_$s.txt; done
./mc room lines/Rn.txt 20000000 2.3 20 1 > out/room_Rn.txt
./mc half lines/Cs.txt 20000000 soil 1.6 1 5 100 3 > out/fallout_Cs.txt
python analyze.py                      # folds everything, prints validation, writes sim_results.json
```

Validation printed by `analyze.py`: outdoor air kerma per Bq/kg against UNSCEAR
(K-40 0.0417, U series 0.462, Th series 0.604 nGy/h) and the EU standard concrete room.
The uranium and thorium line lists hold only the main lines and are scaled to those references.

## In the app

`mcw.js` is the same transport code in JavaScript. The app runs it in a background Web Worker
(Simulations tab → Simulation lab): point sources behind shields with thickness scans, ground,
rooms, single walls (importance-sampled over the wall face) and a detector re-simulation with
your own threshold and case thickness. It reproduces the C results within 1–2 %.

## 2. OpenMC (full physics, run on your own computer)

`openmc_zero.py` builds the same detector and room in OpenMC with its pulse-height tally.
OpenMC is not on PyPI: `conda install -c conda-forge openmc`, then download a cross-section
library from openmc.org and set `OPENMC_CROSS_SECTIONS`.

```
python openmc_zero.py response   # -> zero_response_openmc.csv (energy_keV,k)
python openmc_zero.py room       # dose rate, count rate and k in a concrete room
```

Import `zero_response_openmc.csv` in the app under Energy calibration → Import curve.
The script was written alongside the built-in code but has not been run against OpenMC yet.

## Unknowns worth measuring

- The pulse threshold (assumed 20 keV, band 10–30 keV) controls everything below ~150 keV.
- The firmware's dose correction: the physics gives Co-60 = 7.6 when Cs-137 = 16; the spec says 8.
  The app applies a small tilt (k × (E/662 keV)^0.09) so both spec points hold.
- A KCl measurement (1461 keV, k ≈ 6.3–6.7 predicted) is the cleanest check of the high-energy end.
