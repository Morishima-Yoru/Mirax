# Windows display topology during Miracast attach (research, 2026-10-23)

## 2026-10-24 observation update

### Unchanged supplied-configuration acceptance — 08:15 +08:00

A fresh complete one-HDMI/three-mode query was passed unchanged to a single native `SDC_VALIDATE | SDC_USE_SUPPLIED_DISPLAY_CONFIG | SDC_VIRTUAL_MODE_AWARE` (`0x8060`) call; it returned zero. Before/after complete path and mode digests matched, and independent desktop/foreground/input checks were unchanged. Terminal evidence is `resume-ee61dd56/display-validation-idle-02-attempt.json` (`174682cad644ea8e3d324b149fd73d7ab3a7b1bb26379aff1f67d94dab8e08ed`). This confirms that the native API accepted that unchanged configuration at that instant, not that a moved two-path proposal will work or that a separate process can restore HDMI. No APPLY, target removal or Cast occurred. The historical three-path observations and endpoint-ownership gap are unchanged.

### Full-record and coordinate follow-up — after 07:23 +08:00

The subsequent idle-only full-record capture retains one 72-byte path and three complete 64-byte modes. Their hashes exactly equal the prior numeric/hash-only observation. This particular type-3 header matches the path's **target** key, not its source key; other identity forms remain unsupported rather than inferred. The full fixture's initial derived source/target hashes used incorrect hash-domain prefixes; its raw bytes were unchanged, and `display-transaction-idle-full-01-audit.json` rederives the frozen mapper's original HDMI identities. No physical topology change is inferred from those erroneous derived hashes.

Primary Microsoft definitions place source position in desktop-global space, image region inside path-source space, and clip in the selected desktop image. They do not explicitly require translating the latter fields on a position-only move or guarantee hardware acceptance. The revised pure model therefore keeps the whole type-3 record untouched, validates conservative non-clone bounds/clip, and remaps all typed indices independently. Parent verified ten offline tests plus actual-record replay. This removes the **model's earlier shape rejection**, not the later native-validation, independent-recovery or live-endpoint gates. The private fixture has no recovery lease and must not be reused as current APPLY authorization. [Coordinate research](miracast-native-display-transaction-v005.md).

### Actual virtual-aware idle layout — 07:12 +08:00

The first authorized `QDC_ONLY_ACTIVE_PATHS | QDC_VIRTUAL_MODE_AWARE` (`0x12`) idle shape query returned one HDMI path with flags 9 and `targetAvailable=1`. Its packed source word has clone `0xffff`, source index 1; target word has desktop-image index 2, target index 0. The three mode kinds are target, source and desktop-image. Source geometry is 2560×1080 at (0,0); the desktop-image record describes path-source size 3840×2160, image region (0,270,3840,1890), and clip (0,0,2560,1080). These are **different fields**, not interchangeable display resolutions or a proof of a fourth physical screen.

The pure two-path proposal model's supported subset rejects desktop-image geometry; the actual query is therefore explicitly incompatible with that model, despite eight passing offline tests. Numeric shape and byte hashes are saved in `resume-ee61dd56/display-transaction-idle-shape-01.json`; no raw restoration snapshot or setter exists. No display setting, Cast, driver or service was changed. Source-position versus image-region/clip coordinate semantics need a primary-source contract before extending the model. An unchanged complete-snapshot round trip and a repositioned two-path proposal are different claims; neither has been validated or applied here.

### Latest evidence — identity-only attach and idle PnP binding

The separately claimed `mirax_smoke_b6d6bd5cf8bab892929de045215c9d8f` diagnostic (04:50–04:54 +08:00) retained stable hashed identities rather than only technology codes: 44 total snapshots, 29 with one path and 15 with three paths. The three-target set was unchanged over 44.777 s of observations. The original HDMI persisted in every sample but changed from 2560×1080 at (0,0) to 3840×2160 at (3840,0). An internal path appeared at 1920×1080, (0,0), and a Miracast path at 1920×1200, (1920,0). Exact GDI adapter-description matching links HDMI and internal to Intel HD Graphics 620 in this diagnostic; it does not establish why Windows activated the internal path, identify a physical panel, or assign a Parsec cause. No two-path sample was observed. No workload was drawn, despite complete trace FIN.

