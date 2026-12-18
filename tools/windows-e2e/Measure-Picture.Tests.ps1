param([string]$Fixtures = $null)
# Tests for Measure-MiraxPicture. Self-contained by default; raw captures only via -Fixtures <dir>.
# No ADB, UI, network, Gradle, or Git. Exit 1 on any failure.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Measure-Picture.ps1"

if (-not (Get-Command Measure-MiraxPicture -ErrorAction SilentlyContinue)) {
    Write-Host 'FAIL: missing entry Measure-MiraxPicture in Measure-Picture.ps1'
    exit 1
}

$script:failures = 0

function Assert-Equal {
    param($Actual, $Expected, $Message)
    $a = if ($null -eq $Actual) { '<null>' } else { "$Actual" }
    $e = if ($null -eq $Expected) { '<null>' } else { "$Expected" }
    if ($a -cne $e) {
        Write-Host "FAIL: $Message expected <$e> got <$a>"
        $script:failures++
    } else {
        Write-Host "PASS: $Message"
    }
}

function New-TestColor($R, $G, $B) { return [System.Drawing.Color]::FromArgb($R, $G, $B) }

# Direct YUV-shifted color probes (no files).
Assert-Equal (Test-MiraxRed (New-TestColor 255 40 0)) $true 'corner red tolerates YUV shift'
Assert-Equal (Test-MiraxRed (New-TestColor 255 165 0)) $false 'corner red rejects orange'
Assert-Equal (Test-MiraxLime (New-TestColor 0 220 0)) $true 'corner lime tolerates YUV shift'
Assert-Equal (Test-MiraxBlue (New-TestColor 0 29 255)) $true 'corner blue tolerates YUV shift'
Assert-Equal (Test-MiraxYellow (New-TestColor 255 242 0)) $true 'corner yellow tolerates YUV shift'
Assert-Equal (Get-MiraxCenterName (New-TestColor 255 255 255)) 'White' 'center white'
Assert-Equal (Get-MiraxCenterName (New-TestColor 255 55 255)) 'Magenta' 'center magenta tolerates YUV shift'
Assert-Equal (Get-MiraxCenterName (New-TestColor 0 234 255)) 'Cyan' 'center cyan tolerates YUV shift'
Assert-Equal (Get-MiraxCenterName (New-TestColor 255 165 0)) 'Orange' 'center orange nominal'
Assert-Equal (Get-MiraxCenterName (New-TestColor 255 150 30)) 'Orange' 'center orange tolerates shift'
Assert-Equal (Get-MiraxCenterName (New-TestColor 0 0 0)) 'Black' 'center black'
Assert-Equal (Get-MiraxCenterName (New-TestColor 255 242 0)) 'unknown' 'center rejects corner yellow'

function Paint-MiraxTag($g, [byte[]]$tag) {
    for ($r2 = 0; $r2 -lt 4; $r2++) {
        for ($col = 0; $col -lt 16; $col++) {
            $bi = $r2 * 16 + $col
            $bit = ($tag[$bi -shr 3] -shr (7 - ($bi % 8))) -band 1
            $brush = if ($bit -eq 1) { [System.Drawing.Brushes]::White } else { [System.Drawing.Brushes]::Black }
            $x0 = [int][Math]::Round((8 + $col) / 32.0 * 1280)
            $y0 = [int][Math]::Round(40 + (4 + $r2) / 32.0 * 720)
            $x1 = [int][Math]::Round((8 + $col + 1) / 32.0 * 1280)
            $y1 = [int][Math]::Round(40 + (4 + $r2 + 1) / 32.0 * 720)
            $g.FillRectangle($brush, $x0, $y0, $x1 - $x0, $y1 - $y0)
        }
    }
}

