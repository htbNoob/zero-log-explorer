# Zero log explorer

An offline Android app (and single HTML page) for analysing CSV exports from a
Radiacode Zero. It works out **k = count rate ÷ dose rate** for any time window,
subtracts background, turns k into an equivalent photon energy, and plots
the timeline, k over time, count rate against dose rate, the daily cycle and a
count-rate histogram. It also finds episodes above background on its own.
The **Live** tab records straight from the device over Bluetooth or USB and
calibrates the energy model with known sources. The **Geo** tab finds spots that
stand out along tracks recorded with the Radiacode app.

The whole tool is `app/src/main/assets/index.html`. The Android part is a thin
WebView wrapper around it.

## Build the APK on GitHub

1. Create a new repository and push this folder to its `main` branch.
2. GitHub Actions runs **Build APK** on its own (Actions tab). It takes about 3–5 minutes.
3. Open the finished run and download **zero-log-explorer-apk** under *Artifacts*.
   It arrives as a zip; the APK is inside.
4. Easier on a phone: push a tag, for example `git tag v1.0 && git push --tags`.
   The APK then also appears on the repository's **Releases** page.
5. On the phone, allow installing from your browser or file manager when Android asks.

It is a debug build, signed with GitHub's throwaway debug key. That is fine for
your own phone. If you install a build from a different runner later, Android
may ask you to uninstall the old one first, because the debug key changes.

No Gradle wrapper is checked in. The workflow installs Gradle 8.11.1 itself.
To build locally, use Android Studio (open the folder) or any Gradle ≥ 8.9 with
the Android SDK: `gradle assembleDebug`.

## Using the app

- **Open CSV** picks one or more exports; **Add CSV** merges more files into the loaded
  log (overlapping records are de-duplicated).
- You can also **share** a CSV to the app from a file manager or **open** it with the app.
- Drag across the timeline to zoom, then **Analyze visible range** or
  **Use visible range as background**. Tap an episode to jump to it.
- **Save binned table** writes the k-per-bin table as CSV. **Copy** puts it on the clipboard.
- **Smaller rises** (in the Episodes table) finds rises far below the episode threshold, such as a weak sample:
  windows of 3 records to about 4 h are compared with the time before and after, and must stand out from both.
  The significance is a Li-Ma likelihood ratio, widened by the log's own excess scatter; the edges are the
  best-fitting change points. At the default 5 σ, simulated pure noise gives about 0.6 false hits in 66 days
  (15 at 4 σ). A rise of 0.3 cps for 24 minutes over 1.17 cps was always found in 300 simulations, 0.2 cps in 83 %.
  Rain, airing a room or a move to a place with other walls are real rises too, so only your notes identify a sample.
  Each rise is also its own steady stretch.
- The timeline's smoothing is centred on each record, so changes appear at the right time.
- **Steady stretches** splits the log wherever the count rate steps to a new level
  and groups stretches that look alike into **places** (coloured strip under the timeline).
  Tapping a stretch analyses it against what came before and after.
- **k distribution** histograms k (or energy) over short intervals and compares the spread with pure counting noise.
- **Dose counter check**: for windows with at least 1 µSv, the summary also shows the mean dose rate and raw k
  from the device's own dose counter, which is independent of the rate records.
- Many dose readings are exactly zero at low count rates, and their plain mean then reads too high. A checkbox
  under Background applies an experimental correction. It is off by default: see below.
- **Single line or natural mix?** fits the slope of count rate against dose rate and scores
  about 80 common gamma emitters (searchable, or type your own lines; optionally all
  IAEA nuclides with a half-life over an hour) against natural mixes.
- **Simulations** tab: a Simulation lab that runs the Monte Carlo inside the app (shields, ground, rooms, walls,
  detector threshold), overlays on the k distribution and scatter plot, Monte Carlo results for soil, concrete, brick, granite, radon and Cs-137 fallout,
  and a simulated detector response that is used for k → energy by default. The code and an
  OpenMC script are in `simulation/`.
- The **Isotopes** and **Formulas and limits** tabs are offline reference pages with
  gamma lines, German dose limits (StrlSchG/StrlSchV) and small calculators.
- Calibration points are stored on the device. **Add analysis window as point**
  turns a measurement of a known source into a calibration point; type in its energy.

## Live tab

- **Find Bluetooth devices**, tap your Radiacode, then **Start**. Close the official
  Radiacode app first: the device talks to one app at a time. Android asks for the
  Bluetooth permission once (on Android 11 and older, Location must be on for scans).
  **USB** works with a USB-OTG cable or adapter.
- Two analogue meters (count rate and dose rate, auto-ranging, logarithmic or fixed
  ranges, optional Geiger clicks), a time chart, k over the whole recording and the last
  60 s, and a histogram of k per block (5–60 s) with an energy axis.
