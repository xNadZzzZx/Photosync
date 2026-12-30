#ifndef AppVersion
  #define AppVersion "1.4"
#endif
[Setup]
ChangesAssociations=yes
AppId=PhotoSync.Desktop
AppName=PhotoSync
AppVersion={#AppVersion}
DefaultDirName={localappdata}\Programs\PhotoSync
DefaultGroupName=PhotoSync
PrivilegesRequired=lowest
DisableDirPage=no
DisableProgramGroupPage=yes
OutputDir=..
OutputBaseFilename=PhotoSync-Setup-{#AppVersion}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
SetupIconFile=assets\photosync.ico
UninstallDisplayIcon={app}\PhotoSync.exe
CloseApplications=no
RestartApplications=no

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"

[Files]
Source: "dist\PhotoSync\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\PhotoSync"; Filename: "{app}\PhotoSync.exe"; IconFilename: "{app}\PhotoSync.exe"; AppUserModelID: "PhotoSync.Desktop"
Name: "{autodesktop}\PhotoSync"; Filename: "{app}\PhotoSync.exe"; IconFilename: "{app}\PhotoSync.exe"; AppUserModelID: "PhotoSync.Desktop"; Tasks: desktopicon

[Registry]
; Advertise a choice. Leave UserChoice and the extension defaults alone.
Root: HKCU; Subkey: "Software\RegisteredApplications"; ValueType: string; ValueName: "PhotoSync"; ValueData: "Software\PhotoSync\Capabilities"; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities"; ValueType: string; ValueName: "ApplicationName"; ValueData: "PhotoSync"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities"; ValueType: string; ValueName: "ApplicationDescription"; ValueData: "View pictures in PhotoSync without adding them to a synced folder."
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities"; ValueType: string; ValueName: "ApplicationIcon"; ValueData: "{app}\PhotoSync.exe,0"
Root: HKCU; Subkey: "Software\Classes\PhotoSync.Image"; ValueType: string; ValueData: "PhotoSync picture"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\PhotoSync.Image\DefaultIcon"; ValueType: string; ValueData: "{app}\PhotoSync.exe,0"
Root: HKCU; Subkey: "Software\Classes\PhotoSync.Image\shell\open\command"; ValueType: string; ValueData: """{app}\PhotoSync.exe"" ""%1"""
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe"; ValueType: string; ValueName: "FriendlyAppName"; ValueData: "PhotoSync"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\shell\open\command"; ValueType: string; ValueData: """{app}\PhotoSync.exe"" ""%1"""
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities\FileAssociations"; ValueType: string; ValueName: ".png"; ValueData: "PhotoSync.Image"
Root: HKCU; Subkey: "Software\Classes\.png\OpenWithProgids"; ValueType: string; ValueName: "PhotoSync.Image"; ValueData: ""; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\SupportedTypes"; ValueType: string; ValueName: ".png"; ValueData: ""
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities\FileAssociations"; ValueType: string; ValueName: ".jpg"; ValueData: "PhotoSync.Image"
Root: HKCU; Subkey: "Software\Classes\.jpg\OpenWithProgids"; ValueType: string; ValueName: "PhotoSync.Image"; ValueData: ""; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\SupportedTypes"; ValueType: string; ValueName: ".jpg"; ValueData: ""
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities\FileAssociations"; ValueType: string; ValueName: ".jpeg"; ValueData: "PhotoSync.Image"
Root: HKCU; Subkey: "Software\Classes\.jpeg\OpenWithProgids"; ValueType: string; ValueName: "PhotoSync.Image"; ValueData: ""; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\SupportedTypes"; ValueType: string; ValueName: ".jpeg"; ValueData: ""
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities\FileAssociations"; ValueType: string; ValueName: ".bmp"; ValueData: "PhotoSync.Image"
Root: HKCU; Subkey: "Software\Classes\.bmp\OpenWithProgids"; ValueType: string; ValueName: "PhotoSync.Image"; ValueData: ""; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\SupportedTypes"; ValueType: string; ValueName: ".bmp"; ValueData: ""
Root: HKCU; Subkey: "Software\PhotoSync\Capabilities\FileAssociations"; ValueType: string; ValueName: ".webp"; ValueData: "PhotoSync.Image"
Root: HKCU; Subkey: "Software\Classes\.webp\OpenWithProgids"; ValueType: string; ValueName: "PhotoSync.Image"; ValueData: ""; Flags: uninsdeletevalue
Root: HKCU; Subkey: "Software\Classes\Applications\PhotoSync.exe\SupportedTypes"; ValueType: string; ValueName: ".webp"; ValueData: ""

[Run]
Filename: "{app}\PhotoSync.exe"; Description: "Open PhotoSync"; Flags: nowait postinstall skipifsilent

[Code]
function CheckStopped(Exe: String; Command: String): Boolean;
var
  Code: Integer;
begin
  Result := True;
  if FileExists(Exe) then
  begin
    Result := Exec(Exe, Command, '', SW_HIDE, ewWaitUntilTerminated, Code);
    if Result then Result := Code = 0;
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  if not CheckStopped(ExpandConstant('{app}\PhotoSync.exe'), 'prepare-upgrade') then
    Result := 'Open PhotoSync, pause background sync, close PhotoSync, then retry setup.'
  else if FileExists(ExpandConstant('{localappdata}\PhotoSync\bin\PhotoSync.exe')) then
    Result := 'An older PhotoSync installation was detected. Stop background sync in the old application before migrating. Rename its bin\PhotoSync.exe to PhotoSync-old.exe (keep all other data), then retry setup.';
end;

function InitializeUninstall(): Boolean;
begin
  Result := CheckStopped(ExpandConstant('{app}\PhotoSync.exe'), 'prepare-uninstall');
  if not Result then
    MsgBox('Pause background sync and close PhotoSync before uninstalling. Your data will not be deleted.', mbError, MB_OK);
end;
