[Setup]
AppId=VoiceRead.Windows
AppName=VoiceRead
AppVersion=1.0.0
AppPublisher=VoiceRead
DefaultDirName={localappdata}\Programs\VoiceRead
DefaultGroupName=VoiceRead
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.17763
UninstallDisplayIcon={app}\VoiceRead.exe
SetupIconFile=VoiceRead.ico
OutputDir=build\release
OutputBaseFilename=VoiceRead-1.0.0-Windows-x64-Setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern

[Files]
Source: "build\image\VoiceRead\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\VoiceRead"; Filename: "{app}\VoiceRead.exe"

[Run]
Filename: "{app}\VoiceRead.exe"; Description: "Launch VoiceRead"; Flags: nowait postinstall skipifsilent
