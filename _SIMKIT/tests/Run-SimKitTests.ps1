<#
.SYNOPSIS
  Batch validation of SimKit on a licensed STAR-CCM+ installation (Windows 10/11).

.DESCRIPTION
  Runs the checks of TESTING.txt that work in batch, without GUI interaction:
    00  environment and STAR-CCM+ version
    01  test share (copy of _SIMKIT and a project SIMKIT_TEST whose run R001_base is the test sim)
    02  SimKitCalc.java self-check
    07, 08, 10, 11  SimKit tools, toolbar buttons, save as new run and tracker in batch
    09  short solver run, only with -RunSolver
  It then writes <TestRoot>\results\PASTE_THIS.txt and a zip with all logs and outputs.
  The interactive tools (case dialogs, renaming previews, parameter-sync preview, calculator window) need the
  GUI. Use -Interactive, or section C of TESTING.txt.

.PARAMETER Star
  STAR-CCM+ launcher (...\star\bin\starccm+.bat) or the installation root, e.g. "C:\Program Files\Siemens\19.02.009".
  The root is searched for star\bin\starccm+.bat.
.PARAMETER Sim
  Optional. A simulation file to test on, with regions, mesh and some reports, plots and scenes. It is copied, never
  modified. If omitted, tests\BuildSimKitTestSim.java builds a small test case into
  <TestRoot>\scratch\SimKit_testcase.sim.
.PARAMETER LicenseFile
  Optional. Licence file or server, e.g. "C:\licenses\license.dat" or "1999@licserver". Sets CDLMD_LICENSE_FILE
  for the STAR-CCM+ processes of this script only. The licence file is never read or printed, and its location
  is masked as <licence> in PASTE_THIS.txt and in the zipped logs.
.PARAMETER StarArgs
  Optional extra launcher arguments, e.g. "-power -podkey XXXXXXXX" or "-licpath 1999@licserver".
.PARAMETER TestRoot
  Test share, default C:\SimKitTest. An existing folder is moved to <TestRoot>_backup_<timestamp>.
.PARAMETER Np
  Number of processes for the batch runs (default 1).
.PARAMETER RunSolver
  Also runs the solver up to the stopping criteria of the copy. Use a small case or a sim with few steps.
.PARAMETER Interactive
  At the end, opens STAR-CCM+ on the test case with the SimKit menu, for the GUI part of TESTING.txt.
.PARAMETER HeatSim
  Solved heat map case (R002_heat.sim of an earlier run). It is copied and the step 09b is skipped.
.PARAMETER Only
  Regular expression on the step names, e.g. "heat". The other steps are skipped, except the build of the test sim.
.PARAMETER KitSource
  The _SIMKIT folder to test. Default is the parent folder of this script.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File Run-SimKitTests.ps1 -Star "C:\Program Files\Siemens\19.02.009" -Sim "D:\cases\test.sim" -LicenseFile "1999@licserver"
#>
param(
  [Parameter(Mandatory = $true)][string]$Star,
  [string]$Sim = "",
  [string]$LicenseFile = "",
  [string]$StarArgs = "",
  [string]$TestRoot = "C:\SimKitTest",
  [int]$Np = 1,
  [switch]$RunSolver,
  [switch]$Interactive,
  [string]$Only = "",
  [string]$HeatSim = "",
  [string]$KitSource = ""
)

$ErrorActionPreference = "Stop"
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"

# ------------------------------------------------------------------ helpers
function Find-Launcher([string]$p) {
  if (Test-Path $p -PathType Leaf) { return (Resolve-Path $p).Path }
  if (-not (Test-Path $p -PathType Container)) { throw "STAR-CCM+ path not found: $p" }
  $hit = Get-ChildItem -Path $p -Recurse -Filter "starccm+.bat" -ErrorAction SilentlyContinue |
         Where-Object { $_.FullName -match "\\star\\bin\\starccm\+\.bat$" } | Select-Object -First 1
  if (-not $hit) { throw "No star\bin\starccm+.bat found under $p" }
  return $hit.FullName
}

$results = $null
function Log([string]$msg) {
  Write-Host $msg
  Add-Content -Path (Join-Path $results "script.log") -Value $msg
}

