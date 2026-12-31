$ErrorActionPreference = 'Stop'
$previousMiliDir = $env:VOICEREAD_MILI_DIR
Push-Location $PSScriptRoot
try {
    $gitRoot = Split-Path (Split-Path (Get-Command git.exe).Source)
    $bash = Join-Path $gitRoot 'bin\bash.exe'
    if (!(Test-Path $bash)) { $bash = Join-Path $env:ProgramFiles 'Git\bin\bash.exe' }
    & rustup toolchain install 1.101.0 --profile minimal
    if ($LASTEXITCODE -ne 0) { throw 'Rust toolchain installation failed' }
    & $bash ./build-mili.sh
    if ($LASTEXITCODE -ne 0) { throw 'Mili runtime build failed' }

    $runtime = New-Item -ItemType Directory -Force -Path 'build\mili'
    Copy-Item 'build\chibi_tts_ffi.dll' $runtime.FullName
    foreach ($line in Get-Content '..\core-tts-native\mili\models.sha256') {
        $hash, $name = $line -split '\s+'
        $dest = Join-Path $runtime.FullName $name
        if (!(Test-Path $dest) -or (Get-FileHash $dest).Hash -ne $hash) {
            $group = if ($name -like 'mili-yomi-*') { 'mili-yomi-zh' } else { 'mili-tts-zh' }
            $url = "https://huggingface.co/kevinzhow/mili-tts/resolve/v0.2.0/$group/$name"
            & curl.exe -fsSL --retry 3 -o "$dest.part" $url
            if ($LASTEXITCODE -ne 0 -or (Get-FileHash "$dest.part").Hash -ne $hash) { throw "Invalid Mili file $name" }
            Move-Item "$dest.part" $dest -Force
        }
    }
    $env:VOICEREAD_MILI_DIR = $runtime.FullName
    & ..\gradlew.bat -p . test installDist
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    $bundled = New-Item -ItemType Directory -Force -Path 'build\install\VoiceRead\lib\mili'
    Copy-Item 'build\mili\chibi_tts_ffi.dll' $bundled.FullName
    foreach ($line in Get-Content '..\core-tts-native\mili\models.sha256') {
        $name = ($line -split '\s+')[1]
        Copy-Item (Join-Path $runtime.FullName $name) $bundled.FullName
    }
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
    & "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name VoiceRead --app-version 1.0.3 --dest build\image --icon VoiceRead.ico --input build\install\VoiceRead\lib --main-jar VoiceRead-1.0.3.jar --main-class com.voiceread.desktop.ReaderKt --add-modules java.desktop,java.logging,java.xml,java.management,jdk.charsets,jdk.unsupported --java-options "-Dfile.encoding=UTF-8" --java-options '-Djava.library.path=$APPDIR'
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
} finally {
    $env:VOICEREAD_MILI_DIR = $previousMiliDir
    Pop-Location
}
