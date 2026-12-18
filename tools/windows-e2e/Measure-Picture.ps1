# Scalar picture measurement for the retained Windows E2E pattern. No verdicts.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
# Shared PNG file gate. Measure-Picture.ps1 is also loaded standalone, so load Retained.ps1 here.
. "$PSScriptRoot/Retained.ps1"

function Test-MiraxRed([System.Drawing.Color]$Color) {
    return ($Color.R -ge 150 -and $Color.G -le 110 -and $Color.B -le 110 -and ($Color.R - $Color.G) -ge 80 -and ($Color.R - $Color.B) -ge 80)
}

function Test-MiraxLime([System.Drawing.Color]$Color) {
    return ($Color.G -ge 150 -and $Color.R -le 110 -and $Color.B -le 110 -and ($Color.G - $Color.R) -ge 80 -and ($Color.G - $Color.B) -ge 80)
}

function Test-MiraxBlue([System.Drawing.Color]$Color) {
    return ($Color.B -ge 150 -and $Color.R -le 110 -and $Color.G -le 110 -and ($Color.B - $Color.R) -ge 80 -and ($Color.B - $Color.G) -ge 80)
}

function Test-MiraxYellow([System.Drawing.Color]$Color) {
    return ($Color.R -ge 180 -and $Color.G -ge 180 -and $Color.B -le 110 -and ($Color.R - $Color.B) -ge 100 -and ($Color.G - $Color.B) -ge 100)
}

function Get-MiraxCenterName([System.Drawing.Color]$Color) {
    if ($Color.R -lt 75 -and $Color.G -lt 75 -and $Color.B -lt 75) { return 'Black' }
    if ($Color.R -ge 180 -and $Color.G -ge 180 -and $Color.B -ge 180) { return 'White' }
    if ($Color.R -ge 150 -and $Color.B -ge 150 -and $Color.G -le 110 -and ($Color.R - $Color.G) -ge 80 -and ($Color.B - $Color.G) -ge 80) { return 'Magenta' }
    if ($Color.G -ge 150 -and $Color.B -ge 150 -and $Color.R -le 110 -and ($Color.G - $Color.R) -ge 80 -and ($Color.B - $Color.R) -ge 80) { return 'Cyan' }
    if ($Color.R -ge 180 -and $Color.G -ge 100 -and $Color.G -le 210 -and $Color.B -le 90 -and ($Color.R - $Color.B) -ge 100) { return 'Orange' }
    return 'unknown'
}

function Get-MiraxViewport([int]$PhoneWidth, [int]$PhoneHeight, [int]$SourceWidth, [int]$SourceHeight) {
    $scale = [Math]::Min($PhoneWidth / [double]$SourceWidth, $PhoneHeight / [double]$SourceHeight)
    $w = $SourceWidth * $scale
    $h = $SourceHeight * $scale
    return @{ Scale = $scale; W = $w; H = $h; X = ($PhoneWidth - $w) / 2.0; Y = ($PhoneHeight - $h) / 2.0 }
}

# ADR 0006: the resting handle can cross the top-right mark on letterboxed displays.
function Test-MiraxHandleVertex($Image, [int]$Dpi, [int]$X, [int]$Y, [int]$Across, [int]$Below) {
    function Near($Color, $R, $G, $B) {
        [Math]::Abs($Color.R - $R) -le 3 -and [Math]::Abs($Color.G - $G) -le 3 -and [Math]::Abs($Color.B - $B) -le 3
    }
    # ProjectionControlButton draws #1C1F26 at alpha 144 over the same row as the exposed edge.
    $transmission = (255 - 144) / 255.0
    function MatchesFill([int]$Row) {
        $base = $Image.GetPixel($Across, $Row)
        Near ($Image.GetPixel($X, $Row)) (16 + $base.R * $transmission) (18 + $base.G * $transmission) (21 + $base.B * $transmission)
    }
    if ($Across -lt 0 -or $Across -ge $X -or $Below -le $Y -or $Below -ge $Image.Height -or
        !(Test-MiraxLime ($Image.GetPixel($Across, $Y))) -or !(Test-MiraxLime ($Image.GetPixel($X, $Below))) -or
        !(MatchesFill $Y)) { return $false }
    if ($Dpi -lt 160 -or $Dpi -gt 800) { return $null }

    $strip = [Math]::Floor(8 * $Dpi / 160)
    $stroke = [Math]::Floor($Dpi / 160)
    $left = $Image.Width - $strip
    $top = [Math]::Floor(72 * $Dpi / 160)
    $bottom = $top + [Math]::Floor(56 * $Dpi / 160)
    $row = $top + $strip
    if ($Across -ge $left -or $X -lt $left + $strip / 2 -or $Below -le $bottom -or
        $Y -le $row -or $Y -ge $bottom - $strip / 2 -or
        !(Near ($Image.GetPixel($left - 1, $row)) 0 0 0) -or
        !(Near ($Image.GetPixel($left, $row)) 42 44 47) -or
        !(Near ($Image.GetPixel($X, $top)) 42 44 47) -or
        !(Near ($Image.GetPixel($X, $row)) 16 18 21) -or
        !(Test-MiraxLime ($Image.GetPixel($X, $bottom)))) { return $false }

    # Isolated matching pixels cannot establish an uninterrupted strip over the original vertex.
    for ($i = $top + $stroke; $i -lt $bottom - $stroke; $i++) {
        if (!(MatchesFill $i)) { return $false }
    }
    return $true
}

