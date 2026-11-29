<p align="center">
  <img src="docs/trioslicer-icon.svg" width="128" height="128" alt="TrioSlicer icon">
</p>

# TrioSlicer

TrioSlicer is an Android-first front end for **CuraEngine, PrusaSlicer and OrcaSlicer** - importing,
preparing, slicing, previewing and sending 3D prints from a phone or foldable, through **OctoPrint**
or either **Klipper** host (**Phone Klipper**, or **PC Klipper** over Moonraker), modelling in
an embedded **Blender 3.6**, **SolidCraft**, or **build123d/OpenCASCADE CAD**, and scanning real-world
objects on-device with **EasyScan** and **3D Gaussian Splatting**. It runs on Android 10+ on **ARM64**
and nothing else - the engines are built for `arm64-v8a` alone - with all three slicers cross-compiled
for the phone together with their own upstream profile systems: CuraEngine **5.14.0**, PrusaSlicer
**3.0.0-alpha15** and OrcaSlicer **2.5.2**. Its most-tested baseline is a modified Creality Ender 3 V2.

> This is development software, not a complete Cura or PrusaSlicer replacement. Inspect every model, setting and generated G-code before printing.

## What it does

- **Slices on the phone, offline.** Three engines behind one switcher, each with its own settings and
  profile tree, and an accent colour that follows the active one: Cura (blue), PrusaSlicer (orange),
  OrcaSlicer (teal).
- **Saved profiles belong to one engine.** Print profiles and filaments are captured from, listed for
  and applied to the active engine, each behind its own type-and-range check, so the `Profiles &
  filament` sheet can only ever change the settings the running engine reads.
- **Takes the setup you already have.** Cura `.3mf` projects and `.curaprofile` files, PrusaSlicer
  `.ini` config bundles, OrcaSlicer presets and bundles, and models as STL, 3MF, STEP or IGES.
