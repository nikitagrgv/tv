# Builds and signs TV-ADB-Unlock.apk with no Gradle - just the Android build-tools.
# Run:  powershell -ExecutionPolicy Bypass -File build.ps1
$ErrorActionPreference = 'Stop'

$sdk   = "$env:LOCALAPPDATA\Android\Sdk"
$bt    = "$sdk\build-tools\36.0.0"
$jar   = "$sdk\platforms\android-36\android.jar"
$ks    = "$env:USERPROFILE\.android\debug.keystore"
$here  = Split-Path -Parent $MyInvocation.MyCommand.Path
$build = Join-Path $here 'build'
$outApk = Join-Path $here 'TV-ADB-Unlock.apk'

foreach ($p in @($jar, $ks, "$bt\aapt2.exe", "$bt\d8.bat", "$bt\zipalign.exe", "$bt\apksigner.bat")) {
    if (-not (Test-Path $p)) { throw "missing tool/file: $p" }
}

function Run($exe, [string[]]$a) {
    Write-Host ">> $exe $($a -join ' ')" -ForegroundColor DarkGray
    & $exe @a
    if ($LASTEXITCODE -ne 0) { throw "failed ($LASTEXITCODE): $exe" }
}

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\classes", "$build\dex" | Out-Null

$baseApk = Join-Path $build 'base.apk'
$aligned = Join-Path $build 'aligned.apk'

# 1. Link the manifest into a base APK (no app resources).
Run "$bt\aapt2.exe" @('link','-o',$baseApk,'-I',$jar,
    '--manifest',(Join-Path $here 'AndroidManifest.xml'),
    '--min-sdk-version','21','--target-sdk-version','30')

# 2. Compile Java against android.jar (source 8 so -bootclasspath is honoured).
Run "$env:USERPROFILE\.jdks\openjdk-25.0.2\bin\javac.exe" @('-source','8','-target','8','-nowarn',
    '-bootclasspath',$jar,'-d',"$build\classes",
    (Join-Path $here 'src\com\tvunlock\adb\MainActivity.java'))

# 3. Dex the compiled classes.
$classes = Get-ChildItem -Recurse "$build\classes" -Filter *.class | ForEach-Object { $_.FullName }
Run "$bt\d8.bat" (@('--min-api','21','--lib',$jar,'--output',"$build\dex") + $classes)

# 4. Add classes.dex into the APK (run from the dex dir so the entry name is just "classes.dex").
Push-Location "$build\dex"
try { Run "$bt\aapt.exe" @('add',$baseApk,'classes.dex') } finally { Pop-Location }

# 5. Align, then sign with the debug key.
Run "$bt\zipalign.exe" @('-f','-p','4',$baseApk,$aligned)
Run "$bt\apksigner.bat" @('sign','--ks',$ks,'--ks-pass','pass:android',
    '--ks-key-alias','androiddebugkey','--key-pass','pass:android','--out',$outApk,$aligned)

Run "$bt\apksigner.bat" @('verify','--print-certs',$outApk)
Write-Host "`nBUILT: $outApk" -ForegroundColor Green
Get-Item $outApk | Select-Object Name, Length
