$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    & ..\gradlew.bat -p . test installDist
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    $image = 'build\image\VoiceRead'
    if (Test-Path $image) { Remove-Item -Recurse -Force $image }
    & "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name VoiceRead --app-version 1.0.0 --dest build\image --icon VoiceRead.ico --input build\install\VoiceRead\lib --main-jar VoiceRead-1.0.0.jar --main-class com.voiceread.desktop.ReaderKt --add-modules java.desktop,java.logging,java.xml,java.management,jdk.charsets,jdk.unsupported --java-options "-Dfile.encoding=UTF-8"
    if ($LASTEXITCODE -ne 0) { throw 'jpackage failed' }
    $compiler = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $iscc = if ($compiler) { $compiler.Source } else { Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Inno Setup 6\ISCC.exe' }
    & $iscc installer.iss
    if ($LASTEXITCODE -ne 0) { throw 'Inno Setup failed' }
} finally { Pop-Location }