function Measure-MiraxPicture {
    param(
        [Parameter(Mandatory)] [string]$Path,
        [Parameter(Mandatory)] [int]$SourceWidth,
        [Parameter(Mandatory)] [int]$SourceHeight,
        [switch]$OverlaySafe,
        [int]$Dpi = 0
    )
    $ErrorActionPreference = 'Stop'
    if (-not (Test-Path -LiteralPath $Path)) { throw "Picture file not found: $Path" }
    if ($SourceWidth -le 0 -or $SourceHeight -le 0) { throw 'Source dimensions must be positive.' }
    # Reject non-PNG captures before Bitmap reports an opaque out-of-memory error.
    if (-not (Test-MiraxPngFile $Path)) { throw "invalid PNG: $Path" }
    $bmp = [System.Drawing.Bitmap]::FromFile($Path)
    try {
        $pw = $bmp.Width
        $ph = $bmp.Height
        if ($pw -lt 64 -or $ph -lt 64) {
            return [pscustomobject][ordered]@{ CenterColor = $null; CornersIntact = $null; MarkerHex = $null }
        }
        $vp = Get-MiraxViewport $pw $ph $SourceWidth $SourceHeight
        if ($vp.W -lt 64 -or $vp.H -lt 64) {
            return [pscustomobject][ordered]@{ CenterColor = $null; CornersIntact = $null; MarkerHex = $null }
        }
        $scale = $vp.Scale
        $ox = $vp.X
        $oy = $vp.Y
        $vw = $vp.W
        $vh = $vp.H

        # Corners: outer edge, far-end inside on both axes (outside handle), adjacent black.
        $cornersIntact = $true
        $uncertainHandle = $false
        $cw = [Math]::Max(120, [int]($SourceWidth / 6.0))
        $ch = [Math]::Max(120, [int]($SourceHeight / 6.0))
        $cornerDefs = @(
            @{ Test = 'Red'; FlipX = 0; FlipY = 0; Sx0 = 0; Sy0 = 0; Sx1 = $cw; Sy1 = $ch },
            @{ Test = 'Lime'; FlipX = 1; FlipY = 0; Sx0 = $SourceWidth - $cw; Sy0 = 0; Sx1 = $SourceWidth; Sy1 = $ch },
            @{ Test = 'Blue'; FlipX = 0; FlipY = 1; Sx0 = 0; Sy0 = $SourceHeight - $ch; Sx1 = $cw; Sy1 = $SourceHeight },
            @{ Test = 'Yellow'; FlipX = 1; FlipY = 1; Sx0 = $SourceWidth - $cw; Sy0 = $SourceHeight - $ch; Sx1 = $SourceWidth; Sy1 = $SourceHeight }
        )
        foreach ($d in $cornerDefs) {
            $px0 = $ox + $d.Sx0 * $scale
            $py0 = $oy + $d.Sy0 * $scale
            $px1 = $ox + $d.Sx1 * $scale
            $py1 = $oy + $d.Sy1 * $scale
            $w = $px1 - $px0
            $h = $py1 - $py0
            if ($w -lt 12 -or $h -lt 12) { $cornersIntact = $null; break }
            $edge = [Math]::Max(3.0, [Math]::Min($w, $h) * 0.05)
            $inner = [Math]::Max(3.0, [Math]::Min($w, $h) * 0.08)
            $margin = [Math]::Max(3.0, [Math]::Min($w, $h) * 0.08)
            if ($d.FlipX -eq 0) { $outerX = $px0; $innerX = $px1; $dirX = 1.0 } else { $outerX = $px1; $innerX = $px0; $dirX = -1.0 }
            if ($d.FlipY -eq 0) { $outerY = $py0; $innerY = $py1; $dirY = 1.0 } else { $outerY = $py1; $innerY = $py0; $dirY = -1.0 }
            $pts = @(
                @((($outerX + $dirX * $edge)), (($outerY + $dirY * $edge))),
                @((($innerX - $dirX * $inner)), (($outerY + $dirY * 0.25 * $h))),
                @((($outerX + $dirX * 0.25 * $w)), (($innerY - $dirY * $inner)))
            )
            $ext = @(
                @((($innerX + $dirX * $margin)), (($outerY + $dirY * 0.25 * $h))),
                @((($outerX + $dirX * 0.25 * $w)), (($innerY + $dirY * $margin)))
            )
            $failed = $false
            $oob = $false
            foreach ($p in $pts) {
                $xi = [int][Math]::Round($p[0])
                $yi = [int][Math]::Round($p[1])
                if ($xi -lt 0 -or $xi -ge $pw -or $yi -lt 0 -or $yi -ge $ph) { $oob = $true; break }
                $c = $bmp.GetPixel($xi, $yi)
                $ok = $false
                if ($d.Test -ceq 'Red') { $ok = Test-MiraxRed $c }
                elseif ($d.Test -ceq 'Lime') {
                    $ok = Test-MiraxLime $c
                    if (!$ok -and [object]::ReferenceEquals($p, $pts[0])) {
                        $ok = Test-MiraxHandleVertex $bmp $Dpi $xi $yi ($px1 - $w / 2) ($py0 + $h / 2)
                        if ($null -eq $ok) { $uncertainHandle = $true; continue }
                    }
                }
                elseif ($d.Test -ceq 'Blue') { $ok = Test-MiraxBlue $c }
                else { $ok = Test-MiraxYellow $c }
                if (-not $ok) { $failed = $true; break }
            }
            if ($oob) { $cornersIntact = $null; break }
            if ($failed) { $cornersIntact = $false; break }
            foreach ($p in $ext) {
                $xi = [int][Math]::Round($p[0])
                $yi = [int][Math]::Round($p[1])
                if ($xi -lt 0 -or $xi -ge $pw -or $yi -lt 0 -or $yi -ge $ph) { $oob = $true; break }
                $c = $bmp.GetPixel($xi, $yi)
                if (-not ($c.R -lt 75 -and $c.G -lt 75 -and $c.B -lt 75)) { $cornersIntact = $false; break }
            }
            if ($oob) { $cornersIntact = $null; break }
            if ($cornersIntact -ne $true) { break }
        }

        if ($uncertainHandle -and $cornersIntact) { $cornersIntact = $null }

        # Center: majority vote over a grid survives the label text.
        $center = $null
        $mw = [Math]::Max(200, [int]($SourceWidth / 3.0))
        $mh = [Math]::Max(200, [int]($SourceHeight / 3.0))
        $mx = [int](($SourceWidth - $mw) / 2.0)
        $my = [int](($SourceHeight - $mh) / 2.0)
        $pcx0 = $ox + $mx * $scale
        $pcy0 = $oy + $my * $scale
        $pcx1 = $ox + ($mx + $mw) * $scale
        $pcy1 = $oy + ($my + $mh) * $scale
        if (($pcx1 - $pcx0) -lt 20 -or ($pcy1 - $pcy0) -lt 20) {
            $center = $null
        } else {
            $votes = @{}
            $total = 0
            $oob = $false
            for ($iy = 0; $iy -lt 7; $iy++) {
                for ($ix = 0; $ix -lt 7; $ix++) {
                    $fx = 0.15 + 0.7 * $ix / 6.0
                    $fy = 0.15 + 0.7 * $iy / 6.0
                    $x = $pcx0 + $fx * ($pcx1 - $pcx0)
                    $y = $pcy0 + $fy * ($pcy1 - $pcy0)
                    $xi = [int][Math]::Round($x)
                    $yi = [int][Math]::Round($y)
                    if ($xi -lt 0 -or $xi -ge $pw -or $yi -lt 0 -or $yi -ge $ph) { $oob = $true; break }
                    $n = Get-MiraxCenterName ($bmp.GetPixel($xi, $yi))
                    if ($votes.ContainsKey($n)) { $votes[$n]++ } else { $votes[$n] = 1 }
                    $total++
                }
                if ($oob) { break }
            }
            if ($oob) {
                $center = $null
            } else {
                $best = 'unknown'
                $bestCount = 0
                foreach ($k in $votes.Keys) {
                    if ($votes[$k] -gt $bestCount) { $bestCount = $votes[$k]; $best = $k }
                }
                if ($bestCount * 2 -gt $total) { $center = $best } else { $center = 'unknown' }
            }
        }

        # Optional tag: 16x4 white/black cells, row-major MSB-first. Flat or gray is null.
        $marker = $null
        $bits = @()
        $oob = $false
        $bad = $false
        $columns = if ($OverlaySafe) { 40.0 } else { 32.0 }
        for ($r = 0; $r -lt 4; $r++) {
            for ($col = 0; $col -lt 16; $col++) {
                $nx = (8 + $col + 0.5) / $columns
                $ny = (4 + $r + 0.5) / 32.0
                $xi = [int][Math]::Round($ox + $nx * $vw)
                $yi = [int][Math]::Round($oy + $ny * $vh)
                if ($xi -lt 0 -or $xi -ge $pw -or $yi -lt 0 -or $yi -ge $ph) { $oob = $true; break }
                $p = $bmp.GetPixel($xi, $yi)
                if ($p.R -ge 180 -and $p.G -ge 180 -and $p.B -ge 180) { $bits += 1 }
                elseif ($p.R -le 110 -and $p.G -le 110 -and $p.B -le 110) { $bits += 0 }
                else { $bad = $true; break }
            }
            if ($oob -or $bad) { break }
        }
        if (-not $oob -and -not $bad -and $bits.Count -eq 64) {
            $ones = 0
            foreach ($b in $bits) { if ($b -eq 1) { $ones++ } }
            if ($ones -gt 0 -and $ones -lt 64) {
                $raw = New-Object byte[] 8
                for ($bi = 0; $bi -lt 8; $bi++) {
                    $val = 0
                    for ($i = 0; $i -lt 8; $i++) { $val = ($val * 2) + $bits[$bi * 8 + $i] }
                    $raw[$bi] = [byte]$val
                }
                $marker = [Convert]::ToHexString($raw).ToLowerInvariant()
            }
        }

        return [pscustomobject][ordered]@{ CenterColor = $center; CornersIntact = $cornersIntact; MarkerHex = $marker }
    } finally {
        $bmp.Dispose()
    }
}

