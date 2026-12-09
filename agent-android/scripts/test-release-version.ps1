$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-version.ps1')

function Assert-Equal($Expected, $Actual, [string]$Message) {
    if ($Expected -ne $Actual) { throw "$Message Expected '$Expected', got '$Actual'." }
}

# Model the three read-only git commands, including the peeled annotated tag form.
$script:remoteFails = $false
$script:present = @{}
$script:reachable = @{}
$script:refs = @()
function git {
    $parts = @($args)
    if ($parts[0] -eq 'ls-remote') {
        if ($script:remoteFails) { $global:LASTEXITCODE = 128; return }
        $global:LASTEXITCODE = 0
        return $script:refs
    }
    if ($parts[0] -ne '-C') { throw "Unexpected git call: $parts" }
    switch ($parts[2]) {
        'cat-file' {
            $hash = $parts[4] -replace '\^\{commit\}$', ''
            $global:LASTEXITCODE = if ($script:present.ContainsKey($hash)) { 0 } else { 1 }
        }
        'merge-base' {
            $global:LASTEXITCODE = if ($script:reachable.ContainsKey($parts[4])) { 0 } else { 1 }
        }
        default { throw "Unexpected git call: $parts" }
    }
}

$a = 'a' * 40
$b = 'b' * 40
$c = 'c' * 40
$object = 'd' * 40
$main = 'e' * 40
$script:refs = @(
    "$main`trefs/heads/main",
    "$a`trefs/tags/v1.2.3",
    "$object`trefs/tags/v1.9.0",
    "$b`trefs/tags/v1.9.0^{}",
    "$c`trefs/tags/v1.10.0",
    "$c`trefs/tags/v9.0.0-rc1"
)
$script:present[$main] = $true
$script:reachable[$main] = $true
$version = Get-UpstreamReleaseVersion -Checkout 'local' -UpstreamRepository 'remote'
Assert-Equal 'v1.10.0' $version.Tag 'Numerical version ordering failed.'
Assert-Equal $main $version.MainCommit 'The upstream main commit was not recorded.'

$script:reachable.Clear()
$failed = $false
try { Get-UpstreamReleaseVersion -Checkout 'local' -UpstreamRepository 'remote' | Out-Null } catch { $failed = $true }
if (-not $failed) { throw 'A non-ancestor upstream main must stop the build.' }

$script:present.Clear()
$failed = $false
try { Get-UpstreamReleaseVersion -Checkout 'local' -UpstreamRepository 'remote' | Out-Null } catch { $failed = $true }
if (-not $failed) { throw 'A missing upstream main object must stop the build.' }

$script:refs = @("$a`trefs/tags/v1.2.3")
$failed = $false
try { Get-UpstreamReleaseVersion -Checkout 'local' -UpstreamRepository 'remote' | Out-Null } catch { $failed = $true }
if (-not $failed) { throw 'A missing upstream main reference must stop the build.' }

$script:remoteFails = $true
$failed = $false
try { Get-UpstreamReleaseVersion -Checkout 'local' -UpstreamRepository 'remote' | Out-Null } catch { $failed = $true }
if (-not $failed) { throw 'An inaccessible upstream must stop the build.' }

# Exercise the local-object and ancestry calls against the real checkout as well.
$checkout = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$head = & git.exe -C $checkout rev-parse HEAD
if ($LASTEXITCODE -ne 0) { throw 'Could not read the test checkout.' }
function git {
    if ($args[0] -eq 'ls-remote') {
        $global:LASTEXITCODE = 0
        return @("$head`trefs/heads/main", "$head`trefs/tags/v1.2.3")
    }
    & git.exe @args
    $global:LASTEXITCODE = $LASTEXITCODE
}
$version = Get-UpstreamReleaseVersion -Checkout $checkout -UpstreamRepository 'simulated'
Assert-Equal 'v1.2.3' $version.Tag 'Real Git ancestry check failed.'
Write-Host 'Release version tests passed.'