The old `target_is_expected=false` observation compared a monitor-friendly name with the Cast endpoint label; these are not interchangeable identifiers. A 05:27 read-only PnP inventory found the absent cached monitor `Generic Monitor (TrebleDroid v)` parented to a unique Miracast-class `TrebleDroid vanilla`, itself parented to a SoftwareDevice. The same-label USBDevice is a different class. Cached ancestry alone cannot identify a current active target. Microsoft documents a non-parsing join from CCD `monitorDevicePath` to its present PnP devnode; see [native transaction research](miracast-native-display-transaction-v005.md).

The separate developer-only binding reader was independently tested and reviewed. Two actual idle reads remained incomplete and were preserved: a case-only difference between opaque instance-ID spellings, then unrelated higher-tree metadata missing after Monitor→Display→System→System→Computer. The smallest fixes use **both IDs resolving to the same present DEVINST**, without case normalization, and inspect only the required two-node non-Miracast or three-node Miracast prefix. Optional descriptions cannot become exact endpoint-name evidence. Parent verified 16 tests, flake8 and unchanged native read-only allowlist. At 06:46:04.641–05.080, a fresh bounded idle query returned the same original HDMI CCD target/interface joined to present Monitor→Display, with no errors. `live_cast_authorized` remained false; this is not an attached Miracast ownership proof.

Evidence: `resume-ee61dd56/display-identity-attach-attempt.json`, `identity-attach-parent-sample-verification.json`, `identity-pnp-readonly-inventory.json`, `display-binding-idle-01.json` through `-03.json`, and `display-binding-parent-prefix-verification.json`. No Cast, phone input, driver/service change or display-setting change occurred during the later binding investigation. Original network/app/desktop restoration after the earlier attach was independently verified. A reversible two-path model and independent recovery remain prospective prerequisites, not permission to call `SetDisplayConfig` or weaken the original workload guard.

### Earlier matched failure and initial idle observation

The later failed matched run `mirax_smoke_b7ae11ea84fe3aff9c70f2ebac834479` now supplies contemporaneous CCD evidence: three successful snapshots over 2.291 s, each with three active paths, distinct sources and distinct targets. Output technologies were internal (`-2147483648`), Miracast (`15`) and HDMI (`5`). Thus this specific failure was not merely an extra WinForms enumeration; it still does not identify three physical monitors or the responsible driver. The numeric-only observer did not retain source/target identity or GDI/driver mapping, and path order must not be equated with rectangle/primary order.

A later, separately verified read-only identity tool correlated the **restored idle** source GDI name with `EnumDisplayDevicesW`: one active HDMI path, 2560×1080, description `Intel(R) HD Graphics 620`, with source/target/device identities hashed. This is a current-state finding, not retrospective identification of the earlier extra path; an installed Parsec adapter remains insufficient causal evidence. No display settings or drivers were changed. Parent evidence: `resume-ee61dd56/display-identity-idle.json` and `display-identity-parent-verification.json`; failure evidence: the run's `topology.jsonl` and `summary.json`. The complete receiver trace was preserved, but no fixed workload ran and the matched attempt remains rejected.

**Verdict:** Three `Screen.AllScreens` entries during attach do **not** establish three physical or independently extended displays; DPI can change reported bounds, not prove an extra screen. Capture repeated, contemporaneous read-only `QDC_ONLY_ACTIVE_PATHS` snapshots and keep the existing exact **one primary + one secondary, stable** guard unchanged. Do not dismiss a third screen on technology, clone, size, or timing alone. [1][2][3][4]

## Evidence boundary

The observed .NET Framework / Windows PowerShell 5.1 screen rectangles `(0,0,1280,720)`, `(1920,0,960,600)`, `(3840,0,3840,2160)` during attach, versus one `2560x1080` screen outside attach, are *not* enough to diagnose a third active target, a clone, stale enumeration, DPI scaling, or target identity. `Screen.AllScreens` returns an array of displays; `Bounds` is a rectangle, and Windows can virtualize UI coordinates for DPI-unaware contexts. `QueryDisplayConfig` explicitly does **not** participate in DPI virtualization. Thus mismatched widths/positions alone cannot be compared as native modes; coordinate scaling alone does not establish why the array length is three. [1][2][3][4][5]

## Smallest safe read-only sample

