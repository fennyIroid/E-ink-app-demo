# Writing Pad — Handwriting POC (Stage 1–2)

Native Kotlin handwriting proof of concept for the client's E-Ink educational tablet
(target: Viwoods AiPaper Pro, MT8189, Android 16, 1920×2560 E-Ink, EMR pen).

POC scope (spec §8): one writing canvas, pen/pencil/marker + eraser, thickness, pressure,
undo/redo, clear page (with confirmation), save and reopen, convert-to-text, manual refresh,
developer diagnostics with performance logging. The app uses no Viwoods software and no
undocumented interfaces.

## Build & install

```bash
./gradlew :app:assembleDebug            # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest        # storage format, undo/redo, eraser, lasso, stroke builder
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17+ and Android SDK 37. `minSdk` is 29 (the floor for the front-buffered renderer).
The first launch of a **debug** build takes about 10–16 s on the device because of ART bytecode
verification. Use a release build when measuring startup.

## Architecture (MVVM)

```
com.example.einkdemo
├── MainActivity / EInkDemoApp      entry point; flushes autosave in onStop
├── di/AppContainer                 manual DI; hardware-specific parts are swapped here only
├── domain/                         pure Kotlin, unit-tested on the JVM
│   ├── model/                      Stroke (packed points), Bounds, BrushType, EditorTool, PageSpec…
│   ├── engine/                     StrokeBuilder, PageEditor (undo/redo commands),
│   │                               StrokeHitTester (eraser), LassoSelector
│   └── selection/                  SelectionExport + AiSelectionAdapter (future "Ask AI")
├── data/
│   ├── local/db/                   Room: notebook + page metadata
│   ├── local/file/                 StrokeCodec (versioned binary format), StrokeFileStore (AtomicFile)
│   ├── repository/                 NotebookRepository, PageAutoSaver (conflated background saves)
│   └── preferences/                EditorSettings (tools, widths, dev switches)
├── input/                          StylusInputAdapter (palm rejection, history, eraser), InputCapabilities
├── rendering/                      StrokeRenderer, PageRasterCache (region updates), PageViewport
├── eink/                           EinkDisplayAdapter interface + GenericEinkDisplayAdapter
├── recognition/                    HandwritingRecognizer + ML Kit Digital Ink implementation
├── diagnostics/                    PerformanceMonitor, SystemStats, PerfLogExporter (CSV)
└── ui/
    ├── theme/                      monochrome, ripple-free E-Ink theme
    └── writing/                    WritingScreen (View), WritingViewModel, WritingUiState
        ├── canvas/                 InkCanvasView + InkController (pen path), FrontBufferedInkOverlay
        └── components/             toolbar, dialogs, diagnostics panel
