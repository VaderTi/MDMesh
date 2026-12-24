# Select the next agent APK version from the filenames in the locked output directory.
function Get-NextAgentReleaseVersion {
    param(
        [string[]]$ApkNames = @(),
        [string]$BaseVersion,
        [version]$CheckoutBaseVersion,
        [ValidateRange(1, 99)][int]$BuildNumber
    )

    $latest = $null
    foreach ($name in $ApkNames) {
        if ($name -notmatch '^agent-((?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]?)\.(?:0|[1-9][0-9]?))-custom\.([1-9][0-9]?)\.apk$') {
            continue
        }
        $candidate = $null
        if ([version]::TryParse("$($Matches[1]).$($Matches[2])", [ref]$candidate) -and
            ($null -eq $latest -or $candidate -gt $latest)) {
            $latest = $candidate
        }
    }

    $base = $null
    if ($PSBoundParameters.ContainsKey('BaseVersion')) {
        if ($BaseVersion -notmatch '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$' -or
            -not [version]::TryParse($BaseVersion, [ref]$base)) {
            throw 'BaseVersion must be MAJOR.MINOR.PATCH with MINOR and PATCH at most 99.'
        }
    } elseif ($null -ne $CheckoutBaseVersion -and ($null -eq $latest -or $CheckoutBaseVersion -gt [version]$latest.ToString(3))) {
        $base = $CheckoutBaseVersion
    } elseif ($null -ne $latest) {
        $base = [version]$latest.ToString(3)
    } else {
        throw 'No agent release APKs found. Specify -BaseVersion MAJOR.MINOR.PATCH for the first build.'
    }

    $latestBase = if ($null -ne $latest) { [version]$latest.ToString(3) } else { $null }
    if ($null -ne $latestBase -and $base -lt $latestBase) {
        throw "BaseVersion must be at least $latestBase, the greatest existing base version."
    }
    $max = if ($base -eq $latestBase) { $latest.Revision } else { 0 }
    $number = if ($PSBoundParameters.ContainsKey('BuildNumber')) { $BuildNumber } else { $max + 1 }
    if ($number -le $max) { throw "BuildNumber must exceed $max for agent version $base." }
    if ($number -gt 99) { throw "Build numbers for $base are exhausted. Specify a newer -BaseVersion." }

    $versionCode = (([long]$base.Major * 10000) + ($base.Minor * 100) + $base.Build) * 100 + $number
    if ($versionCode -gt 2100000000) { throw 'Calculated versionCode exceeds the Android limit.' }
    [pscustomobject]@{ VersionName = "${base}-custom.$number"; VersionCode = $versionCode }
}
