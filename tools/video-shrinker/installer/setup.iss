; Setup for the SMB Sync PC app (Inno Setup 6.7 or newer). Build with build.ps1, which passes AppVersion.
#ifndef AppVersion
  #error Build this with build.ps1
#endif
#define AppName "SMB Sync video shrinker"
#define Exe "SMBSyncShrinker.exe"
#define RunKey "Software\Microsoft\Windows\CurrentVersion\Run"

[Setup]
AppId={{6B1B0E0B-6B0C-4B7E-9C55-2F1D6C1E7A44}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher=SMB Sync
AppPublisherURL=https://github.com/DerwinRalph/smb-sync
VersionInfoVersion={#AppVersion}
; For this Windows user only, so no administrator rights are needed.
PrivilegesRequired=lowest
DefaultDirName={autopf}\SMB Sync Shrinker
DisableDirPage=no
DisableProgramGroupPage=yes
DisableReadyPage=no
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
; Stopped by hand below: it has no window to close.
CloseApplications=no
SetupIconFile=icon.ico
UninstallDisplayIcon={app}\{#Exe}
UninstallDisplayName={#AppName}
OutputDir=..\..\..\dist
OutputBaseFilename=SMBSyncShrinkerSetup
WizardStyle=modern dynamic
Compression=lzma2
SolidCompression=yes

[Files]
Source: "..\target\release\{#Exe}"; DestDir: "{app}"; Flags: ignoreversion
Source: "icon.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#Exe}"; IconFilename: "{app}\icon.ico"; Comment: "Shows what it is doing"

[Tasks]
Name: startup; Description: "Start with Windows (recommended)"
Name: ffmpeg; Description: "Install ffmpeg, the free video converter it needs (downloads about 100 MB)"; Check: FfmpegMissing

[Registry]
Root: HKCU; Subkey: "{#RunKey}"; ValueType: string; ValueName: "{#AppName}"; ValueData: """{app}\{#Exe}"" --background"; Flags: uninsdeletevalue; Tasks: startup
Root: HKCU; Subkey: "{#RunKey}"; ValueType: none; ValueName: "{#AppName}"; Flags: deletevalue; Tasks: not startup

[Run]
Filename: "{app}\{#Exe}"; Parameters: "--background"; Description: "Start it now"; Flags: postinstall nowait skipifsilent; Check: FfmpegReady
; A silent update puts it back to work without asking.
Filename: "{app}\{#Exe}"; Parameters: "--background"; Flags: nowait; Check: SilentAndReady

[UninstallDelete]
Type: files; Name: "{app}\shrinker-error.txt"
Type: filesandordirs; Name: "{%TEMP}\smbsync-shrinker"

[Messages]
WizardSelectDir=Install location
SelectDirDesc=This is only for the program. Video copies stay in your backup folder.
SelectDirLabel3=Setup will install [name] here:
SelectDirBrowseLabel=To pick another folder, click Browse.
WizardSelectTasks=Options
SelectTasksDesc=Choose what setup should do.
SelectTasksLabel2=You can change these later by running this setup again.
WizardReady=Ready to install
ReadyLabel1=
ReadyLabel2a=Click Install to continue, or Back to change something.
ReadyMemoDir=Install location:
ReadyMemoTasks=Options:
FinishedLabelNoIcons=Setup is done.
FinishedLabel=Setup is done.
ClickFinish=

[Code]
const
  OurKey = 'Software\SMB Sync Shrinker';
  OldUninstall = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\SMBSyncShrinker';

var
  Ffmpeg, Folders: String;
  Nvidia, Usable: Boolean;
  FolderCount: Integer;
  PcPage: TOutputMsgMemoWizardPage;

function Winget: String;
begin
  Result := ExpandConstant('{localappdata}\Microsoft\WindowsApps\winget.exe');
end;

{ Asks the app itself what it finds on this PC, so setup and app always agree. }
procedure CheckPc(Exe: String);
var
  Ini: String;
  Code, I: Integer;
begin
  Ini := ExpandConstant('{tmp}\pc.ini');
  DeleteFile(Ini);
  Exec(Exe, '--setup-check "' + Ini + '"', '', SW_HIDE, ewWaitUntilTerminated, Code);
  Ffmpeg := GetIniString('pc', 'ffmpeg', '', Ini);
  Usable := GetIniInt('pc', 'usable', 0, 0, 1, Ini) = 1;
  Nvidia := GetIniInt('pc', 'nvidia', 0, 0, 1, Ini) = 1;
  FolderCount := GetIniInt('pc', 'folders', 0, 0, 1000, Ini);
  Folders := '';
  for I := 1 to FolderCount do
    Folders := Folders + '    ' + GetIniString('pc', 'folder' + IntToStr(I), '', Ini) + #13#10;
end;

function FfmpegMissing: Boolean;
begin
  Result := Ffmpeg = '';
end;

function FfmpegReady: Boolean;
begin
  Result := Ffmpeg <> '';
end;

function SilentAndReady: Boolean;
begin
  Result := WizardSilent and FfmpegReady;
end;

function BackupText: String;
begin
  if FolderCount > 0 then
    Result := 'Photo backups found:' + #13#10 + Folders
  else
    Result := 'Photo backups: none yet.' + #13#10 +
      '    Turn on Photo backup in SMB Sync on your phone. It is found automatically.' + #13#10;
end;

function PcText: String;
begin
  if Nvidia then
    Result := 'NVIDIA graphics card: found' + #13#10
  else
    Result := 'NVIDIA graphics card: NOT FOUND' + #13#10 +
      '    Shrinking needs one. You can install anyway, but videos will not be shrunk on this PC.' + #13#10;
  Result := Result + #13#10;
  if Ffmpeg = '' then
    Result := Result + 'ffmpeg (video converter): not installed' + #13#10 + '    Setup can install it for you.' + #13#10
  else begin
    Result := Result + 'ffmpeg (video converter): found' + #13#10 + '    ' + Ffmpeg + #13#10;
    if not Usable then
      Result := Result + '    This version cannot use an NVIDIA card. Install a full build of ffmpeg.' + #13#10;
  end;
  Result := Result + #13#10 + BackupText;
end;

procedure InitializeWizard;
begin
  ExtractTemporaryFile('{#Exe}');
  CheckPc(ExpandConstant('{tmp}\{#Exe}'));
  PcPage := CreateOutputMsgMemoPage(wpWelcome, 'Your PC',
    'This app makes small 1080p copies of the videos your phone backs up. The originals are never changed.',
    'What setup found:', PcText);
end;

{ The folder must be writable without administrator rights. }
function CanWrite(Dir: String): Boolean;
var
  Existed: Boolean;
  Test: String;
begin
  Existed := DirExists(Dir);
  Result := ForceDirectories(Dir);
  if Result then begin
    Test := AddBackslash(Dir) + 'smbsync-setup-test.tmp';
    Result := SaveStringToFile(Test, 'x', False);
    DeleteFile(Test);
  end;
  if not Existed then
    RemoveDir(Dir);
end;

function NextButtonClick(Page: Integer): Boolean;
begin
  Result := True;
  if (Page = wpSelectDir) and not CanWrite(WizardDirValue) then begin
    SuppressibleMsgBox('Windows does not allow installing into this folder without administrator rights. Choose another folder.', mbError, MB_OK, IDOK);
    Result := False;
  end;
end;

procedure StopApp;
var
  Code: Integer;
begin
  { With the converter it may have started; a half-made copy is cleaned up at the next start. }
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /T /IM {#Exe}', '', SW_HIDE, ewWaitUntilTerminated, Code);
  Sleep(700);
end;

{ Versions before 2.4 installed themselves, always into the same folder. }
procedure RemoveOldInstall;
var
  Old: String;
begin
  if not RegKeyExists(HKCU, OldUninstall) then exit;
  RegDeleteKeyIncludingSubkeys(HKCU, OldUninstall);
  RegDeleteValue(HKCU, '{#RunKey}', '{#AppName}');
  Old := ExpandConstant('{localappdata}\Programs\SMB Sync Shrinker');
  if CompareText(RemoveBackslash(ExpandConstant('{app}')), Old) <> 0 then begin
    DeleteFile(Old + '\{#Exe}');
    DeleteFile(Old + '\shrinker-error.txt');
    RemoveDir(Old);
  end;
end;

{ Moving to another folder during an update: the program is taken out of the old one. }
procedure RemovePreviousFolder;
var
  Old: String;
begin
  Old := RemoveBackslash(WizardForm.PrevAppDir);
  if (Old = '') or (CompareText(Old, RemoveBackslash(ExpandConstant('{app}'))) = 0) then exit;
  DelTree(Old + '\unins0*.*', False, True, False);
  DeleteFile(Old + '\{#Exe}');
  DeleteFile(Old + '\icon.ico');
  DeleteFile(Old + '\shrinker-error.txt');
  RemoveDir(Old);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopApp;
  RemoveOldInstall;
  RemovePreviousFolder;
  Result := '';
end;

procedure InstallFfmpeg;
var
  Code: Integer;
begin
  WizardForm.StatusLabel.Caption := 'Downloading and installing ffmpeg. This can take a few minutes...';
  WizardForm.FilenameLabel.Caption := '';
  WizardForm.ProgressGauge.Style := npbstMarquee;
  try
    Exec(Winget, 'install --id Gyan.FFmpeg -e --source winget --silent --accept-source-agreements --accept-package-agreements --disable-interactivity',
      '', SW_HIDE, ewWaitUntilTerminated, Code);
  finally
    WizardForm.ProgressGauge.Style := npbstNormal;
  end;
  CheckPc(ExpandConstant('{app}\{#Exe}'));
  if Ffmpeg <> '' then
    RegWriteDWordValue(HKCU, OurKey, 'InstalledFfmpeg', 1)
  else
    SuppressibleMsgBox('ffmpeg could not be installed (code ' + IntToStr(Code) + ').' + #13#10#13#10 +
      'Check the internet connection and run this setup again, or get it from https://www.gyan.dev/ffmpeg/builds/ and copy ffmpeg.exe and ffprobe.exe to C:\ffmpeg\bin.',
      mbError, MB_OK, IDOK);
end;

procedure CurStepChanged(Step: TSetupStep);
begin
  if (Step = ssPostInstall) and WizardIsTaskSelected('ffmpeg') then
    InstallFfmpeg;
end;

procedure CurPageChanged(Page: Integer);
begin
  if Page <> wpFinished then exit;
  if Ffmpeg = '' then
    WizardForm.FinishedLabel.Caption := 'Installed, but videos cannot be shrunk until ffmpeg is installed. Run this setup again to add it.'
  else
    WizardForm.FinishedLabel.Caption := 'It works by itself in the background. Open it from the Start menu to see what it is doing.' + #13#10#13#10 + BackupText;
end;

procedure CurUninstallStepChanged(Step: TUninstallStep);
var
  Ours: Cardinal;
  Code: Integer;
begin
  if Step = usUninstall then
    StopApp;
  if Step <> usPostUninstall then exit;
  if RegQueryDWordValue(HKCU, OurKey, 'InstalledFfmpeg', Ours) and (Ours = 1) then
    if SuppressibleMsgBox('Setup also installed ffmpeg on this PC. Remove it too?' + #13#10#13#10 + 'Choose No if other programs use it.', mbConfirmation, MB_YESNO or MB_DEFBUTTON2, IDNO) = IDYES then
      Exec(Winget, 'uninstall --id Gyan.FFmpeg -e --silent --disable-interactivity --accept-source-agreements', '', SW_HIDE, ewWaitUntilTerminated, Code);
  RegDeleteKeyIncludingSubkeys(HKCU, OurKey);
end;
