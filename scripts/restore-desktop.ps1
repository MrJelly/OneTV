param(
    [Parameter(Mandatory)][string]$Serial,
    [switch]$Apply,
    [string]$AdbPath = 'adb'
)

$ErrorActionPreference = 'Stop'
$one = 'com.tvbridge.app'
$ownBootComponents = @("$one/.MainActivity", "$one/$one.MainActivity")

function Invoke-DeviceShell([string]$Command) {
    $output = & $AdbPath -s $Serial shell $Command
    if ($LASTEXITCODE -ne 0) { throw "ADB command failed: $Command" }
    return (($output -join "`n").Trim())
}

function Read-Setting([string]$Namespace, [string]$Key) {
    $value = Invoke-DeviceShell "settings get $Namespace $Key"
    if (!$value -or ($value -ne '-' -and $value -notmatch '^[A-Za-z0-9_./$|]+$')) { throw "Invalid settings response: $Key" }
    if ($value -eq 'null') { return 'none' }
    return $value
}

function Restore-Setting([string]$Key, [string]$Value) {
    if ($Value -eq 'none') {
        $null = Invoke-DeviceShell "settings delete system $Key"
    } else {
        $null = Invoke-DeviceShell "settings put system $Key '$Value'"
    }
    if ((Read-Setting system $Key) -cne $Value) { throw "Verification failed: $Key" }
}

function Restore-Vidaa([string]$Property, [string]$Key, [string]$Backup) {
    if ($Backup -eq 'none') { return }
    if (($Backup -ne '-' -and $Backup -notmatch '^[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+$') -or $Backup -eq $one) {
        throw "Invalid VIDAA backup: $Key"
    }
    $original = if ($Backup -eq '-') { '' } else { $Backup }
    $current = Invoke-DeviceShell "getprop $Property"
    if ($current -ceq $one) {
        $null = Invoke-DeviceShell "setprop $Property '$original'"
    } elseif ($current -cne $original) {
        throw "VIDAA property has changed. Backup retained: $Property"
    }
    if ((Invoke-DeviceShell "getprop $Property") -cne $original -or (Read-Setting global $Key) -cne $Backup) {
        throw "VIDAA verification failed: $Property"
    }
    $null = Invoke-DeviceShell "settings delete global $Key"
    if ((Read-Setting global $Key) -ne 'none') { throw "VIDAA backup cleanup failed: $Key" }
    Write-Host "VIDAA property restored: $Property"
}

$vendorBackup = Read-Setting global onetv_vt_home_previous
$sourceBackup = Read-Setting global onetv_vt_boot_source_previous
$bootBackup = Read-Setting global onetv_boot_previous
$vendorHome = Invoke-DeviceShell 'getprop persist.vt.use_home_pkg'
$vendorSource = Invoke-DeviceShell 'getprop persist.sys.boot.source_pkg'
$bootApp = Read-Setting system boot_app_componentname
$bootMode = Read-Setting system boot_app_mode

Write-Host "VIDAA HOME: $vendorHome | backup: $vendorBackup"
Write-Host "VIDAA boot source: $vendorSource | backup: $sourceBackup"
Write-Host "Boot app: $bootApp | mode: $bootMode | backup: $bootBackup"
if (!$Apply) { return }

$issues = @()
try {
    Restore-Vidaa persist.sys.boot.source_pkg onetv_vt_boot_source_previous $sourceBackup
} catch {
    $issues += $_
}
try {
    Restore-Vidaa persist.vt.use_home_pkg onetv_vt_home_previous $vendorBackup
} catch {
    $issues += $_
}

try {
    if ($bootBackup -ne 'none') {
        $previous = $bootBackup.Split('|')
        if ($previous.Count -ne 2 -or $previous[0] -notmatch '^[A-Za-z0-9_./$]+$' -or
            $previous[1] -notmatch '^[A-Za-z0-9_./$]+$' -or $previous[0] -in $ownBootComponents) {
            throw 'Invalid boot app backup.'
        }
        $current = Read-Setting system boot_app_componentname
        $bootMode = Read-Setting system boot_app_mode
        if ($current -cin $ownBootComponents) {
            if ($bootMode -cne $previous[1] -and ($previous[1] -cne 'none' -or $bootMode -cne 'boot_launcher')) {
                throw 'Boot mode has changed since takeover. Backup retained.'
            }
            if ($bootMode -cne $previous[1]) { Restore-Setting boot_app_mode $previous[1] }
            if ((Read-Setting system boot_app_componentname) -cnotin $ownBootComponents) {
                throw 'Boot app changed during restore. Backup retained.'
            }
            Restore-Setting boot_app_componentname $previous[0]
        }
        if ((Read-Setting system boot_app_componentname) -cne $previous[0] -or
            (Read-Setting system boot_app_mode) -cne $previous[1] -or
            (Read-Setting global onetv_boot_previous) -cne $bootBackup) {
            throw 'Boot settings changed. Backup retained.'
        }
        $null = Invoke-DeviceShell 'settings delete global onetv_boot_previous'
        if ((Read-Setting global onetv_boot_previous) -ne 'none') { throw 'Boot backup cleanup failed.' }
        Write-Host 'Boot app restored.'
    }
} catch {
    $issues += $_
}
if ($issues.Count) { throw ($issues -join "`n") }