- **Handheld 3D scanner & live mesh in the app.** The **EasyScan** menu opens TrioSlicer's
  expanded [Easy Scanner](https://github.com/RawMechatronicsOrg/EasyScanner) workspace with an
  on-device **SuperVINS** visual-inertial odometry backend (XFeat/SuperPoint + LighterGlue on
  Snapdragon QNN NPU + Ceres sliding-window estimator + DBoW3 loop closure), live **Depth Anything 3**
  NPU depth and laser-line **TSDF** meshing, separate **Splat**, **Laser**, and **Fused** capture
  modes, focus-range auto-pause/auto-resume, a capture resolution selector, and manual Samsung
  Camera2 exposure controls. Camera-IMU calibration profiles are imported from the standalone
  [imucalib](https://github.com/tomppi/imucalib) companion app.
- **On-device 3D Gaussian Splatting & Splat/PLY files.** Capture **SuperVINS VIO**-posed frames
  in EasyScan (auto-starting VIO for metric motion-triggered capture and VIO-seeded SfM, with
  visual-only fallback), optionally mask objects on-device with **U2Net** on the Snapdragon NPU,
  reconstruct dense metric surface clouds with **Parallax SfM/MVS**, and train 3D Gaussian splats
  directly on the phone GPU with **Cross3DGS** (Vulkan). **More → Experimental → Splat/PLY files**
  lists all trained splats, laser clouds, and imported `.ply`/`.sog`/`.spz` files, opens all of
  them in the offline **Aholo** WebGL2 viewer, and includes **Convert to mesh (STL)** to turn
  splats or point clouds into flat Z-up STL meshes ready for the build plate.
- **Plate, viewer and preview.** Several models on the plate, packed by the app's own arranger
  (Auto arrange or Manual) or one at a time with a clearance check; move, rotate, scale, centre,
  lay flat and drop to bed the selected part; build-volume
  checks before slicing; OpenGL viewer; layer preview; nozzle-path view with speed-coloured beads.
- **Edits a sliced print without re-slicing.** Pause, filament change, temperature, fan, speed, flow,
  retraction, camera, message and guarded custom G-code, placed as layer events.
- **Automatic mesh leveling (AML)** for mriscoc firmware: the probe sequence covers the model footprint
  instead of the whole bed, so leveling takes seconds.
- **Drives a Klipper printer itself, from either end.** The board can be driven by a Klipper host
  running inside the app (**Phone Klipper**) or by a computer on the network running Moonraker
  (**PC Klipper**); the Print screen switches between them beside OctoPrint. Everything that
  belongs to the printer rather than the host - the saved calibrations, the bed meshes, the
  motion limits - can be compared between the two and copied one way or the other, and each
  file's date is shown so the newer setting is known. **KAMP** ships with the phone host, with a
  switch on its own screen in the printer's menus: when a start script measures no mesh of its
  own, the app inserts one before the first extruding move, and KAMP fits it to the printed area.
  The two G-code routes, Marlin for OctoPrint and Klipper for the hosts, are separate code with
  a guard that keeps them so.
- **Input shaping, measured with the phone.** The printer plays Klipper's own resonance sweep
  while the phone records itself as the accelerometer Klipper has not got, and the peaks that
  survive a change of position are the machine's rather than the phone's. Step by step in
  [docs/INPUT_SHAPING.md](docs/INPUT_SHAPING.md).
- **BumpMesh texturing, offline.** Planar, triplanar, cubic or cylindrical displacement mapping,
  100k-8M triangles.
- **Modelling with Blender 3.6 inside the app.** An AI agent drives the embedded engine over a local
  MCP socket, sees the same render you do, and hands the finished STL to the plate.
- **Parametric CAD, in the app.** A second modelling engine runs **build123d** on
  **OpenCASCADE** under the app's own Python, so a part is exact geometry rather than a mesh:
  real cylinders, fillets that are round, and a **STEP** file that carries design intent. It has
  its own **CAD** menu beside Blender's, and the assistant sees the engine it is driving there.
  It renders offscreen so you can see the result, and exports **SVG**, **DXF** and hidden-line
  technical drawings for flat parts.
- **An AI assistant on the plate.** It talks to a DeepSeek harness you run yourself: ask about the
  model, paint a region to show what should change, or have a photograph turned into a printable STL
  on a remote GPU box.
- **Smart Infill and build-process thermal FEA (filaSim)**, solved natively on the phone, offline.
- **Experimental overhang paths** - arc (Multiplex), wave and the smart overhang strategy, mutually
  exclusive and off by default.
- **OctoPrint**: encrypted authorization, upload, select, print, file browser, monitoring, webcam and
  guarded printer controls.

## Screenshots

<p align="center">
  <img src="docs/screenshots/plate.jpg" width="220" alt="Plate with a 3MF model loaded, sliced and ready to export">
  <img src="docs/screenshots/settings.jpg" width="220" alt="Print settings for the active engine">
  <img src="docs/screenshots/octoprint.jpg" width="220" alt="OctoPrint status with the printer power control">
  <br>
  <em>Plate &middot; print settings &middot; OctoPrint status, printer power included</em>
</p>

<p align="center">
  <img src="docs/screenshots/snap-fit.jpg" width="220" alt="Snap fit joints: a model split into a pair on the plate, three joints placed on the seam, and the joint panel open below">
  <br>
  <em>Snap fit: split a model into a pair, place joints on the seam, apply them - and edit or remove any joint afterwards</em>
</p>

<p align="center">
  <img src="docs/screenshots/layer-first.jpg" width="220" alt="Layer preview at the first layer">
  <img src="docs/screenshots/layer-mid.jpg" width="220" alt="Layer preview mid print, coloured by speed">
  <img src="docs/screenshots/nozzle-path.jpg" width="220" alt="Nozzle path view with travel moves">
  <br>
  <em>Layer preview (first layer, mid print) &middot; nozzle path</em>
</p>

<p align="center">
  <img src="docs/screenshots/shaping.png" width="220" alt="Shaping screen: the phone's own accelerometer measuring the resonance of the printer">
  <br>
  <em>Shaping: the phone is the accelerometer, and the printer's own sweep is the test</em>
</p>

<p align="center">
  <img src="docs/screenshots/modelling.jpg" width="220" alt="Modelling screen: the model with the agent's report in the chat below it">
  <img src="docs/screenshots/modelling-result.jpg" width="220" alt="The model the agent handed back, waiting on the plate">
  <br>
  <em>Modelling: the embedded Blender engine driven by the assistant &middot; what it handed back to the plate</em>
</p>

<p align="center">
  <img src="docs/screenshots/more.jpg" width="220" alt="More screen: configuration, the experimental tools and about">
  <br>
  <em>More: profiles, the printer and its G-code, the experimental tools</em>
</p>

## Install

Download the latest `TrioSlicer-<version>.apk` from the
[releases page](https://github.com/tomppi/trioslicer/releases).

Android 10+ on **arm64-v8a** only. The engines are 64-bit ARM, so an older 32-bit phone may accept
the install and then have no engine to run: check the device before downloading.

To check that a downloaded APK is ours (`apksigner` ships in the Android SDK's build-tools; the APK
carries a v2 signature, which `keytool -printcert -jarfile` cannot read):

```sh
apksigner verify --print-certs TrioSlicer-<version>.apk
```

The signer's certificate digest must be
`e4d88ac927ecb945e256e783ae431254785fd110fa9c78559f89d832128ea5d7` (older `apksigner` prints
the same digest as `E4:D8:8A:C9:...`; the bytes are what matter). The key itself, and how CI is
given it, are in [keystore/README.md](keystore/README.md).

## Importing your setup

The closest reproduction of a Cura setup comes from saving a **project** in Cura Desktop
(**File → Save Project…**, a `.3mf`) and using **Import settings from Cura project (.3mf)** in the
Settings tab: a project carries the machine definition, the quality and material settings and the
start/end G-code in one file. For print and filament settings alone, export a **profile**
(**File → Save Profile…**, a `.curaprofile`) and use **Import settings from Cura profile
(.curaprofile)**; when a profile has no machine definition the app falls back to its bundled Ender 3
V2 definitions. On the Prusa engine the equivalent is **Import settings from PrusaSlicer (.ini)**, and
OrcaSlicer presets and bundles import from the Orca settings sheet. Models import from the Plate's
**Import** menu (**Import model**: STL, 3MF, STEP or IGES).

Imported values become a persistent baseline: they stay in effect until you override them in the app,
and your overrides are tracked separately. Formula resolution is verified against the pinned
CuraEngine 5.14.0 resources, so projects from other Cura versions usually import - check the
resolved settings before a critical print.

## Current limitations

- Single extruder; no duplicate command or Cura plugins
- Multi-object plates slice on all three engines, but per-object cancellation needs PrusaSlicer or
  OrcaSlicer - CuraEngine emits no per-object markers - and one-at-a-time printing of several
  objects with an imported Cura profile is refused
- High-density models and fine FEA grids may exceed the Android heap; thermal FEA lacks transient conduction and creep
- Non-planar slicing and conical slicing buffer the full transformed G-code in memory, so very large or very dense prints can exhaust the Android heap and fail with an out-of-memory error
- Cura previews estimate bead widths from the extrusion delta (Cura G-code carries no width markers), so a previewed width can differ slightly from what the engine planned
- The APK is about 790 MB, carrying the embedded slicers, Blender, SolidCraft, OpenCASCADE/CAD,
  Cross3DGS Vulkan, and Snapdragon multi-SoC QNN NPU runtimes and ML models, so it is a large
  download and a large install
- On-device U2Net object masking and DA3 HTP depth run unsigned QNN HTP skeletons via `su` (root
  required); without root, scans still reconstruct and train unmasked, and multi-SoC QNN HTP/GPU
  delegates (Snapdragon V68–V81 + Adreno QNN GPU) accelerate SuperVINS front-end inference
- The AI assistant is a client to a DeepSeek harness you run yourself, and photo-to-3D additionally needs a GPU box; neither is bundled, and replies are read from a polling projection rather than streamed
- Snap-fit joints are verified in the app and in the geometry, not yet in plastic: no printed pair has
  been clicked together, so treat the clearances as something to tune rather than a finished fit. That
  covers both styles - the cantilever placed at a tap, and the wall lip's ring around the seam, whose
  **Engage** and **Tooth** sizes are the first numbers to move

## Reaching the app from another machine (the tailnet)

The engines behind the agent - Blender on 9876, the Python CAD engine on 9877, SolidCraft on 9878 -
listen on loopback by default. Turn on **Reachable on the network** in the CAD agent sheet and the
phone republishes all three on **its own address, tailnet first**, so an agent on a computer can
drive them without adb, without a cable, and with nobody at the desk.

Connecting is one paste: each row's **Copy** puts the address **and that engine's token** on the
clipboard as one line, after the fingerprint prompt -

    tcp://100.64.13.7:9878 token=<the engine's token>

On the Android side this is [TailSocks](https://github.com/bropines/tailsocks) in **root mode**: a
root daemon with a real kernel `tailscale0`, so the phone accepts inbound TCP like any Linux node -
the official userspace app cannot, which is why it needs a publish rule instead. [docs/TAILNET.md](docs/TAILNET.md)
is the full guide: root mode, the app's switch, `tailscale serve` for anything that is not an engine,
the four answers a probe can give, and the phone-as-a-client direction.

## Safety

Generated G-code is checked for valid extrusion temperatures, machine bounds, metadata and filename formatting before export, and remote printing requires explicit confirmation. Smart Infill and thermal FEA are engineering aids, not certified analyses — validate loads, constraints, material data, print orientation and safety factors before relying on them. Always verify the printer condition, model placement, build volume, temperatures, filament, first layer and custom G-code; terminal commands can move axes, heat the printer, modify firmware state or stop a print.

## Documentation

- [docs/TECHNICAL.md](docs/TECHNICAL.md) - building it, where the six engines come from, the verification tasks, CI, and how releases are signed
- [keystore/README.md](keystore/README.md) - the release key and how to verify a downloaded APK
- [Calibrating the input shaper with a phone](docs/INPUT_SHAPING.md)
- [AI_ASSISTANT.md](AI_ASSISTANT.md) and [BLENDER_MCP_INTEGRATION.md](BLENDER_MCP_INTEGRATION.md) - the harness the assistant talks to, and the embedded Blender engine
- [docs/TAILNET.md](docs/TAILNET.md) - reaching the app's engine bridges from another machine over a tailnet: TailSocks root mode, the app's **Reachable on the network** switch, the one-line hand-over, and what each probe answer means
- [docs/MCP_TOKEN_SECURITY.md](docs/MCP_TOKEN_SECURITY.md) - what an engine token grants, how to check one, and what was considered and declined
- [docs/KLIPPER_UI.md](docs/KLIPPER_UI.md) - the printer's screens, KAMP among them, and what each reads from klippy
- [docs/octoprint-integration.md](docs/octoprint-integration.md) and [docs/skills/](docs/skills/) - printer integration, and the assistant's skill files
- [webviewdp](https://github.com/tomppi/webviewdp) - a minimal Android WebView app that wraps a harness's own web UI for the same phone
- [docs/smart-infill.md](docs/smart-infill.md), [docs/non-planar.md](docs/non-planar.md), [docs/ui-style-guide.md](docs/ui-style-guide.md) - feature and UI notes
- [docs/gcode-correctness/](docs/gcode-correctness/) - one document per engine comparing the G-code this
  app produces against the real slicer, with the model, the preset and every difference found
- [CHANGELOG.md](CHANGELOG.md) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
- [EasyScan laser scanner](#easyscan-laser-scanner) - the bundled Easy Scanner app: where its
  hardware, calibration and usage instructions live

### Does it slice like the real thing?

The app does not reimplement these slicers - it runs them. CuraEngine and PrusaSlicer are the vendor
binaries, and the OrcaSlicer route is a headless driver over the same `libslic3r`, so with identical
settings the tool paths should be identical rather than merely similar. They are:

| engine | supports off | supports on |
|---|---|---|
| CuraEngine 5.14.0 | walls, skin and infill **exact** | exact, except **tree support** |
| PrusaSlicer 3.0.0-alpha15 | **0.9992** | **0.9696** - path length within 0.0002 % |
| OrcaSlicer 2.5.2 | **0.9776** | 0.9776 |

*(Similarity ratios above were measured on the prior 5.14.0-alpha.0 / 3.0.0-alpha11 / 2.4.2 baseline.)*

Every figure is measured against a control run of the reference against itself, because CuraEngine does
not reproduce its own output at the thread count it is given: two runs with identical arguments agree on
74.1 % of segments, and single-threaded they are byte-identical. Tree support is chaotic in the engine
itself - re-running the app's own engine on the same phone changes it while every wall, skin and infill
segment stays identical - so support is not a correctness signal for any slicer.

[docs/gcode-correctness/](docs/gcode-correctness/) has the models, presets, settings and every
difference; `scripts/compare-gcode.py` is the comparator.

## EasyScan 3D scanner & Gaussian splatting

The **EasyScan** menu starts TrioSlicer's expanded **Easy Scanner** workspace, built on
[RawMechatronicsOrg/EasyScanner](https://github.com/RawMechatronicsOrg/EasyScanner) v0.3.1
(Apache-2.0, source commit `90545c2`). TrioSlicer extends the upstream laser scanner with:

- **SuperVINS VIO backend**: XFeat/SuperPoint + LighterGlue feature front-end accelerated via
  Qualcomm QNN (multi-SoC HTP V68–V81 + Adreno GPU fallback), Ceres sliding-window visual-inertial
  estimator, and DBoW3 loop closure with pose-graph drift correction.
- **Live TSDF mesh & Depth Anything 3 (DA3) NPU**: Real-time laser + DA3 depth fusion with live
  3D mesh preview and focus-range auto-pause/auto-resume.
- **Separated Splat / Laser / Fused capture modes**: Dedicated workflows for pure 3D Gaussian
  Splatting (with selectable capture resolution), pure laser-line scanning, or fused laser + splat
  reconstruction, handing off directly to **SplatProto** (Parallax SfM/MVS + U2Net NPU masking +
  **Cross3DGS** Vulkan trainer).
- **Camera-IMU calibration**: Load Kalibr/Allan-variance calibration bundles exported by the
  standalone [tomppi/imucalib](https://github.com/tomppi/imucalib) app from the EasyScan
  Calibration screen.

Upstream hardware and laser-clamp documentation remains in RawMechatronicsOrg/EasyScanner:

- [README](https://github.com/RawMechatronicsOrg/EasyScanner#readme) - hardware overview and laser setup
- [printable ChArUco boards](https://github.com/RawMechatronicsOrg/EasyScanner/tree/main/charuco) and
  the [assembly](https://github.com/RawMechatronicsOrg/EasyScanner/tree/main/cad/assembly) with the
  parts list, including the laser clamp
- [docs](https://github.com/RawMechatronicsOrg/EasyScanner/tree/main/docs) for laser-plane and
  board calibration details

The sources live in [easyscanapp/](easyscanapp/) and [splatproto/](splatproto/), with full
third-party attribution and Apache-2.0 §4(b) modification notices in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## License

TrioSlicer is distributed under GNU AGPL-3.0-or-later because it links to CuraEngine. The embedded
BumpMesh and filaSim source are retained under `AGPL-3.0-only`. See
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

The bundled EasyScan workspace (easyscanapp/) is the Easy Scanner app under the Apache License
2.0; its full text ships as easyscanapp/LICENSE.txt and its attribution is in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

`SPDX-License-Identifier: AGPL-3.0-or-later`

The full text is in [`LICENSE`](LICENSE), and a complete copy of the GNU Affero General Public License
version 3 must accompany distributed builds. This program is distributed in the hope that it will be
useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
PARTICULAR PURPOSE.

UltiMaker, Cura and PrusaSlicer are trademarks of their respective owners; TrioSlicer is not an official
UltiMaker, Creality, Prusa Research or CNC Kitchen application.
