# Call only for a qualified contact, with one event ID generated per arm rather than a pointer ID.
function Get-MiraxInputMarker($Nonce, $EventId, $UsedTags) {
    $ErrorActionPreference = 'Stop'
    if ($Nonce -isnot [string] -or $Nonce -cnotmatch '\A[0-9a-f]{32}\z') {
        throw 'Input marker: invalid nonce.'
    }
    if ($EventId -isnot [string] -or $EventId -cnotmatch '\A[0-9a-f]{32}\z' -or $EventId -ceq $Nonce) {
        throw 'Input marker: invalid event ID.'
    }
    if ($UsedTags -isnot [Collections.IEnumerable] -or $UsedTags -is [string]) {
        throw 'Input marker: expected a prior tag collection.'
    }

    $digest = [Security.Cryptography.SHA256]::HashData([Text.Encoding]::ASCII.GetBytes("${Nonce}:input-v1:${EventId}"))
    $marker = [Convert]::ToHexString($digest, 0, 8).ToLowerInvariant()
    foreach ($tag in $UsedTags) {
        if ($tag -isnot [string] -or $tag -cnotmatch '\A[0-9a-f]{16}\z') {
            throw 'Input marker: invalid prior tag.'
        }
        if ($tag -ceq $marker) { throw 'Input marker: prior tag collision.' }
    }
    foreach ($tick in 1..60) {
        if ($marker -ceq (Get-MiraxMarker $Nonce $tick)) { throw 'Input marker: ordinary tick collision.' }
    }
    return $marker
}

# A 16x4 tag above the label survives the dark blink half. Read MSB first.
function Draw-MiraxMarker([Drawing.Graphics]$Graphics, [int]$Width, [int]$Height, [byte[]]$Bits, [switch]$OverlaySafe) {
    if ($null -eq $Bits) { return }
    # The phone overlay can obscure the two rightmost columns of the ordinary tag.
    $columns = if ($OverlaySafe) { 40.0 } else { 32.0 }
    $w = $Width / $columns
    $h = $Height / 32.0
    # Paint zero bits too so they replace white cells from the previous tag.
    for ($i = 0; $i -lt 64; $i++) {
        $brush = if ($Bits[$i -shr 3] -band (128 -shr ($i % 8))) { [Drawing.Brushes]::White } else { [Drawing.Brushes]::Black }
        $Graphics.FillRectangle($brush,
            [float]((8 + $i % 16) * $w), [float]((4 + ($i -shr 4)) * $h), [float]$w, [float]$h)
    }
}