function Save-MiraxBase($Path, $Center, [byte[]]$tag) {
    $b = New-Object System.Drawing.Bitmap(1280, 800)
    try {
        $g = [System.Drawing.Graphics]::FromImage($b)
        try {
            $g.Clear([System.Drawing.Color]::Black)
            $g.FillRectangle([System.Drawing.Brushes]::Red, 0, 40, 213, 120)
            $g.FillRectangle([System.Drawing.Brushes]::Lime, 1067, 40, 213, 120)
            $g.FillRectangle([System.Drawing.Brushes]::Blue, 0, 640, 213, 120)
            $g.FillRectangle([System.Drawing.Brushes]::Yellow, 1067, 640, 213, 120)
            if ($Center -cne 'Black') {
                $brush = $null
                if ($Center -ceq 'White') { $brush = [System.Drawing.Brushes]::White }
                elseif ($Center -ceq 'Magenta') { $brush = [System.Drawing.Brushes]::Magenta }
                elseif ($Center -ceq 'Cyan') { $brush = [System.Drawing.Brushes]::Cyan }
                elseif ($Center -ceq 'Orange') { $brush = [System.Drawing.Brushes]::Orange }
                elseif ($Center -ceq 'Red') { $brush = [System.Drawing.Brushes]::Red }
                else { throw "Unknown test center: $Center" }
                $g.FillRectangle($brush, 427, 280, 426, 240)
            }
            if ($null -ne $tag) { Paint-MiraxTag $g $tag }
        } finally { $g.Dispose() }
        $b.Save($Path, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally { $b.Dispose() }
}

function Edit-MiraxCopy($Src, $Dst, [scriptblock]$Edit) {
    $b = [System.Drawing.Bitmap]::FromFile($Src)
    try {
        $g = [System.Drawing.Graphics]::FromImage($b)
        try { & $Edit $g } finally { $g.Dispose() }
        $b.Save($Dst, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally { $b.Dispose() }
}

$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("mirax-picture-" + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { $full = $sha.ComputeHash([System.Text.Encoding]::ASCII.GetBytes('TEST:7')) }
    finally { $sha.Dispose() }
    $tag8 = New-Object byte[] 8
    [Array]::Copy($full, 0, $tag8, 0, 8)
    $expectedHex = [Convert]::ToHexString($tag8).ToLowerInvariant()
    Assert-Equal $expectedHex 'e9976b12551a4dd4' 'known tag vector TEST:7'

    $whiteTag = Join-Path $tmp 'white-tag.png'
    Save-MiraxBase $whiteTag 'White' $tag8
    $r = Measure-MiraxPicture -Path $whiteTag -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CornersIntact $true 'base tagged corners intact'
    Assert-Equal $r.CenterColor 'White' 'base tagged center'
    Assert-Equal $r.MarkerHex $expectedHex 'base tagged marker'

    $compact = Join-Path $tmp 'overlay-tag.png'
    Edit-MiraxCopy $whiteTag $compact {
        param($g)
        $g.FillRectangle([Drawing.Brushes]::Black, 320, 130, 640, 90)
        $g.ScaleTransform(0.8, 1)
        Paint-MiraxTag $g $tag8
    }
    $covered = Join-Path $tmp 'overlay-covered.png'
    Edit-MiraxCopy $compact $covered {
        param($g)
        $g.FillRectangle([Drawing.Brushes]::Gray, 890, 24, 366, 704)
    }
    $plain = Measure-MiraxPicture $compact 1280 720 -OverlaySafe
    $on = Measure-MiraxPicture $covered 1280 720 -OverlaySafe
    Assert-Equal $plain.CornersIntact $true 'pre-overlay geometry is still required'
    Assert-Equal $plain.MarkerHex $expectedHex 'compact tag before overlay'
    Assert-Equal $on.MarkerHex $expectedHex 'unobscured compact tag under overlay'
    Assert-Equal $on.CornersIntact $false 'covered corners are not geometry evidence'
    Assert-Equal ((Measure-MiraxPicture $covered 1280 720).MarkerHex -eq $expectedHex) $false 'no layout guessing'

    # 240 dpi, 1280x800 phone: labels, frame counter and a growing FPS trace on the right.
    $overlay = @(foreach ($n in 1,2) {
        $path = Join-Path $tmp "overlay-$n.png"
        Edit-MiraxCopy $covered $path {
            param($g)
            $title = [Drawing.SolidBrush]::new((New-TestColor 142 197 239))
            $header = [Drawing.SolidBrush]::new((New-TestColor 91 159 212))
            try {
                $g.FillRectangle($title, 908, 43, 85, 7)
                $g.FillRectangle([Drawing.Brushes]::White, 908, 230, 42, 6)
                $g.FillRectangle([Drawing.Brushes]::White, 1016, 230, 7 * $n, 7)
                $g.FillRectangle($header, 908, 279, 80, 7)
                $g.FillRectangle([Drawing.Brushes]::Lime, 959, 350, 23 * $n, 2)
            } finally { $title.Dispose(); $header.Dispose() }
        }
        Measure-MiraxOverlayPixels $path 1.5
    })
    Assert-Equal $overlay[0].plotSpan 23 'FPS line measured relative to plot left'
    Assert-Equal $overlay[1].plotSpan 46 'longer FPS line'
    Assert-Equal $overlay[0].labelSha256 $overlay[1].labelSha256 'static label masks stay equal'
    Assert-Equal ($overlay[0].counterSha256 -cne $overlay[1].counterSha256) $true 'counter ink changed'
    Assert-Equal ($null -eq (Measure-MiraxOverlayPixels $compact 1.5)) $true 'source colors alone do not make an overlay'
    Assert-Equal ($null -eq (Measure-MiraxOverlayPixels $covered 1.5)) $true 'flat cover does not have overlay text'

    . "$PSScriptRoot/Receipt.ps1"
    . "$PSScriptRoot/Retained.ps1"
    $nonce = '2c59320e60b94716921deaa57e256fc6'
    $hostBinding = @{serial='phone';appPid=42;host='source'}
    $trace = @{nonce=$nonce;sessionId='case';play=@{bootNs=1000000000};end=@{bootNs=12000000000}}
    'abc' > "$tmp/trace.tar"
    Copy-Item $compact "$tmp/panel-open.png"
    '{"UibcToggleState":"Off"}' > "$tmp/connected-cast.json"
    'SHOW result=START gdi=screen bounds=0,0,1280,720 seconds=60 utc=2026-12-12T14:00:00Z' > "$tmp/pattern.log"
    foreach ($n in 1,2) {
        $hex = Get-MiraxMarker $nonce $n
        "MARK tick=$n utc=2026-12-12T14:00:0${n}Z color=Cyan tag=$hex bounds=0,0,1280,720 gdi=screen" >> "$tmp/pattern.log"
        Edit-MiraxCopy "$tmp/overlay-$n.png" "$tmp/bound.png" {
            param($g)
            $g.ScaleTransform(0.8, 1)
            Paint-MiraxTag $g ([Convert]::FromHexString($hex))
        }
        Move-Item -Force "$tmp/bound.png" "$tmp/overlay-$n.png"
    }
    foreach ($step in 'open','settings','enable','collapse') {
        @{ready=$step;window='picture';pid=42} | ConvertTo-Json -Compress >> "$tmp/overlay-ui.jsonl"
        @{verified=$step;window='picture';pid=42;checked=$true} | ConvertTo-Json -Compress >> "$tmp/overlay-ui.jsonl"
    }
    $clock = 2
    $rows = foreach ($name in 'panel-open','overlay-1','overlay-2') {
        @{Name=$name;Window='picture';Hwnd=7;PatternPid=10;Dpi=240;Screen='screen';Before="$clock.00";After="$clock.90";
            Begin="2026-12-12T14:00:0$clock.1Z";End="2026-12-12T14:00:0$clock.8Z"} | ConvertTo-Json -Compress
        $clock++
    }
    $rows > "$tmp/overlay-captures.jsonl"
    $evidence = Get-MiraxOverlayObservation $tmp $trace $hostBinding
    Assert-Equal $evidence.advanced $true 'current tag pair on the same picture'
    Assert-Equal $evidence.frames.Count 2 'two measured overlay frames'
    Assert-Equal $evidence.castSha256 (Get-FileHash "$tmp/connected-cast.json").Hash.ToLowerInvariant() 'bound input-off inspection'
    $trace.end.bootNs = 4900000000
    Assert-Equal ($null -eq (Get-MiraxOverlayObservation $tmp $trace $hostBinding)) $true 'no end overlap'
    $trace.end.bootNs = 12000000000
    $rows[2] = $rows[2].Replace('picture','different')
    $rows > "$tmp/overlay-captures.jsonl"
    Assert-Equal ($null -eq (Get-MiraxOverlayObservation $tmp $trace $hostBinding)) $true 'no different phone window'

    $blackFlat = Join-Path $tmp 'black-flat.png'
    Save-MiraxBase $blackFlat 'Black' $null
    $blackFlat2 = Join-Path $tmp 'black-flat2.png'
    Save-MiraxBase $blackFlat2 'Black' $null
    $a = Measure-MiraxPicture -Path $blackFlat -SourceWidth 1280 -SourceHeight 720
    $c = Measure-MiraxPicture -Path $blackFlat2 -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $a.CenterColor 'Black' '[stale] first black capture'
    Assert-Equal $c.CenterColor 'Black' '[stale] second black capture'
    Assert-Equal $a.CornersIntact $true '[stale] corners intact'
    Assert-Equal $a.MarkerHex $null '[stale] untagged marker null'
    Assert-Equal ($a.PSObject.Properties.Name -join ',') 'CenterColor,CornersIntact,MarkerHex' '[stale] scalars only, never progression'

    foreach ($cn in @('Magenta', 'Cyan', 'Orange')) {
        $p = Join-Path $tmp ("center-$cn.png")
        Save-MiraxBase $p $cn $null
        $rr = Measure-MiraxPicture -Path $p -SourceWidth 1280 -SourceHeight 720
        Assert-Equal $rr.CenterColor $cn "synthetic center $cn"
        Assert-Equal $rr.CornersIntact $true "synthetic center $cn corners untouched"
        Assert-Equal $rr.MarkerHex $null "synthetic center $cn marker null"
    }

    $redCenter = Join-Path $tmp 'center-red.png'
    Save-MiraxBase $redCenter 'Red' $null
    $r = Measure-MiraxPicture -Path $redCenter -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CenterColor 'unknown' '[unknown] corner-red center is unknown'
    Assert-Equal $r.CornersIntact $true '[unknown] corners untouched'

    # [crop-outer] genuine outer strip clipped, most color left.
    $cropOuter = Join-Path $tmp 'crop-outer.png'
    Edit-MiraxCopy $whiteTag $cropOuter { param($g) $g.FillRectangle([System.Drawing.Brushes]::Black, 0, 40, 40, 120) }
    $r = Measure-MiraxPicture -Path $cropOuter -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CornersIntact $false '[crop-outer] clipped outer strip fails intact'
    Assert-Equal $r.CenterColor 'White' '[crop-outer] center stays measurable'

    # ADR 0006: a 320 dpi resting handle overlaps the vertex on a letterboxed 1280x1168 display.
    $handleFrame = Join-Path $tmp 'handle.png'
    $frame = [Drawing.Bitmap]::new(1280, 1168)
    $source = [Drawing.Bitmap]::FromFile($whiteTag)
    $g = [Drawing.Graphics]::FromImage($frame)
    $fill = [Drawing.SolidBrush]::new([Drawing.Color]::FromArgb(144,28,31,38))
    $stroke = [Drawing.SolidBrush]::new([Drawing.Color]::FromArgb(31,232,234,237))
    try {
        $g.Clear([Drawing.Color]::Black)
        $g.DrawImageUnscaled($source, 0, 184)
        $g.FillRectangle($fill, 1264, 144, 16, 112)
        $g.FillRectangle($stroke, 1264, 144, 2, 112)
        $g.FillRectangle($stroke, 1264, 144, 16, 2)
        $g.FillRectangle($stroke, 1264, 254, 16, 2)
        $frame.Save($handleFrame, [Drawing.Imaging.ImageFormat]::Png)
    } finally {
        $fill.Dispose(); $stroke.Dispose(); $g.Dispose(); $source.Dispose(); $frame.Dispose()
    }
    $result = Measure-MiraxPicture $handleFrame 1280 720 -Dpi 320
    Assert-Equal $result.CornersIntact $true 'resting handle blends the green vertex only'
    Assert-Equal $result.MarkerHex $expectedHex 'handle does not change the bound marker'
    Assert-Equal (Measure-MiraxPicture $handleFrame 1280 720).CornersIntact $null 'ambiguous blend without density stays unknown'
    Assert-Equal (Measure-MiraxPicture $handleFrame 1280 720 -Dpi 240).CornersIntact $false 'no unrelated footprint'
    foreach ($fault in 'missing-vertex','top-crop','right-crop','no-handle','wrong-blend','gap','other-crop') {
        $damage = Join-Path $tmp "$fault.png"
        Edit-MiraxCopy $handleFrame $damage {
            param($canvas)
            switch ($fault) {
                'missing-vertex' {
                    $blackUnderHandle = [Drawing.SolidBrush]::new((New-TestColor 16 18 21))
                    try { $canvas.FillRectangle($blackUnderHandle, 1271, 227, 7, 7) } finally { $blackUnderHandle.Dispose() }
                }
                'top-crop' { $canvas.FillRectangle([Drawing.Brushes]::Black, 1080, 224, 181, 10) }
                'right-crop' { $canvas.FillRectangle([Drawing.Brushes]::Black, 1264, 256, 16, 88) }
                'no-handle' { $canvas.FillRectangle([Drawing.Brushes]::Black, 1264, 144, 16, 80) }
                'wrong-blend' { $canvas.FillRectangle([Drawing.Brushes]::DarkGreen, 1271, 227, 7, 7) }
                'gap' { $canvas.FillRectangle([Drawing.Brushes]::Black, 1264, 200, 16, 1) }
                'other-crop' { $canvas.FillRectangle([Drawing.Brushes]::Black, 0, 935, 12, 12) }
            }
        }
        Assert-Equal (Measure-MiraxPicture $damage 1280 720 -Dpi 320).CornersIntact $false "handle rejects $fault"
        if ($fault -in 'missing-vertex','other-crop') {
            Assert-Equal (Measure-MiraxPicture $damage 1280 720).CornersIntact $false "clear damage without density: $fault"
        }
    }

    # The live reducer must use the density bound to this capture, never a later UI observation.
    $sample = [IO.Directory]::CreateDirectory("$tmp/sample").FullName
    $mark = Get-MiraxMarker $nonce 1
    Edit-MiraxCopy $handleFrame "$sample/phone-1.png" {
        param($canvas)
        $canvas.TranslateTransform(0, 184)
        Paint-MiraxTag $canvas ([Convert]::FromHexString($mark))
    }
    @('VERDICT result=CONFIRMED reason=ok screen=second primary=false count=2 clone=no',
      'SHOW result=START gdi=second bounds=1280,0,1280,720 seconds=28',
      "MARK tick=1 utc=2026-12-15T21:49:56Z color=White tag=$mark bounds=1280,0,1280,720 gdi=second") > "$sample/pattern.log"
    $capture = @{Index=1; Screen='second'; Begin='2026-12-15T21:49:56Z'; End='2026-12-15T21:49:57Z'}
    foreach ($case in 'physical','override','missing','malformed','conflict') {
        $dir = [IO.Directory]::CreateDirectory("$tmp/density-$case").FullName
        Copy-Item "$sample/*" -Destination $dir
        $capture.Density = switch ($case) {
            'override' { "Physical density: 240`nOverride density: 320" }
            'missing' { $null }
            'malformed' { "Physical density: 320`nOverride density: unknown" }
            default { 'Physical density: 320' }
        }
        $capture | ConvertTo-Json -Compress > "$dir/captures.jsonl"
        if ($case -eq 'conflict') {
            Copy-Item "$sample/phone-1.png" "$dir/phone-2.png"
            $other = $capture.Clone(); $other.Index = 2; $other.Density = 'Physical density: 240'
            $other | ConvertTo-Json -Compress >> "$dir/captures.jsonl"
        }
        $expected = if ($case -in 'physical','override') { $true }
        Assert-Equal (Measure-MiraxCaptures $dir $nonce).CornersIntact $expected "bound density: $case"
    }

    # [crop-inner] genuine shrunk corner, most color left.
    $cropInner = Join-Path $tmp 'crop-inner.png'
    Edit-MiraxCopy $whiteTag $cropInner { param($g) $g.FillRectangle([System.Drawing.Brushes]::Black, 170, 40, 43, 120) }
    $r = Measure-MiraxPicture -Path $cropInner -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CornersIntact $false '[crop-inner] shrunk corner fails intact'
    Assert-Equal $r.CenterColor 'White' '[crop-inner] center stays measurable'

    # [misorientation] 180-degree rotation swaps every corner color.
    $whiteFlat = Join-Path $tmp 'white-flat.png'
    Save-MiraxBase $whiteFlat 'White' $null
    $rot = Join-Path $tmp 'rot180.png'
    $b = [System.Drawing.Bitmap]::FromFile($whiteFlat)
    try {
        $b.RotateFlip([System.Drawing.RotateFlipType]::Rotate180FlipNone)
        $b.Save($rot, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally { $b.Dispose() }
    $r = Measure-MiraxPicture -Path $rot -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CornersIntact $false '[misorientation] rotated corners fail intact'
    Assert-Equal $r.CenterColor 'White' '[misorientation] center stays measurable'

    # Repaint over the previous tag without clearing the padded source image.
    . "$PSScriptRoot/PointerMarker.ps1"
    $ticks = @(3, 10)
    $tickTags = @(foreach ($tick in $ticks) { Get-MiraxMarker $nonce $tick })
    $eventTag = Get-MiraxInputMarker $nonce '9f2a4bd3e701482982650fbc6ca50f18' @()
    foreach ($compactTag in $false, $true) {
        $layout = if ($compactTag) { 'compact' } else { 'normal' }
        $picture = $whiteFlat
        $captures = @(foreach ($tagHex in $tickTags[0], $eventTag, $tickTags[1]) {
            $previous = $picture
            $picture = Join-Path $tmp "paint-$layout-$tagHex.png"
            Edit-MiraxCopy $previous $picture {
                param($g)
                $g.TranslateTransform(0, 40)
                Draw-MiraxMarker $g 1280 720 ([Convert]::FromHexString($tagHex)) -OverlaySafe:$compactTag
            }
            Measure-MiraxPicture $picture 1280 720 -OverlaySafe:$compactTag
        })
        Assert-Equal $captures[0].MarkerHex $tickTags[0] "[$layout repaint] ordinary tag before event"
        Assert-Equal $captures[1].MarkerHex '21138537ff33099b' "[$layout repaint] event replaces prior white cells"
        Assert-Equal $captures[1].CornersIntact $true "[$layout repaint] event leaves corners intact"
        Assert-Equal $captures[1].CenterColor 'White' "[$layout repaint] event leaves the center intact"
        Assert-Equal (Test-MiraxProgress $nonce $ticks @($captures[0].MarkerHex, $captures[1].MarkerHex)) $null "[$layout repaint] event does not advance ordinary ticks"
        Assert-Equal $captures[2].MarkerHex $tickTags[1] "[$layout repaint] ordinary tag replaces event"
        Assert-Equal (Test-MiraxProgress $nonce $ticks $captures.MarkerHex) $true "[$layout repaint] ordinary ticks advance across the event"
    }

    # [tag-gray] one gray cell is unreadable, not a hex value.
    $grayTag = Join-Path $tmp 'tag-gray.png'
    Edit-MiraxCopy $whiteTag $grayTag {
        param($g)
        $gb = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(128, 128, 128))
        try { $g.FillRectangle($gb, 320, 130, 40, 22) }
        finally { $gb.Dispose() }
    }
    $r = Measure-MiraxPicture -Path $grayTag -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.MarkerHex $null '[tag-gray] gray cell is null'
    Assert-Equal $r.CenterColor 'White' '[tag-gray] center independent of marker'
    Assert-Equal $r.CornersIntact $true '[tag-gray] corners independent of marker'

    # [unsupported] tiny capture cannot carry the pattern.
    $tiny = Join-Path $tmp 'tiny.png'
    $b = New-Object System.Drawing.Bitmap(32, 32)
    try {
        $g = [System.Drawing.Graphics]::FromImage($b)
        try { $g.Clear([System.Drawing.Color]::Black) }
        finally { $g.Dispose() }
        $b.Save($tiny, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally { $b.Dispose() }
    $r = Measure-MiraxPicture -Path $tiny -SourceWidth 1280 -SourceHeight 720
    Assert-Equal $r.CenterColor $null '[unsupported] tiny center is null'
    Assert-Equal $r.CornersIntact $null '[unsupported] tiny corners are null'
    Assert-Equal $r.MarkerHex $null '[unsupported] tiny marker is null'

    # Missing file is a caller error, not a measurement.
    $missing = Join-Path $tmp 'nope.png'
    $err = try { Measure-MiraxPicture -Path $missing -SourceWidth 1280 -SourceHeight 720; 'no-throw' } catch { $_.Exception.Message }
    Assert-Equal $err "Picture file not found: $missing" 'missing file throws'

    # A Fold multi-display warning is not a PNG and must not reach Bitmap.FromFile.
    $warningFile = Join-Path $tmp 'fold-warning.png'
    [IO.File]::WriteAllBytes($warningFile, [Text.Encoding]::ASCII.GetBytes('Display 4630947175568309891 (HWC display 0): port=131 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""'))
    $err = try { Measure-MiraxPicture -Path $warningFile -SourceWidth 1812 -SourceHeight 2176; 'no-throw' } catch { $_.Exception.Message }
    Assert-Equal $err "invalid PNG: $warningFile" 'fold warning throws invalid PNG'

    if (-not [string]::IsNullOrEmpty($Fixtures)) {
        if (-not (Test-Path -LiteralPath $Fixtures)) {
            Write-Host "FAIL: missing -Fixtures directory $Fixtures"
            $script:failures++
        } else {
            $expectedCenter = [ordered]@{
                'wink-panel/phone-1.png'   = 'Black'
                'wink-panel/phone-2.png'   = 'Black'
                'wink-panel/phone-3.png'   = 'Black'
                'wink-panel/phone-4.png'   = 'Black'
                'wink-panel/phone-5.png'   = 'Black'
                'wink-windows/phone-1.png' = 'Black'
                'wink-windows/phone-2.png' = 'White'
                'wink-windows/phone-3.png' = 'Black'
                'wink-windows/phone-4.png' = 'Magenta'
                'wink-windows/phone-5.png' = 'Black'
                'wink-ready/phone-1.png'   = 'Black'
                'wink-ready/phone-2.png'   = 'Black'
                'wink-ready/phone-3.png'   = 'Cyan'
                'wink-ready/phone-4.png'   = 'White'
                'wink-ready/phone-5.png'   = 'Cyan'
            }
            foreach ($name in $expectedCenter.Keys) {
                $rr = Measure-MiraxPicture -Path (Join-Path $Fixtures $name) -SourceWidth 1280 -SourceHeight 720
                Assert-Equal $rr.CornersIntact $true "real $name corners intact"
                Assert-Equal $rr.CenterColor $expectedCenter[$name] "real $name center"
                Assert-Equal $rr.MarkerHex $null "real $name marker null (untagged)"
            }
        }
    } else {
        Write-Host 'SKIP: raw captures (pass -Fixtures <dir> to check)'
    }
} finally {
    if (Test-Path -LiteralPath $tmp) { Remove-Item -Recurse -Force -LiteralPath $tmp }
}

if ($script:failures -gt 0) {
    Write-Host "FAIL: $script:failures assertion(s) failed"
    exit 1
}
Write-Host 'PASS: all Measure-MiraxPicture cases passed'
exit 0