function Invoke-Star([string]$name, [string[]]$starArgs, [string]$action) {
  if ($Only -and $name -ne "01_build_testsim" -and $name -notmatch $Only) { return "skip" }
  $log = Join-Path $results ("{0}.log" -f $name)
  $env:SIMKIT_ACTION = $action
  Log ("--- {0}: starccm+ {1}   (SIMKIT_ACTION='{2}')" -f $name, ($starArgs -join " "), $action)
  $t0 = Get-Date
  & cmd.exe /c "`"$script:launcher`" $($starArgs -join ' ') > `"$log`" 2>&1"
  $rc = $LASTEXITCODE
  $dt = [int]((Get-Date) - $t0).TotalSeconds
  Log ("    exit code {0}, {1} s, log {2}" -f $rc, $dt, $log)
  $env:SIMKIT_ACTION = ""
  return $rc
}

# ------------------------------------------------------------------ 0. environment
if ([string]::IsNullOrEmpty($KitSource)) { $KitSource = Split-Path -Parent $PSScriptRoot }
if (-not (Test-Path (Join-Path $KitSource "SimKit.java"))) { throw "SimKit.java not found in KitSource '$KitSource'" }
if ($Sim -and -not (Test-Path $Sim -PathType Leaf)) { throw "Sim file not found: $Sim" }
$script:launcher = Find-Launcher $Star

if (Test-Path $TestRoot) {
  $bak = "{0}_backup_{1}" -f $TestRoot, $stamp
  Move-Item -Path $TestRoot -Destination $bak
  Write-Host "Existing test share moved to $bak"
}
New-Item -ItemType Directory -Force -Path $TestRoot | Out-Null
$results = Join-Path $TestRoot "results"
New-Item -ItemType Directory -Force -Path $results | Out-Null

Log "SimKit batch validation  $stamp"
Log ("launcher      : {0}" -f $script:launcher)
Log ("test sim      : {0}" -f $(if ($Sim) { "$Sim ({0:N1} MB)" -f ((Get-Item $Sim).Length / 1MB) } else { "built by BuildSimKitTestSim.java" }))
Log ("kit source    : {0}" -f $KitSource)
Log ("test share    : {0}" -f $TestRoot)
Log ("licence       : {0}" -f $(if ($LicenseFile) { "CDLMD_LICENSE_FILE set by script" } else { "not set by script (existing environment)" }))
Log ("extra args    : {0}" -f $StarArgs)
Log ("windows / ps  : {0} / {1}" -f [Environment]::OSVersion.VersionString, $PSVersionTable.PSVersion)

if ($LicenseFile) { $env:CDLMD_LICENSE_FILE = $LicenseFile }
Remove-Item Env:SIMKIT_HOME -ErrorAction SilentlyContinue   # the kit finds its own root
$env:SIMKIT_GUI = ""

$verLog = Join-Path $results "00_version.log"
& cmd.exe /c "`"$script:launcher`" -version > `"$verLog`" 2>&1"
Log ("star version  : {0}" -f ((Get-Content $verLog -ErrorAction SilentlyContinue | Select-String -Pattern "\d+\.\d+\.\d+" | Select-Object -First 1).Line))

# ------------------------------------------------------------------ 1. test share and test case
Copy-Item -Path $KitSource -Destination (Join-Path $TestRoot "_SIMKIT") -Recurse -Force

$common = @()
if ($Np -gt 1) { $common += "-np"; $common += "$Np" }
if ($StarArgs) { $common += $StarArgs }

