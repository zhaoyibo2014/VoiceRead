[Setup]
AppId=VoiceRead.Windows
AppName={cm:AppTitle}
VersionInfoProductName=VoiceRead
VersionInfoDescription=VoiceRead
UninstallDisplayName={cm:AppTitle}
LanguageDetectionMethod=uilanguage
ShowLanguageDialog=no
UsePreviousLanguage=no
AppVersion=1.0.2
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
OutputBaseFilename=VoiceRead-1.0.2-Windows-x64-Setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern

[Languages]
Name: "en"; MessagesFile: "compiler:Default.isl"
Name: "hans"; MessagesFile: "build\locale\ChineseSimplified.isl"
Name: "hant"; MessagesFile: "build\locale\ChineseTraditional.isl"
Name: "ja"; MessagesFile: "compiler:Languages\Japanese.isl"
Name: "ko"; MessagesFile: "compiler:Languages\Korean.isl"
Name: "es"; MessagesFile: "compiler:Languages\Spanish.isl"

[CustomMessages]
AppTitle=VoiceRead
hans.AppTitle=声阅
hant.AppTitle=聲閱

[Files]
Source: "build\image\VoiceRead\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\VoiceRead"; Filename: "{app}\VoiceRead.exe"

[Run]
Filename: "{app}\VoiceRead.exe"; Description: "{cm:LaunchProgram,{cm:AppTitle}}"; Flags: nowait postinstall skipifsilent

[Code]
function SHSetLocalizedName(Path, ModulePath: String; ResourceID: Integer): Integer;
  external 'SHSetLocalizedName@shell32.dll stdcall';
function SHRemoveLocalizedName(Path: String): Integer;
  external 'SHRemoveLocalizedName@shell32.dll stdcall';

procedure CurStepChanged(CurStep: TSetupStep);
var
  Names: String;
begin
  if CurStep = ssPostInstall then begin
    Names := ExpandConstant('{app}\app\voiceread_locale.dll');
    if SHSetLocalizedName(ExpandConstant('{group}\VoiceRead.lnk'), Names, 101) <> 0 then
      Log('Could not set the localized Start menu shortcut name');
    if ExpandConstant('{groupname}') = 'VoiceRead' then
      SHSetLocalizedName(ExpandConstant('{group}'), Names, 101);
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then begin
    SHRemoveLocalizedName(ExpandConstant('{group}\VoiceRead.lnk'));
    if ExpandConstant('{groupname}') = 'VoiceRead' then
      SHRemoveLocalizedName(ExpandConstant('{group}'));
  end;
end;
