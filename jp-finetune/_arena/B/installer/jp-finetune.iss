; Inno Setup script. Expects the staged tree in ..\build\stage (see ci/build-windows.yml):
;   JP-Finetune.exe + _internal\   (PyInstaller onedir output)
;   app\jpft\*.py, app\requirements.txt
;   runtime\   (embeddable Python + pip)
;   vendor\llama.cpp\   (convert scripts + llama-quantize.exe)
#define AppName "JP-Finetune"
#define AppVersion "0.1.0"

[Setup]
AppId={{6F1B0C52-7A3E-4D55-9B1A-4A8E2C7D1F30}
AppName={#AppName}
AppVersion={#AppVersion}
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
; per-user install: first-run pip install must be able to write into runtime\
PrivilegesRequired=lowest
OutputDir=..\build\installer
OutputBaseFilename=JP-Finetune-Setup-{#AppVersion}
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
WizardStyle=modern
DisableProgramGroupPage=yes

[Languages]
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"

[Files]
Source: "..\build\stage\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{group}\{#AppName}"; Filename: "{app}\JP-Finetune.exe"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\JP-Finetune.exe"; Tasks: desktopicon

[Tasks]
Name: "desktopicon"; Description: "デスクトップにアイコンを作成"; Flags: unchecked

[Run]
Filename: "{app}\JP-Finetune.exe"; Description: "JP-Finetune を起動"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; pip-installed packages created after install
Type: filesandordirs; Name: "{app}\runtime\Lib"
Type: filesandordirs; Name: "{app}\runtime\Scripts"