if (-not $Sim) {
  $scratch = Join-Path $TestRoot "scratch"
  New-Item -ItemType Directory -Force -Path $scratch | Out-Null
  $Sim = Join-Path $scratch "SimKit_testcase.sim"
  $env:SIMKIT_TESTSIM = $Sim
  $builder = Join-Path $TestRoot "_SIMKIT\tests\BuildSimKitTestSim.java"
  $null = Invoke-Star "01_build_testsim" ($common + @("-new", "-batch", "`"$builder`"")) ""
  $env:SIMKIT_TESTSIM = ""
  if (-not (Test-Path $Sim -PathType Leaf)) {
    Log "ERROR: the test sim was not created; see results\01_build_testsim.log."
    Get-Content (Join-Path $results "01_build_testsim.log") -Tail 60 | Set-Content (Join-Path $results "PASTE_THIS.txt")
    throw "test sim build failed - paste $results\PASTE_THIS.txt"
  }
  Log ("test sim      : built {0} ({1:N1} MB)" -f $Sim, ((Get-Item $Sim).Length / 1MB))
}
# Test project cases\SIMKIT_TEST with simkit_project.txt and the run R001_base (R001_base.sim, run.txt).
$case = Join-Path $TestRoot "cases\SIMKIT_TEST"
$runDir = Join-Path $case "R001_base"
New-Item -ItemType Directory -Force -Path $runDir | Out-Null
$caseSim = Join-Path $runDir "R001_base.sim"
Copy-Item -Path $Sim -Destination $caseSim -Force
$now = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss')
@("project=SIMKIT_TEST", "description=SimKit batch validation ($stamp)", "created=$now", "created_by=$env:USERNAME") |
  Set-Content -Path (Join-Path $case "simkit_project.txt") -Encoding ASCII
@("run=R001", "name=base", "comment=", "based_on=", "created=$now", "created_by=$env:USERNAME", "file=R001_base/R001_base.sim") |
  Set-Content -Path (Join-Path $runDir "run.txt") -Encoding ASCII
Log "test run      : $caseSim"

$kit = Join-Path $TestRoot "_SIMKIT"
$q = { param($s) "`"$s`"" }

# ------------------------------------------------------------------ batch runs
$rc = @{}
$rc["calc"]     = Invoke-Star "02_SimKitCalc_selfcheck" ($common + @("-batch", (& $q (Join-Path $kit "lib\generic\SimKitCalc.java")), (& $q $caseSim))) ""
$rc["reports"]  = Invoke-Star "07a_SimKit_reports"      ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "reports"
$rc["reports2"] = Invoke-Star "07b_SimKit_reports_again" ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "reports"
$rc["meshpar"]  = Invoke-Star "07c_SimKit_meshparams"    ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "meshparams"
$rc["meshstudy"] = Invoke-Star "07e_SimKit_meshstudy"    ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "meshstudy"
$rc["names"]    = Invoke-Star "07f_SimKit_names"         ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "names"
$rc["presubmit"] = Invoke-Star "07g_SimKit_presubmit"    ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "presubmit"
$rc["chttest"]  = Invoke-Star "07h_SimKit_chttest"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "chttest"
$rc["cadtest"]  = Invoke-Star "07i_SimKit_cadtest"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "cadtest"
$rc["objtest"]  = Invoke-Star "07j_SimKit_objtest"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "objtest"
$rc["button"]   = Invoke-Star "08_button_Tracker"       ($common + @("-batch", (& $q (Join-Path $kit "buttons\SimKit_CaseTracker.java")), (& $q $caseSim))) ""

# Toolbar buttons are installed, then removed. STAR-CCM+ keeps them in settings.props of the user, which also
# holds licence keys. All settings.props files of the user are copied aside first and restored afterwards, and
# only the MacroPlayFavoriteAction lines are logged.
$setDirs = @((Join-Path $env:LOCALAPPDATA "Siemens"), (Join-Path $env:LOCALAPPDATA "CD-adapco"), (Join-Path $env:APPDATA "Siemens"))
function Get-StarSettingsFiles { foreach ($d in $setDirs) { if (Test-Path $d) { Get-ChildItem $d -Recurse -Filter "settings.props" -ErrorAction SilentlyContinue } } }
function Log-Buttons([string]$when) {
  foreach ($f in Get-StarSettingsFiles) {
    $b = @(Get-Content $f.FullName -ErrorAction SilentlyContinue | Where-Object { $_ -match "^MacroPlayFavoriteAction[0-9]=" })
    # STAR-CCM+ reads "macro ; icon ; tooltip". A button is shown only when the first field is a macro file.
    $ok = @($b | Where-Object { ($_ -replace "^[^=]*=", "").Split(";")[0].Trim() -match "\.java$" }).Count
    Log ("    {0}: {1} favourite-macro line(s), {2} with a macro file first (button shown), in {3}" -f $when, $b.Count, $ok, $f.FullName)
    foreach ($l in $b) { Log ("      " + $l) }
    $tb = Join-Path (Split-Path -Parent $f.FullName) "Toolbars\SimKit"
    $links = @(Get-ChildItem $tb -Filter "*.shadow" -ErrorAction SilentlyContinue)
    Log ("    {0}: SimKit toolbar {1}, {2} button link(s)" -f $when, $(if (Test-Path $tb) { "present" } else { "absent" }), $links.Count)
  }
}
# An open STAR-CCM+ window reads these settings, and its buttons would change while the steps run. The steps
# are skipped in that case.
if ($Only -and "08b_buttons_install 08c_buttons_remove" -notmatch $Only) {
  $rc["buttons"] = "skip"; $rc["buttonsrm"] = "skip"
} elseif (Get-Process starccmw -ErrorAction SilentlyContinue) {
  Log "    08b / 08c skipped: a STAR-CCM+ window is open (these steps write the user's toolbar settings)"
  $rc["buttons"] = "skip"; $rc["buttonsrm"] = "skip"
} else {
$bk = Join-Path $TestRoot "_settings_backup"
New-Item -ItemType Directory -Force $bk | Out-Null
$saved = @{}
$i = 0
$tbSaved = @{}
foreach ($f in Get-StarSettingsFiles) {
  $c = Join-Path $bk ("settings_{0}.props" -f $i); Copy-Item $f.FullName $c -Force; $saved[$f.FullName] = $c
  $tb = Join-Path (Split-Path -Parent $f.FullName) "Toolbars\SimKit"   # the SimKit toolbar the installer makes
  if (Test-Path $tb) { $tc = Join-Path $bk ("toolbar_{0}" -f $i); Copy-Item $tb $tc -Recurse -Force; $tbSaved[$tb] = $tc } else { $tbSaved[$tb] = "" }
  $i++
}
try {
  $rc["buttons"]  = Invoke-Star "08b_buttons_install"   ($common + @("-batch", (& $q (Join-Path $kit "buttons\SimKit_InstallButtons.java")), (& $q $caseSim))) "installbuttons"
  Log-Buttons "after install"
  $rc["buttonsrm"] = Invoke-Star "08c_buttons_remove"   ($common + @("-batch", (& $q (Join-Path $kit "buttons\SimKit_InstallButtons.java")), (& $q $caseSim))) "removebuttons"
  Log-Buttons "after remove"
} finally {
  foreach ($k in $saved.Keys) { Copy-Item $saved[$k] $k -Force }
  foreach ($k in $tbSaved.Keys) {
    Remove-Item $k -Recurse -Force -ErrorAction SilentlyContinue
    if ($tbSaved[$k] -ne "") { Copy-Item $tbSaved[$k] $k -Recurse -Force }
  }
  foreach ($f in Get-StarSettingsFiles) { if (-not $saved.ContainsKey($f.FullName)) { Log ("    new settings file left by the test (not removed): " + $f.FullName) } }
  Remove-Item $bk -Recurse -Force -ErrorAction SilentlyContinue
  Log ("    user STAR-CCM+ settings restored ({0} file(s))" -f $saved.Count)
}
}
if ($RunSolver) {
  $rc["run"]    = Invoke-Star "09_SimKit_run" ($common + @("-batch", ("run," + (Join-Path $kit "SimKit.java")), "-batch-report", (& $q $caseSim))) ""
}
# Heat map: run R002_heat with a solved conjugate heat transfer case.
$heatDir = Join-Path $case "R002_heat"
New-Item -ItemType Directory -Force -Path $heatDir | Out-Null
$heatSimFile = Join-Path $heatDir "R002_heat.sim"
@("run=R002", "name=heat", "comment=", "based_on=", "created=$now", "created_by=$env:USERNAME", "file=R002_heat/R002_heat.sim") |
  Set-Content -Path (Join-Path $heatDir "run.txt") -Encoding ASCII
$env:SIMKIT_TESTSIM = $heatSimFile
$env:SIMKIT_TESTCASE = "heat"
if ($HeatSim) { Copy-Item -Path $HeatSim -Destination $heatSimFile -Force; $rc["heatsim"] = "skip" }
else { $rc["heatsim"] = Invoke-Star "09b_build_heatsim" ($common + @("-new", "-batch", (& $q (Join-Path $kit "tests\BuildSimKitTestSim.java")))) "" }
$env:SIMKIT_TESTSIM = ""
$env:SIMKIT_TESTCASE = ""
$rc["heatmap"]  = Invoke-Star "09c_SimKit_heatmap"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $heatSimFile))) "heatmap"