```

These modules correspond to the components in spec §6:

| Spec module | Implementation |
|---|---|
| Stylus Input Adapter | `input/StylusInputAdapter` |
| Stroke Engine | `domain/engine/*`, `domain/model/Stroke` |
| Rendering Engine | `rendering/*`, `ui/writing/canvas/InkController` |
| E-Ink Hardware Adapter | `eink/*` |
| Tool Manager | `data/preferences/EditorSettings`, toolbar |
| Gesture Manager | palm/finger handling in `StylusInputAdapter`, lasso in `InkController` |
| Notebook Manager / Local Storage | `data/repository/*`, `data/local/*` |
| Recognition Adapter | `recognition/*` |
| AI Selection Adapter | `domain/selection/SelectionExport` (interface only) |

### Pen path (latency-critical)

```
MotionEvent ─► StylusInputAdapter ─► InkController ─► StrokeBuilder
                (stylus only, all historical samples,    │
                 cancel on ACTION_CANCEL/FLAG_CANCELED)   ├─► live stroke drawn over the raster each frame
                                                          │   (or front-buffer overlay in comparison mode)
                                       pen up ──────────► ├─► raster cache: append stroke (region only)
                                                          └─► ViewModel.onStrokeCompleted ─► PageEditor ─► autosave (IO)
```

- The pen path does no database, file, recognition or network work, and no Compose recomposition.
  The ViewModel only receives completed gestures.
- The eraser and undo/redo change stroke data. The canvas then re-renders only the changed
  rectangle from that data (it never paints white over ink).
- Live ink and re-rendered ink go through the same `StrokeRenderer` segment geometry, so
  handwriting looks the same after a full refresh.

### Storage

- Each page's strokes are stored in `files/notebooks/<notebookId>/<pageId>.ink`, using the
  versioned binary format documented in `StrokeCodec`. It holds the id, brush, colour, base width,
  pressure flag, timestamps, bounds, and per point x, y, pressure, tilt, orientation and time offset.
- Coordinates are in a page space of 1500 × 2000 units that does not depend on display
  resolution or orientation.
- Writes are atomic (`AtomicFile`: write, fsync, rename). Unreadable files are quarantined,
  never overwritten.
- Autosave runs about 250 ms after each change, off the main thread. Requests are conflated and
  outstanding changes are flushed in `onStop`.
- Room holds only notebook and page metadata, so cloud sync can be added later without changing
  the stroke format.

## Hardware findings (AiPaper Pro, firmware 3.16.1, API 36)

| Item | Finding | Impact |
|---|---|---|
| Pen digitizer | `Wacom I2C Digitizer`, separate from the finger panel (`cyttsp5_mt`) | Pen and finger are told apart reliably by tool type |
| Pressure | Raw range is 0–4095, so **4,096 levels reach Android** (the spec sheet says 8,192). Over 800 distinct levels were seen in real writing | Pressure-sensitive width works |
| Tilt / orientation | Reported (`AXIS_TILT` 0–90°, orientation ±π) | Stored per point |
| Motion ranges | Registered under the combined source `TOUCHSCREEN \| STYLUS` | `getMotionRange(axis, SOURCE_STYLUS)` misses them, so the app matches with `isFromSource` |
| Batched input | About 37% of samples arrive as historical samples | All historical points are consumed |
| Finger vs. pen | The system drops finger touches while the pen is hovering | Built-in palm rejection works; toolbar taps are also ignored while the pen hovers |
| Display | 85 Hz vsync, `ro.eink.type=SoftSolution` (software E-Ink pipeline) | Normal Android rendering reaches the panel and only changed pixels refresh |
| Panel refresh mode | User setting in quick settings → **Refresh mode**: *Best Display* (default, slow greyscale waveform), *Fast Mode*, *Quick Refresh* | **Biggest single factor in pen latency.** In *Best Display*, every pen update waits for the slow waveform, whichever renderer is used. Use **Fast Mode** for writing |
| Vendor display services | `EinkMessageHandler`, `com.viwoods.refresh.service` exist | **Not used** (undocumented Viwoods interfaces, spec rule 2) |
| Google Play Services | Present | ML Kit model download should work. This is not yet verified on the device |

App-side input→draw latency (standard canvas, real pen) measured **16.4 ms average and 31 ms p95**.
This excludes panel waveform time. Measure end-to-end latency with a high-speed camera (spec §9).

## Using the POC

> **Device setup for writing tests:** pull down quick settings and set **Refresh mode → Fast Mode**
> while the app is open. *Best Display* makes ink appear noticeably late. This is a user/device
> setting; the app never writes it, because the setting keys are undocumented Viwoods interfaces.
> Record which refresh mode was used for each latency test (spec §9).

- **Pen / Pencil / Marker**: write. The slider sets the width; **Pressure** toggles
  pressure-sensitive width for the pen and pencil.
- **Eraser**: erases whole strokes; the slider sets the eraser size. The pen's hardware eraser
  end or side button also erases, if the pen reports one.
- **Select**: draw a lasso around handwriting, then **Convert selection**. With no selection,
  **Convert to text** converts the whole page. The result is editable, has alternatives and can be
  copied. The original ink is kept.
- **Undo / Redo / Clear** (Clear asks for confirmation and can be undone). **Refresh** forces a
  full anti-ghosting refresh.
- **Save** flushes to disk immediately (autosave is always on). **Notes** lets you create, rename
  and open notes, and **Reopen from storage** reloads the page from disk to prove persistence.
- **Fast ink** (Diag, on by default) draws ink as pure black pixels with no grey anti-aliased
  edges, so the panel can use its fast black/white update. **Prediction** (Diag, on by default)
  uses `androidx.input` motion prediction to draw slightly ahead of the pen (Standard mode only).
- **Diag** shows the diagnostics panel:
  - pen capabilities and live values (pressure, tilt, buttons, hover, rejected touches, cancels)
  - latency and draw timings, and partial/full refresh counts and display mode
  - CPU, memory, battery and temperature
  - test switches: *Standard / Front-buffer* render mode, *Finger ink* (for emulator testing),
    and the auto full-refresh interval
  - **Export log** writes a CSV file. Collect it with
    `adb pull /sdcard/Android/data/com.example.einkdemo/files/perf-logs/`

The first Convert downloads the English ML Kit model (about 20 MB, needs internet once).
After that, recognition runs offline.

## Known limitations & vendor dependencies

1. **No vendor E-Ink SDK yet.** Partial refresh happens implicitly through region invalidation.
   A full refresh is a black/white flash of the canvas. Display modes (writing vs. reading) are
   tracked and logged but cannot change the panel waveform. Fast-writing acceleration needs the
   vendor SDK. Plug it in at `eink/EinkAdapterFactory` by implementing `EinkDisplayAdapter`;
   nothing else changes.
2. **Render modes (measured 2026-12-01, Fast Mode, 16 injected strokes per mode, app-side
   input event → draw finished; `adb logcat -s EInkPerf`):**

   | Mode | p50 | avg | p95 |
   |---|---|---|---|
   | Canvas front buffer (`CanvasFrontBufferedRenderer`) | 2 ms | 2.3 ms | 5 ms |
   | OpenGL front buffer (`GLFrontBufferedRenderer`) | 2 ms | 2.9 ms | 7 ms |
   | Jetpack Ink (`InProgressStrokesView`, via its `LatencyDataCallback`) | 6 ms | 7.0 ms | 16 ms |
   | Standard canvas | 13 ms | 13.7 ms | 26 ms |

   Mid-stroke screenshots confirmed that all four modes place live ink under the pen. The OpenGL
   mode needs the bottom-up ortho projection (`orthoM(0, w, 0, h)`), because a top-left projection
   drew it mirrored. Panel waveform time dominates in every mode, so confirm with the camera test.
3. **Eraser is whole-stroke only**, as the spec allows for the POC. Partial-stroke erasing
   comes after the architecture is validated.
4. **Recognition has not been verified on this firmware**: model download, offline behaviour and
   accuracy still need checking. Do not quote accuracy figures until the labelled sample set has
   been run (spec §4). Maths is out of scope for this engine and must be evaluated separately.
5. **Single page per note.** Page navigation, backgrounds UI, PDF import/export and zoom belong
   to Stage 4. The model and storage already support them: `PageBackground` exists and the page
   coordinate space is fixed.
6. **Latency figures are app-side only** (input event → frame recorded). Panel latency must be
   measured with a camera.
7. The stylus side-button mapping (`BUTTON_STYLUS_PRIMARY` = erase) is untested; the diagnostics
   panel shows whether the pen reports buttons or an eraser tool type.