# DebugOverlayView.drawKV and drawSeriesPlot, before any drag or scroll. Only opaque ink
# counts: the changing desktop is visible through the dark translucent background.
function Measure-MiraxOverlayPixels([string]$Path, [ValidateRange(1,5)][double]$Density) {
    $image = [Drawing.Bitmap]::FromFile($Path)
    try {
        function Px($dp) { [int][Math]::Floor($dp * $Density) }
        $lineHeight = Px 15
        $gap = Px 6
        $inset = Px 16
        $plotWidth = Px 180
        $left = $image.Width - $inset - (Px 10) - (Px 36) - $plotWidth - (Px 8)
        $top = $inset + (Px 10)
        $frames = $top + 8 * $lineHeight + $gap
        $plots = $top + 10 * $lineHeight + 2 * $gap
        $plotTop = $plots + 2 * $lineHeight
        $plotLeft = $left + (Px 36)
        $bottom = $plotTop + (Px 56)
        if ($left -lt 0 -or $bottom -ge $image.Height) { return }
        function Ink([int]$x, [int]$y, [int]$dp, [int]$rgb) {
            $width = Px $dp
            $mask = [byte[]]::new($width * $lineHeight)
            $ink = 0
            for ($v = 0; $v -lt $lineHeight; $v++) {
                for ($u = 0; $u -lt $width; $u++) {
                    if (($image.GetPixel($x+$u,$y+$v).ToArgb() -band 0xffffff) -eq $rgb) {
                        $mask[$v * $width + $u] = 1
                        $ink++
                    }
                }
            }
            if ($ink -lt 10 -or $ink * 2 -ge $mask.Length) { throw 'Overlay: missing or saturated text mask' }
            return ,$mask
        }
        try {
            $labels = (Ink $left $top 160 0x8ec5ef) + (Ink $left $frames 55 0xffffff) + (Ink $left $plots 110 0x5b9fd4)
            $counter = Ink ($left + (Px 72)) $frames 22 0xffffff
        } catch {
            if ($_.Exception.Message -cne 'Overlay: missing or saturated text mask') { throw }
            return
        }
        $span = 0
        for ($y = $plotTop; $y -lt $bottom; $y++) {
            for ($x = $span; $x -lt $plotWidth; $x++) {
                $p = $image.GetPixel($plotLeft + $x,$y)
                if ($p.G -ge 180 -and $p.R -lt 70 -and $p.B -lt 70) { $span = $x + 1 }
            }
        }
        [ordered]@{width=$image.Width;height=$image.Height;plotSpan=$span;
            labelSha256=[Convert]::ToHexStringLower([Security.Cryptography.SHA256]::HashData([byte[]]$labels));
            counterSha256=[Convert]::ToHexStringLower([Security.Cryptography.SHA256]::HashData($counter))}
    } finally { $image.Dispose() }
}
