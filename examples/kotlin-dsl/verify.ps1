#Requires -Version 7.0
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$GradleHome = $env:GRADLE_USER_HOME
)
$ErrorActionPreference = 'Stop'
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { (Get-Command java).Source }
if (!$GradleHome) { $GradleHome = Join-Path $HOME '.gradle' }
$gradleLib = Get-ChildItem -Path "$GradleHome/wrapper/dists/gradle-9.2.1-bin/*/gradle-9.2.1/lib/kotlin-compiler-embeddable-2.2.20.jar" |
    Select-Object -First 1 -ExpandProperty DirectoryName
$gson = Get-ChildItem -Path "$GradleHome/caches/modules-2/files-2.1/com.google.code.gson/gson/2.10.1/*/gson-2.10.1.jar" |
    Select-Object -First 1 -ExpandProperty FullName
if (!$gradleLib -or !$gson) { throw 'Missing Gradle 9.2.1 or Gson 2.10.1 cache. See README.md.' }
$cp = "$gradleLib/kotlin-stdlib-2.2.20.jar;$gson"
$out = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../build/kotlin-dsl'))
$null = New-Item -ItemType Directory -Path $out -Force
$jar = Join-Path $out 'examples.jar'
$sources = 'Scenario.kt', 'Examples.kt', 'Verify.kt' | ForEach-Object { Join-Path $PSScriptRoot $_ }
& $java -Xmx768m -XX:ActiveProcessorCount=4 -cp "$gradleLib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 21 -classpath $cp -d $jar @sources
if ($LASTEXITCODE) { throw 'Kotlin compilation failed.' }
& $java -cp "$jar;$cp" bridge.example.VerifyKt $out
if ($LASTEXITCODE) { throw 'Kotlin scenario checks failed.' }