$rc["saverun"]  = Invoke-Star "10b_SimKit_saverun"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "saverun"
$rc["tracker"]  = Invoke-Star "11_SimKit_tracker"        ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "tracker"
$rc["opensim"]  = Invoke-Star "11b_SimKit_opensim"       ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "opensim"
$rc["study"]    = Invoke-Star "11c_SimKit_study"         ($common + @("-batch", (& $q (Join-Path $kit "SimKit.java")), (& $q $caseSim))) "studytest"

# ------------------------------------------------------------------ PASTE_THIS.txt
$paste = Join-Path $results "PASTE_THIS.txt"
$out = New-Object System.Collections.Generic.List[string]
$out.Add("===== SIMKIT BATCH VALIDATION =====")
$out.Add("date $stamp | launcher $script:launcher")
$out.Add("star version: " + ((Get-Content $verLog -ErrorAction SilentlyContinue | Select-String -Pattern "STAR-CCM\+|Simcenter" | Select-Object -First 1).Line))
$out.Add("exit codes: " + (($rc.GetEnumerator() | Sort-Object Name | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join "  "))
$out.Add("")

$patterns = @(
  "\[BuildTestSim\]", "error:(?!.*deprecat)", "Exception", "Error:", "\[SimKit\]", "\[SimKitCalc\]", "n/a \(", "FAIL", "WARN", "PASS",
  "batch:", "licen", "License", "Could not", "cannot", "Self-check", "GCI", "Gamma", "X=", "p=", "parameter sync",
  "written", "wrote", "saved", "exported", "set-up record", "case card", "list of changes", "case list",
  "plots exported", "scenes exported", "report values", "=> ", "names", "expected", "button", "kit ", "created", "monitors", "not proposed", "already exists", "boundary types", "report\(s\)", "READY", "averaged", "key results", "solution", "residuals", "mass balance", "monitors stable", "y\+ vs", "p_mesh", "follow", "Relative to the base", "mesh size", "boundary values", "scene", "case report", "cells", "case tracker", "new version", "forked", "mesh level", "mesh study", "cells", "toolbar buttons", "favourite", "study", "run R", "submit", "separator", "run label", "open run"
)
$rx = ($patterns | ForEach-Object { $_ }) -join "|"
foreach ($f in Get-ChildItem $results -Filter "0*.log" | Sort-Object Name) {
  $lines = Get-Content $f.FullName -ErrorAction SilentlyContinue
  $out.Add("----- $($f.Name)  ($($lines.Count) lines) -----")
  $hits = $lines | Select-String -Pattern $rx | ForEach-Object { $_.Line.Trim() } | Where-Object { $_ -ne "" }
  $uniq = $hits | Select-Object -Unique
  if ($uniq.Count -gt 80) { $uniq = ($uniq | Select-Object -First 70) + "... ($($uniq.Count - 70) more matching lines in the log)" }
  if (-not $uniq) { $uniq = ($lines | Select-Object -Last 25) }
  foreach ($l in $uniq) { $out.Add($l) }
  $out.Add("")
}

# n/a and error count per [Unn] tag
$all = Get-ChildItem $results -Filter "0*.log" | ForEach-Object { Get-Content $_.FullName -ErrorAction SilentlyContinue }
$tags = $all | Where-Object { $_ -match "n/a|FAIL|Exception|error:" -and $_ -notmatch "warning:" } |
        Select-String -Pattern "\[U\d+\]" -AllMatches | ForEach-Object { $_.Matches } | ForEach-Object { $_.Value }
$out.Add("----- [Unn] tags seen with n/a or errors -----")
if ($tags) { $tags | Group-Object | Sort-Object Name | ForEach-Object { $out.Add(("{0} x{1}" -f $_.Name, $_.Count)) } } else { $out.Add("(none)") }
$out.Add("")
$dep = $all | Where-Object { $_ -match "warning: \[deprecation\]" } | ForEach-Object { ($_ -replace "^.*warning: \[deprecation\] ", "") } | Select-Object -Unique
$out.Add("----- deprecation warnings (compile OK; API deviation to note vs 2402) -----")
if ($dep) { foreach ($d in $dep) { $out.Add($d) } } else { $out.Add("(none)") }
$out.Add("")

$out.Add("----- files produced in the test case -----")
Get-ChildItem $case -Recurse -File | Where-Object { $_.Extension -ne ".sim" } |
  ForEach-Object { $out.Add(("{0}  {1:N0} B" -f $_.FullName.Substring($case.Length + 1), $_.Length)) }
$out.Add("")

$out.Add("===== END =====")

# ------------------------------------------------------------------ licence redaction
# The licence file is never read. Its location, and any path in a folder named 'confidential', is masked in
# PASTE_THIS.txt and in the zipped logs. Licence FEATURE and SIGN lines that a tool echoes are dropped.
$secret = @()
if ($LicenseFile) {
  $secret += $LicenseFile
  try { $d = Split-Path -Parent $LicenseFile; if ($d) { $secret += $d } } catch { }
}
function Redact([string]$s) {
  if ($null -eq $s) { return $s }
  foreach ($x in $secret) { if ($x) { $s = $s.Replace($x, "<licence>") } }
  $s = [regex]::Replace($s, "(?i)[A-Z]:\\[^\s""']*\\confidential(\\[^\s""']*)?", "<confidential path>")
  if ($s -match "(?i)(^|\s)(FEATURE|INCREMENT|SERVER|VENDOR|USE_SERVER)\s|SIGN=|vendor_info=|HOSTID=") { return "<licence line removed>" }
  return $s
}
$out = $out | ForEach-Object { Redact $_ }
$out | Set-Content -Path $paste -Encoding UTF8

# zip of the logs and case outputs, without .sim files, redacted
$zip = Join-Path $TestRoot "simkit_test_results_$stamp.zip"
$tmp = Join-Path $env:TEMP "simkit_zip_$stamp"
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
Copy-Item $results -Destination (Join-Path $tmp "results") -Recurse
Copy-Item (Join-Path $TestRoot "cases") -Destination (Join-Path $tmp "cases") -Recurse
Get-ChildItem $tmp -Recurse -Include "*.sim", "*.sim~" | Remove-Item -Force
Get-ChildItem $tmp -Recurse -File -Include "*.log", "*.txt", "*.csv", "*.html" | ForEach-Object {
  $lines = Get-Content $_.FullName -ErrorAction SilentlyContinue
  if ($lines) { ($lines | ForEach-Object { Redact $_ }) | Set-Content -Path $_.FullName -Encoding UTF8 }
}
Compress-Archive -Path (Join-Path $tmp "*") -DestinationPath $zip -Force
Remove-Item $tmp -Recurse -Force

Write-Host ""
Write-Host "==================================================================="
Write-Host " Done. Paste the content of:"
Write-Host "   $paste"
Write-Host " Full logs and outputs (no .sim files): $zip"
Write-Host "==================================================================="
Get-Content $paste | Select-Object -First 40 | ForEach-Object { Write-Host $_ }
Write-Host "   ... (see the file for the rest)"

# ------------------------------------------------------------------ optional GUI session
if ($Interactive) {
  $env:SIMKIT_ACTION = ""
  Write-Host "Opening STAR-CCM+ with the SimKit menu on the test case (section C of TESTING.txt)..."
  & cmd.exe /c "`"$script:launcher`" $($common -join ' ') -macro `"$(Join-Path $kit 'SimKit.java')`" `"$caseSim`""
}
