$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    & ..\gradlew.bat -p . test installDist
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    & cmake -S src\main\native -B build\locale -A x64
    if ($LASTEXITCODE -ne 0) { throw 'Language module configuration failed' }
    & cmake --build build\locale --config Release --target voiceread_locale
    if ($LASTEXITCODE -ne 0) { throw 'Language module build failed' }
    Copy-Item build\locale\Release\voiceread_locale.dll build\install\VoiceRead\lib\
    & cmake -S ..\core-cast-analyzer\src\main\cpp -B build\director -A x64
    if ($LASTEXITCODE -ne 0) { throw 'Director configuration failed' }
    & cmake --build build\director --config Release --target voiceread_director --parallel 3
    if ($LASTEXITCODE -ne 0) { throw 'Director build failed' }
    Copy-Item build\director\Release\voiceread_director.dll build\install\VoiceRead\lib\
    $image = 'build\image\VoiceRead'
    if (Test-Path $image) { Remove-Item -Recurse -Force $image }
    & "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name VoiceRead --app-version 1.0.2 --dest build\image --icon VoiceRead.ico --input build\install\VoiceRead\lib --main-jar VoiceRead-1.0.2.jar --main-class com.voiceread.desktop.ReaderKt --add-modules java.desktop,java.logging,java.xml,java.management,jdk.charsets,jdk.unsupported --java-options "-Dfile.encoding=UTF-8" --java-options '-Djava.library.path=$APPDIR'
    if ($LASTEXITCODE -ne 0) { throw 'jpackage failed' }
    $compiler = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $iscc = if ($compiler) { $compiler.Source } else { Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Inno Setup 6\ISCC.exe' }
    # Inno Setup does not bundle the two Chinese translations. Pin the upstream files.
    $translations = @{
        ChineseSimplified  = '7d544b9bb1d142cfa11f2e5d3cc8abe2e55f8e066c5124e3772675aa236e1278'
        ChineseTraditional = 'ab22b0ebf82969d1c9a7208e0e9f60e5119c0c95b9dacc00eb8e5582c7d3c604'
    }
    foreach ($name in $translations.Keys) {
        $file = "build\locale\$name.isl"
        if (!(Test-Path $file) -or (Get-FileHash $file).Hash -ne $translations[$name]) {
            $url = "https://raw.githubusercontent.com/jrsoftware/issrc/is-6_7_4/Files/Languages/Unofficial/$name.isl"
            Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $file
        }
        if ((Get-FileHash $file).Hash -ne $translations[$name]) { throw "Invalid translation for $name" }
    }
    & $iscc installer.iss
    if ($LASTEXITCODE -ne 0) { throw 'Inno Setup failed' }
} finally { Pop-Location }