In the same interactive local session, record WinForms `Screen.AllScreens` (count, per-entry `Primary`, numeric `Bounds` only), then immediately `GetDisplayConfigBufferSizes` + `QueryDisplayConfig` with the *same* `QDC_ONLY_ACTIVE_PATHS` (`0x2`) flags. Record UTC timestamp, both API return codes, actual returned path count, number of distinct `(source.adapterId,source.id)` and `(target.adapterId,target.id)` keys, active-path-to-source grouping (clones share a source), and per-path `target.outputTechnology` numeric enum. Sample before, repeatedly through attach/stabilization, and after; compare repeated ordered observations, not a single frame. `QDC_VIRTUAL_MODE_AWARE` (`0x10`) may be OR'ed into **both** calls on Windows 10+ for interpreting virtual mode indexes, but is not necessary for counts and must not become a filter. `QDC_ALL_PATHS` includes possible nonactive paths; `QDC_DATABASE_CURRENT` is persisted configuration, not a live substitute. The active path array is in priority order, *not* proof of primary identity. Do not call `SetDisplayConfig`. [1][6][7][8]

Suggested bounded numeric record (ephemeral ordinals only):

```json
{"utc":"...","phase":"attach","winforms":{"count":3,"primaryCount":1,"bounds":[[0,0,1280,720],[1920,0,960,600],[3840,0,3840,2160]]},"ccd":{"sizeStatus":0,"queryStatus":0,"activePaths":3,"distinctSources":2,"distinctTargets":3,"paths":[{"source":0,"target":0,"technology":5},{"source":0,"target":1,"technology":15},{"source":1,"target":2,"technology":17}]},"threadDpiAwareness":0}
```

Example values illustrate the format **only**, not measured facts or an authorized target. Derive local source/target ordinals from composite adapter LUID + id *within each sample*; do not log raw IDs, LUIDs, WinForms `DeviceName`, friendly names, EDID identifiers, or monitor paths. `DisplayConfigGetDeviceInfo(GET_SOURCE_NAME/GET_TARGET_NAME)` can map names if ever explicitly authorized, but is unnecessary for counts and may expose unrelated device identity. A `technology:15` is connector-type evidence (`MIRACAST`), **not** proof that a particular path is the authorized device; `16` and `17` mean `INDIRECT_WIRED` and `INDIRECT_VIRTUAL`. Do not silently drop non-Miracast paths. [8][9][10][11][12]

Optional: query `GetThreadDpiAwarenessContext` + `GetAwarenessFromDpiAwarenessContext` in the *same sampling thread*, and log the resulting enum (`0` unaware, `1` system, `2` per-monitor; `-1` invalid). Do not change DPI awareness or re-label virtualized WinForms rectangles as native pixels. [1][13][14][15]

## Interpretation, never an authorization override

- Stable `ccd.distinctTargets == 3` with three active paths: evidence of an additional **active target path**, even if `distinctSources == 2` (clone) and even if output technologies differ. Not necessarily three independent extended desktops; existing guard still fails. [1][7][8]
- Stable `ccd.distinctTargets == 2` while WinForms reports three: contradictory concurrent views; repeat paired samples and report discrepancy. Do not pronounce DPI/caching as cause or proceed by removing the extra WinForms entry. [1][2][3]
- Counts vary across samples: transition/race candidate, not proof of a stable two-screen setup. Only proceed if the pre-existing exact-one-primary/exact-one-secondary/stable guard itself passes; API errors or mismatch remain inconclusive. [1][6]
- Target technology, path count, ordinal, rectangle, and optional names cannot attest authorized device identity, session association, latency, frame rate, or end-to-end success. [1][8][9]

## P/Invoke cautions for a PowerShell 5.1 `Add-Type` C# probe (no new dependency)

