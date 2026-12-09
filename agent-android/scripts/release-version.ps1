# Resolve the release-version reference and verify upstream main without changing the checkout.
function Get-UpstreamReleaseVersion {
    param(
        [Parameter(Mandatory = $true)][string]$Checkout,
        [Parameter(Mandatory = $true)][string]$UpstreamRepository
    )
    # A non-ancestor or a missing local object is an expected git exit status here.
    $PSNativeCommandUseErrorActionPreference = $false

    $oldPrompt = [Environment]::GetEnvironmentVariable('GIT_TERMINAL_PROMPT', 'Process')
    try {
        $env:GIT_TERMINAL_PROMPT = '0'
        $refs = @(& git ls-remote --tags --heads -- $UpstreamRepository 2>&1)
        if ($LASTEXITCODE -ne 0) {
            throw "Cannot read upstream main and tags from $UpstreamRepository. Check network access and try again."
        }
    } finally {
        [Environment]::SetEnvironmentVariable('GIT_TERMINAL_PROMPT', $oldPrompt, 'Process')
    }

    $tags = @{}
    $upstreamMain = $null
    foreach ($line in $refs) {
        if ("$line" -match '^([0-9a-fA-F]{40,64})\s+refs/heads/main$') {
            $upstreamMain = $Matches[1]
            continue
        }
        if ("$line" -notmatch '^([0-9a-fA-F]{40,64})\s+refs/tags/(v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*))(\^\{\})?$') { continue }
        $hash, $name, $peeled = $Matches[1], $Matches[2], $Matches[6]
        try { $version = [version]($name.Substring(1)) }
        catch { throw "Unsupported upstream version: $name" }
        if (-not $tags.ContainsKey($name)) {
            $tags[$name] = [pscustomobject]@{ Tag = $name; Version = $version; Hash = $hash; Peeled = $false }
        }
        if ($peeled) { $tags[$name].Hash = $hash; $tags[$name].Peeled = $true }
    }
    $ordered = @($tags.Values | Sort-Object -Property Version -Descending)
    if ($ordered.Count -eq 0) { throw 'The upstream repository has no stable vMAJOR.MINOR.PATCH tags.' }
    if (-not $upstreamMain) { throw 'The upstream repository has no refs/heads/main branch.' }
    & git -C $Checkout cat-file -e "${upstreamMain}^{commit}" 2>$null
    if ($LASTEXITCODE -ne 0) {
        throw 'The current upstream main commit is not available locally. Fetch upstream main and integrate it into this checkout before building.'
    }
    & git -C $Checkout merge-base --is-ancestor $upstreamMain HEAD 2>$null
    if ($LASTEXITCODE -eq 1) {
        throw 'This checkout does not include the current upstream main commit. Integrate upstream main before building.'
    }
    if ($LASTEXITCODE -ne 0) { throw 'Cannot compare upstream main with the current checkout.' }
    $selected = $ordered[0]
    $selected | Add-Member -NotePropertyName MainCommit -NotePropertyValue $upstreamMain
    return $selected
}
