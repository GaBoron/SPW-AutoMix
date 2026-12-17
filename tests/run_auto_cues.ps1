<#
.EXAMPLE
& .\tests\run_auto_cues.ps1 -Package .\build\libs\SPW-AutoMix-v1.1.0.spmod
#>
param(
    [Parameter(Mandatory)][string]$Package,
    [string]$Toolchain = "$PSScriptRoot/../../spw status/build/tools",
    [string]$HostJar = "E:/SteamLibrary/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll",
    [string]$RuntimeJava
)

$ErrorActionPreference = 'Stop'
$packagePath = (Resolve-Path -LiteralPath $Package).ProviderPath
$hostPath = (Resolve-Path -LiteralPath $HostJar).ProviderPath
$hostResources = Join-Path (Split-Path -Parent $hostPath) 'resources'
$kotlinLib = (Resolve-Path -Path "$Toolchain/kotlin/kotlinc/lib").ProviderPath
if (!$RuntimeJava) {
    $RuntimeJava = Get-ChildItem -Path "$Toolchain/jdk25" -Directory -ErrorAction SilentlyContinue | ForEach-Object {
        Get-Item -LiteralPath "$($_.FullName)/bin/java.exe" -ErrorAction SilentlyContinue
    } | Select-Object -First 1 -ExpandProperty FullName
}
if (!$RuntimeJava) { $RuntimeJava = (Get-Command java -ErrorAction SilentlyContinue).Source }
if (!$RuntimeJava) { throw "JDK 25 is missing from $Toolchain/jdk25 and PATH" }
$compilerJava = $env:AUTOMIX_BUILD_JAVA
if (!$compilerJava) { $compilerJava = (Get-Command java -ErrorAction SilentlyContinue).Source }
if (!$compilerJava) { $compilerJava = $RuntimeJava }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$tempRoot = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).ProviderPath
$work = (New-Item -ItemType Directory -Path (Join-Path $tempRoot "automix-cues-$([Guid]::NewGuid())")).FullName
try {
    [IO.Compression.ZipFile]::ExtractToDirectory($packagePath, "$work/plugin")
    $pluginClasses = "$work/plugin/classes"
    $testClasses = "$work/tests"
    $classpath = "$pluginClasses;$work/plugin/lib/*;$kotlinLib/kotlin-stdlib.jar;$hostPath"
    $compileClasspath = @($pluginClasses, "$kotlinLib/kotlin-stdlib.jar", $hostPath)
    $compileClasspath += @(Get-ChildItem "$work/plugin/lib/*.jar" | Select-Object -ExpandProperty FullName)
    & $compilerJava -cp "$kotlinLib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib `
        -classpath ($compileClasspath -join ';') "-Xfriend-paths=$pluginClasses" -jvm-target 25 -d $testClasses `
        "$PSScriptRoot/AutoCueTests.kt" "$PSScriptRoot/../test/SpotifyMixTests.kt" `
        "$PSScriptRoot/../test/SpotifySequenceTests.kt" `
        "$PSScriptRoot/../test/SpotifySectionTests.kt" "$PSScriptRoot/../test/SpotifyCueTests.kt" `
        "$PSScriptRoot/../test/TimeStretchTests.kt" "$PSScriptRoot/../test/LiveTempoTests.kt"
    if ($LASTEXITCODE -ne 0) { throw 'Could not compile the Kotlin cue tests.' }

    $results = @{}
    $javaOptions = @('--enable-native-access=ALL-UNNAMED', "-Dcompose.application.resources.dir=$hostResources",
        "-Djava.io.tmpdir=$work", '-Dfile.encoding=UTF-8')
    Write-Output 'AutoCueTests'
    & $RuntimeJava @javaOptions -cp "$testClasses;$classpath" automix.AutoCueTestsKt
    $results.AutoCueTests = $LASTEXITCODE
    Write-Output 'SpotifyMixTests'
    & $RuntimeJava @javaOptions -cp "$testClasses;$classpath" automix.SpotifyMixTestsKt $work
    $results.SpotifyMixTests = $LASTEXITCODE
    Write-Output 'HostProbe'
    & $RuntimeJava @javaOptions -cp $classpath "$PSScriptRoot/HostProbe.java" --symbol-cache "$work/host-symbols.gz"
    $results.HostProbe = $LASTEXITCODE
    $failures = @($results.GetEnumerator() | Where-Object { $_.Value -ne 0 } | Select-Object -ExpandProperty Key)
    if ($failures.Count) { throw "Regression checks failed: $($failures -join ', ')" }
} finally {
    if ([IO.Path]::GetDirectoryName($work) -eq $tempRoot.TrimEnd('\', '/')) {
        Add-Type -AssemblyName Microsoft.VisualBasic
        [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteDirectory($work, "OnlyErrorDialogs", "SendToRecycleBin")
    }
}