Use `user32.dll` read-only `GetDisplayConfigBufferSizes(uint, out uint, out uint)` and `QueryDisplayConfig(uint, ref uint, IntPtr, ref uint, IntPtr, IntPtr)` returning `LONG` (`int` in C#); `currentTopologyId` must be null for `QDC_ONLY_ACTIVE_PATHS`. Allocate unmanaged buffers for **both** path and mode arrays, including when modes are not consumed; treat output counts as counts *of returned elements*, not allocated capacities. Keep flags identical, bound allocations/counts and retries, release buffers in `finally`. `GetDisplayConfigBufferSizes` is a moment-in-time estimate: on `ERROR_INSUFFICIENT_BUFFER` (122), requery sizes and retry; other nonzero errors, including session/desktop `ERROR_ACCESS_DENIED`, must be surfaced as unknown, never reinterpreted as zero screens. [1][6]

Declare `DISPLAYCONFIG_PATH_INFO` with nested `DISPLAYCONFIG_PATH_SOURCE_INFO` and `DISPLAYCONFIG_PATH_TARGET_INFO` from the SDK: Win32 `LUID` is two 32-bit fields; `UINT32` and enum are 32-bit; `DISPLAYCONFIG_RATIONAL` two 32-bit fields; native `BOOL targetAvailable` is a 4-byte BOOL (use `int` or explicit `UnmanagedType.Bool`), **not** a 1-byte C# boolean; mode-index unions occupy a 32-bit field. No `Pack=1`, no managed `string` in the path structs. Native modes are a tagged `DISPLAYCONFIG_MODE_INFO` union: the buffer needs the correct native element stride even if not read (do not allocate `count * 4` or a guessed source-mode-only size). Verify `Marshal.SizeOf` and field offsets against platform SDK `sizeof` before a probe runs; do not hand-index pointer arithmetic without a verified stride. Win32 declarations, not this document's example, are authoritative. [1][7][8][16][17][18]

## Follow-up observation (2026-10-23)

The separately authorized `mirax_smoke_8066e79277b4c876dc15ecebab32d734` passed the unchanged two-screen `stable_screens` guard before and after pattern (primary `(0,0,3840x2160)`, sole secondary `(-1920,0,960x600)`); the failure-only 3-sample/12-second observer was not invoked. This does **not** explain the historical three-screen observation or prove that the detected Parsec Virtual Display Adapter caused it. The optional read-only `tools/bench/windows_topology.ps1` reports bounded WinForms/CCD numeric snapshots; its PS5/pwsh managed ABI SelfTest passed but native SDK compiler layout proof was not performed. It neither replaces the existing guard nor adds a Windows shipping dependency. No display mode was changed to obtain the successful run.

## Primary sources

[1] [QueryDisplayConfig; active-path flag, nonvirtualized DPI, errors and buffer retry](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-querydisplayconfig).  
[2] [.NET Framework `Screen.AllScreens`](https://learn.microsoft.com/en-us/dotnet/api/system.windows.forms.screen.allscreens?view=netframework-4.8.1).  
[3] [.NET Framework `Screen.Bounds`](https://learn.microsoft.com/en-us/dotnet/api/system.windows.forms.screen.bounds?view=netframework-4.8.1).  
[4] [High DPI desktop application development](https://learn.microsoft.com/en-us/windows/win32/hidpi/high-dpi-desktop-application-development-on-windows).  
[5] [.NET Framework Windows Forms high DPI support](https://learn.microsoft.com/en-us/dotnet/desktop/winforms/high-dpi-support-in-windows-forms?view=netframeworkdesktop-4.8).  
[6] [GetDisplayConfigBufferSizes](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-getdisplayconfigbuffersizes).  
[7] [DISPLAYCONFIG_PATH_INFO](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_path_info).  
[8] [DISPLAYCONFIG_PATH_SOURCE_INFO](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_path_source_info); [DISPLAYCONFIG_PATH_TARGET_INFO](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_path_target_info).  
[9] [DISPLAYCONFIG_VIDEO_OUTPUT_TECHNOLOGY](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ne-wingdi-displayconfig_video_output_technology).  
[10] [DisplayConfigGetDeviceInfo](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-displayconfiggetdeviceinfo).  
[11] [DISPLAYCONFIG_SOURCE_DEVICE_NAME](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_source_device_name).  
[12] [DISPLAYCONFIG_TARGET_DEVICE_NAME](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_target_device_name).  
[13] [GetThreadDpiAwarenessContext](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-getthreaddpiawarenesscontext).  
[14] [GetAwarenessFromDpiAwarenessContext](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-getawarenessfromdpiawarenesscontext).  
[15] [DPI_AWARENESS enumeration](https://learn.microsoft.com/en-us/windows/win32/api/windef/ne-windef-dpi_awareness).  
[16] [DISPLAYCONFIG_MODE_INFO](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_mode_info).  
[17] [DISPLAYCONFIG_TARGET_MODE and video signal](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_target_mode); [DISPLAYCONFIG_VIDEO_SIGNAL_INFO](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/ns-wingdi-displayconfig_video_signal_info).  
[18] [Platform invoke data types and marshalling](https://learn.microsoft.com/en-us/dotnet/framework/interop/marshalling-data-with-platform-invoke).