- **Phases**: tap *Background* while the source is away, then *Source*. k is shown net of
  the background phase (or of the loaded log's background).
- **Export CSV** writes the recording in the Radiacode export layout, so it also opens in
  the Analysis tab (**Open in Analysis** does that directly). **Export PNG** saves meters,
  histogram and time chart as one picture. The screen stays on while recording.
- **Demo device**: a simulated Radiacode that speaks the same protocol, to try everything
  without hardware.
- **Calibration**: pick the source (presets such as KCl, an Am-241 smoke detector, a thorium
  mantle, uranium glass, or any of about 1,200 nuclides from the IAEA database), record
  background and source, and save the point. **Fit and use** fits the detector model's pulse
  threshold, energy tilt and scale to all saved points, stores the result on the phone and
  uses it for every k → energy conversion. **Reset to default model** (also next to the energy
  model list in the Analysis tab) returns to the simulated response; the last calibration stays
  selectable.

The data protocol is the one the open-source community decoded for the RadiaCode-10x
([cdump/radiacode](https://github.com/cdump/radiacode),
[bsharper/radiacode.js](https://github.com/bsharper/radiacode.js), both MIT). Radiacode has
not published the Zero's protocol. If the Zero differs, the connection fails cleanly and
**Connection log → Copy log** shows the services and replies the device offered.

The Bluetooth and USB code is `DeviceLink.java`; it only moves bytes. Framing, commands and
decoding are in the page's JavaScript.

## Geo tab

- **Open track** reads tracks recorded by the Radiacode app (`.zrctrk`, a zip, or the `.rctrk` inside it).
  You can also share or "open with" a track into the app. Several tracks can be opened together.
- Every reading is compared with the median of the readings in the hours before it (adjustable, 0.5–4 h,
  ending 5 minutes earlier). Only readings taken the same way count: in a vehicle (GPS speed above
  22 km/h) or on foot, because a car body shields part of the ground radiation. With too little history
  the rest of the same session is the reference.
- The noise is measured on the track itself (robust spread of the readings around their reference), so the
  threshold in σ already allows for the device's smoothing. Runs of readings above it become candidate spots.
- For each candidate: time, duration, peak against reference, k and energy when the dose reading rose enough,
  the place (where the reading climbed fastest while moving, the average position while standing), GPS
  accuracy, whether other visits to the same place also read high, and links to Google Maps,
  OpenStreetMap and the Safecast map.
- A map of each session (no map tiles, so it works offline) coloured by count rate, and a time chart with
  reference and threshold.
- **Save spot** keeps a candidate on the phone, with a note, to go back to later. Saved spots export as CSV
  or GPX (opens in map apps such as OsmAnd or Organic Maps).
- Track times are UTC in the file and shown in the phone's time zone; DoseRate is read as µR/h
  (1 µR/h = 0.01 µSv/h), with a selector if a file uses another unit.

**Official station** (per spot, or for a whole session) compares with the nearest station of the German
federal network (BfS ODL, about 1,700 stations, open data). The app downloads the whole station list (cached
for 30 days) and picks the nearest station itself, so no position leaves the phone; only the station id and a
time window are requested. The BfS keeps hourly values for 7 days and daily values for a year. Within a week
the app checks whether the station rose at the same hour (rain or snow washing radon daughters down, a
regional effect); for older tracks it shows the daily level.

The IAEA's worldwide map (IRMIS) is only open to national authorities. Outside Germany the app links the EU's
EURDEP map (about 5,500 official stations, last 35 days, no open interface) and Safecast's crowd-sourced map.

## Nuclide data

The line database ("Every gamma emitter (IAEA)" in the Isotopes tab and the source test, the
calibration source picker and the simulation lab) comes from the IAEA
[IsotopeBrowser](https://github.com/IAEAOrg/IsotopeBrowser) database (MIT licence, © IAEA
Nuclear Data Section): gamma and X-ray lines ≥ 20 keV, groups closer than 1 % merged, with
short-lived daughters (half-life under a tenth of the parent's and under 60 days) in
equilibrium. `tools/iaea_export.py` rebuilds it from `nuclides.db`.

Files never leave the phone. The app has the internet permission for one purpose: the official-station
comparison, which contacts only `www.imis.bfs.de` (the native `httpGet` in `MainActivity` refuses any other
host) and only when you tap the button. The page itself is blocked from all network loads.

## How the numbers are computed

- Each rate record is weighted by the time since the previous record. After a gap of more than
  3× the typical interval it counts as one typical interval. Short alarm bursts therefore don't dominate.
- Uncertainties come from record-to-record differences, so slow real changes
  aren't counted as noise, with a Poisson floor on the count rate. For the dose rate, the device's reported
  error (at least the log's typical record noise) enters with the weight of three record pairs, so one record
  or a few equal ones never get a zero uncertainty. Repeated identical readings, and readings within 10 s of
  each other, don't count as independent.
- The zero correction assumes normal noise cut off at zero. A 66-day log does not support that: over 238
  matched intervals (1,514 h) the plain mean is 4.0 ± 0.7 % above the device's dose counter and the corrected
  one 9.5 % below. Above about 1 cps both agree with the counter within 1–2 %; below 0.8 cps (40 % zeros) the
  plain mean is 31 % too high and the corrected one far too low. Trust the dose counter there.
- Records with only a count rate or only a dose rate (split alarm records) are joined when their time stamps
  match, otherwise left out of the averages and counted in the status line. Level-2 alarms appear as events
  with their peak.
- Net k = (cps − cps_bg) / (dose − dose_bg). It is shown only when the net dose
  is above 2σ.
- Energy: by default the simulated detector response (pulse threshold 20 keV,
  scaled to the device's stated 16 cps per µSv/h at Cs-137 and tilted to 8 at Co-60);
  alternatively a power law through calibration points, an imported curve, or your
  Live-tab calibration. Outside the calibrated range the energy is
  an extrapolation. Below 100 keV the device's dose reading is not calibrated.
- Order and intervals come from the CSV's `Timestamp` column, a continuous clock, so the repeated hour at the
  end of summer time stays in order. Times are shown as in the local `Time` column.

## Editing the page

`index.html` is self-contained. The first `<script>` block is the
[uPlot](https://github.com/leeoniya/uPlot) 1.6.32 charting library (MIT licence,
© Leon Sorokin), and the second is the app. You can open the file in any
desktop browser to test changes before pushing.
