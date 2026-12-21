; Inno Setup 6 script. Build: iscc /DAppVersion=0.1.0 packaging\installer.iss
; Expects (relative to this file's parent = project root):
;   dist\JP-Finetune\            PyInstaller onedir output
;   vendor\llama.cpp\            from scripts\fetch_vendor.py
;   build\python\                embeddable Python 3.11 with pip pre-installed (ci\prepare_runtime.ps1)
;   requirements-runtime.txt
#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif

[Setup]
AppId={{6F1B7C1E-4E0B-4C57-9A53-3B0E5B1A7A10}
AppName=JP-Finetune
AppVersion={#AppVersion}
AppPublisher=JP-Finetune
DefaultDirName={autopf}\JPFinetune
DefaultGroupName=JP-Finetune
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=..\installer_out
OutputBaseFilename=JP-Finetune-Setup-{#AppVersion}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
DisableProgramGroupPage=yes
UninstallDisplayName=JP-Finetune

[Languages]
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"

[Tasks]
Name: "desktopicon"; Description: "デスクトップにアイコンを作成する"; Flags: unchecked

[Files]
Source: "..\dist\JP-Finetune\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
Source: "..\vendor\llama.cpp\*"; DestDir: "{app}\vendor\llama.cpp"; Flags: recursesubdirs ignoreversion
Source: "..\build\python\*"; DestDir: "{app}\python"; Flags: recursesubdirs ignoreversion
Source: "..\requirements-runtime.txt"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\JP-Finetune"; Filename: "{app}\JP-Finetune.exe"
Name: "{autodesktop}\JP-Finetune"; Filename: "{app}\JP-Finetune.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\JP-Finetune.exe"; Description: "JP-Finetune を起動して初回セットアップ(PyTorch導入)を行う"; Flags: postinstall nowait skipifsilent

[UninstallDelete]
; The first-run runtime lives in %LOCALAPPDATA%\JPFinetune (multi-GB); removed on uninstall.
Type: filesandordirs; Name: "{localappdata}\JPFinetune"
