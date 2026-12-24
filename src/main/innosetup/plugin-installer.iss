; Installer for the plugins of the Jagex Launcher. Build it with: mvnw verify -PbuildInstaller
;
; It has no plugin in it and knows none by name. It contains the engine and a Java for it, asks the engine which plugins there
; are, shows them in a checklist, and has the engine install or remove what the user changed. See PluginSetup.java.
;
; Needs no admin rights: the folder is the user's own (see DefaultDir), and the Jagex Launcher lets every user write to its folder. Changing the
; launcher breaks its signature, but it still runs.
;
; When a plugin has questions, such as which file, a page asks them in the words of the plugin. See Question.java.
;
; Options, besides those of Inno Setup:
;   /PLUGINS=a,b       without questions (/VERYSILENT): install these and remove the others. Without it, those that are there
;                      get their newest version
;   /ANSWERS=<file>    for plugins with questions, without questions: lines with the key, a tab and the answer
;   /LAUNCHER=<path>   for tests: a copy of the launcher, with the records next to it. The real launcher is left alone

#if !Defined(Payload) || !Defined(Engine) || !Defined(OutDir) || !Defined(Version)
  #error Build this with: mvnw verify -PbuildInstaller
#endif
; Another id for a test build, so that Windows does not mix it up with the real one.
#ifndef AppGuid
  #define AppGuid "6B0B7B0E-6C0B-4E0B-9B53-5B1C3E6A7D42"
#endif
#define Name "Better Jagex Launcher"

[Setup]
AppId={{{#AppGuid}}
AppName={#Name}
AppVersion={#Version}
AppPublisher={#Name}
DefaultDirName={code:DefaultDir}
DisableDirPage=yes
DisableProgramGroupPage=yes
DisableWelcomePage=no
PrivilegesRequired=lowest
WizardStyle=modern
; Room for the music.
WizardSizePercent=145,120
UninstallDisplayName={#Name}
SetupIconFile=icon.ico
; The uninstaller has the same icon.
UninstallDisplayIcon={uninstallexe}
OutputDir={#OutDir}
OutputBaseFilename=BetterJagexLauncherSetup
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible

[Messages]
WelcomeLabel2=This adds plugins to the Jagex Launcher on your computer, or removes them.%n%nThe Jagex Launcher is closed first. Plugins get new versions by themselves when it updates.

[InstallDelete]
Type: filesandordirs; Name: "{app}\engine"

[UninstallDelete]
Type: dirifempty; Name: "{app}\plugins"
Type: files; Name: "{app}\test-launcher.txt"

[Files]
; By Ian Taylor, from RuneScape. Made smaller; without tags, because Windows does not play them with a picture.
Source: "music\*.mp3"; Flags: dontcopy nocompression
Source: "{#Payload}\*"; DestDir: "{app}\engine"; Flags: recursesubdirs createallsubdirs ignoreversion
Source: "{#Engine}"; DestDir: "{app}\engine"; DestName: "launcher-patcher.jar"; Flags: ignoreversion

[Code]
type
  TPlugin = record
    { Now: the version that is replaced, or nothing. }
    Kind, Id, Version, Name, Description, Now: string;
    Installed: Boolean;
    Row: Integer;
  end;
  TSong = record
    Name, Joke, FileName: string;
  end;
  TQuestion = record
    Plugin: Integer;
    Key, Kind, Answer, Options, Text: string;
    Required: Boolean;
    Field: TControl;
  end;

var
  Plugins: array of TPlugin;
  PluginsPage: TWizardPage;
  List: TNewCheckListBox;
  Note: TNewStaticText;
  Loaded: Boolean;
  Songs: array of TSong;
  Song: Integer;
  Credits: TNewStaticText;
  MuteButton: TNewButton;
  MusicTimer: LongWord;
  QuestionsPage: TWizardPage;
  { The plugins with questions, and which of them the page shows. }
  Asking: array of Integer;
  Asked: Integer;
  { All their questions, one plugin after the other. }
  Questions: array of TQuestion;
  Controls: array of TControl;
  ListProblem, Problems: string;
  { See TempEngine. }
  EngineCopy: string;

{ --- the music --------------------------------------------------------------------------------- }
function mciSendString(Command, Answer: string; Size: Integer; Window: HWND): Integer;
  external 'mciSendStringW@winmm.dll stdcall setuponly';
function SetTimer(Window: HWND; Id, Millis: LongWord; Callback: LongWord): LongWord;
  external 'SetTimer@user32.dll stdcall setuponly';
function KillTimer(Window: HWND; Id: LongWord): Boolean;
  external 'KillTimer@user32.dll stdcall setuponly';

{ Returns what Windows answers, or '' when it does not work. }
function Music(Command: string): string;
var
  answer: string;
begin
  answer := StringOfChar(#0, 100);
  Result := '';
  if mciSendString(Command, answer, 100, 0) = 0 then
  begin
    Result := answer;
    if Pos(#0, Result) > 0 then
      Result := Copy(Result, 1, Pos(#0, Result) - 1);
  end;
end;

procedure AddSong(Name, Joke, FileName: string);
var
  n: Integer;
begin
  n := GetArrayLength(Songs);
  SetArrayLength(Songs, n + 1);
  Songs[n].Name := Name;
  Songs[n].Joke := Joke;
  Songs[n].FileName := FileName;
end;

{ Returns whether it plays. }
function PlaySong(): Boolean;
begin
  Music('close music');
  ExtractTemporaryFile(Songs[Song].FileName);
  Music('open "' + ExpandConstant('{tmp}\') + Songs[Song].FileName + '" type mpegvideo alias music');
  Music('play music');
  Result := Music('status music mode') = 'playing';
  if not Result then
    Log('no music: ' + Songs[Song].FileName);
end;

procedure ShowSong();
begin
  Credits.Caption := '"' + Songs[Song].Name + '" - Ian Taylor' + #13#10 + Songs[Song].Joke;
end;

procedure NextSong();
begin
  Song := (Song + 1) mod GetArrayLength(Songs);
  if PlaySong() then
    ShowSong()
  else
    KillTimer(0, MusicTimer);
end;

procedure MusicTick(Window: HWND; Message, Id, Time: LongWord);
begin
  if Music('status music mode') = 'stopped' then
    NextSong();
end;

procedure NextClick(Sender: TObject);
begin
  MuteButton.Caption := 'Mute';
  NextSong();
end;

procedure MuteClick(Sender: TObject);
begin
  if Music('status music mode') = 'paused' then
  begin
    Music('resume music');
    TNewButton(Sender).Caption := 'Mute';
  end
  else
  begin
    Music('pause music');
    TNewButton(Sender).Caption := 'Unmute';
  end;
end;

{ Without a sound card there is no music, and no button. }
procedure StartMusic();
var
  next: TNewButton;
begin
  if WizardSilent() then
    exit;
  AddSong('Upcoming', 'Still upcoming at Jagex. Here, it is done.', 'upcoming.mp3');
  AddSong('Long Way Home', 'How it felt to log out and in again for every account.', 'long-way-home.mp3');
  AddSong('Forgotten', 'What happened to account switching.', 'forgotten.mp3');
  AddSong('Tomorrow', 'When Jagex will add it.', 'tomorrow.mp3');
  AddSong('The Lost Melody', 'The missing feature, found again.', 'the-lost-melody.mp3');
  { The installer is often done before the first song is. So every run starts with another one. }
  Song := StrToInt(GetDateTimeString('ss', #0, #0)) mod GetArrayLength(Songs);
  if not PlaySong() then
    exit;
  MuteButton := TNewButton.Create(WizardForm);
  MuteButton.Parent := WizardForm;
  MuteButton.Caption := 'Mute';
  MuteButton.SetBounds(ScaleX(10), WizardForm.NextButton.Top, ScaleX(56), WizardForm.NextButton.Height);
  MuteButton.Anchors := [akLeft, akBottom];
  MuteButton.OnClick := @MuteClick;
  next := TNewButton.Create(WizardForm);
  next.Parent := WizardForm;
  next.Caption := 'Next song';
  next.SetBounds(MuteButton.Left + MuteButton.Width + ScaleX(4), MuteButton.Top, ScaleX(68), MuteButton.Height);
  next.Anchors := [akLeft, akBottom];
  next.OnClick := @NextClick;
  Credits := TNewStaticText.Create(WizardForm);
  Credits.Parent := WizardForm;
  ShowSong();
  Credits.Left := next.Left + next.Width + ScaleX(8);
  Credits.Top := next.Top + (next.Height - Credits.Height) div 2;
  Credits.Anchors := [akLeft, akBottom];
  MusicTimer := SetTimer(0, 0, 1000, CreateCallback(@MusicTick));
end;

procedure DeinitializeSetup();
begin
  if MusicTimer <> 0 then
    KillTimer(0, MusicTimer);
  Music('close music');
  if EngineCopy <> '' then
    DelTree(EngineCopy, True, True, True);
end;

{ --- the launcher and the engine --------------------------------------------------------------- }
{ The uninstaller of a test must not touch the real launcher, however it is started. }
function TestLauncher(): string;
var
  saved: AnsiString;
begin
  Result := ExpandConstant('{param:LAUNCHER|}');
  if (Result = '') and IsUninstaller() then
    if LoadStringFromFile(ExpandConstant('{app}\test-launcher.txt'), saved) then
      Result := UTF8Decode(saved);
end;

function LauncherExe(): string;
var
  candidates: array[0..2] of string;
  i: Integer;
begin
  Result := TestLauncher();
  if Result <> '' then
    exit;
  candidates[0] := ExpandConstant('{commonpf32}\Jagex Launcher\JagexLauncher.exe');
  candidates[1] := ExpandConstant('{commonpf}\Jagex Launcher\JagexLauncher.exe');
  candidates[2] := ExpandConstant('{localappdata}\Jagex Launcher\JagexLauncher.exe');
  for i := 0 to High(candidates) do
    if FileExists(candidates[i]) then
    begin
      Result := candidates[i];
      exit;
    end;
end;

{ The constant for it does not work before the installation starts. }
function AppDir(): string;
begin
  if IsUninstaller() then
    Result := ExpandConstant('{app}')
  else
    Result := WizardDirValue();
end;

{ Java reads paths in the code page of Windows, which does not have every letter: a user name can have others. }
function IsReadable(Path: string): Boolean;
begin
  Result := String(AnsiString(Path)) = Path;
end;

{ For the paths that Java gets: the short name that Windows gives a folder always works. }
function ForJava(Path: string): string;
begin
  Result := Path;
  if IsReadable(Path) then
    exit;
  { Keep the last name when it is readable: a file that is replaced under its short name keeps that name. }
  if IsReadable(ExtractFileName(Path)) then
    Result := AddBackslash(ForJava(ExtractFileDir(Path))) + ExtractFileName(Path)
  else if FileExists(Path) or DirExists(Path) then
    Result := GetShortName(Path);
end;

{ Java itself does not run from such a folder, also not with its short name. }
function DefaultDir(Param: string): string;
begin
  Result := ExpandConstant('{localappdata}\{#Name}');
  if not IsReadable(Result) then
    Result := ExpandConstant('{commonappdata}\{#Name}');
end;

{ The engine before it is installed. }
function TempEngine(): string;
var
  rc: Integer;
begin
  Result := ExpandConstant('{tmp}\{{app}\engine');
  if IsReadable(Result) then
    exit;
  if EngineCopy = '' then
  begin
    EngineCopy := ExpandConstant('{commonappdata}\{#Name} ') + ExtractFileName(ExpandConstant('{tmp}'));
    Exec(ExpandConstant('{sys}\robocopy.exe'), '"' + Result + '" "' + EngineCopy + '" /e /r:1 /w:1', '', SW_HIDE, ewWaitUntilTerminated, rc);
  end;
  Result := EngineCopy;
end;

procedure CloseLauncher();
var
  rc: Integer;
begin
  if TestLauncher() = '' then
    Exec(ExpandConstant('{sys}\taskkill.exe'), '/im JagexLauncher.exe /f', '', SW_HIDE, ewWaitUntilTerminated, rc);
end;

{ Runs the engine in Dir. Returns what went wrong, or ''. Lines gets what it wrote. }
function RunEngine(Dir, Command: string; var Lines: TArrayOfString): string;
var
  rc: Integer;
  options, answer: string;
begin
  options := '';
  if TestLauncher() <> '' then
    options := '"-Dbetterjagexlauncher.exe=' + ForJava(TestLauncher()) + '" "-Dbetterjagexlauncher.installDir='
      + ForJava(ExtractFileDir(TestLauncher())) + '" ';
  answer := ExpandConstant('{tmp}\answer.txt');
  DeleteFile(answer);
  SetArrayLength(Lines, 0);
  { clientDir is where the engine finds this Java again, for the launcher's updates. }
  if not Exec(ForJava(AddBackslash(Dir) + 'jre\bin\java.exe'), options + '"-Dbetterjagexlauncher.clientDir=' + ForJava(AppDir() + '\engine')
      + '" -cp launcher-patcher.jar better.jagexlauncher.launcher.LauncherPatcher component ' + Command + ' "' + ForJava(answer) + '"',
      ForJava(Dir), SW_HIDE, ewWaitUntilTerminated, rc) then
    Result := SysErrorMessage(rc)
  else if LoadStringsFromFile(answer, Lines) and (GetArrayLength(Lines) > 0) then
    Result := Lines[0]
  else
    Result := 'Something else is changing the launcher, or the engine stopped (code ' + IntToStr(rc) + ').';
  Log('engine: ' + Command + ': ' + Result);
end;

{ --- the checklist ----------------------------------------------------------------------------- }
function Part(var Line: string): string;
var
  i: Integer;
begin
  i := Pos(#9, Line);
  if i = 0 then
    i := Length(Line) + 1;
  Result := Copy(Line, 1, i - 1);
  Delete(Line, 1, i);
end;

function Wanted(Plugin: TPlugin): Boolean;
var
  given: string;
begin
  given := ExpandConstant('{param:PLUGINS|?}');
  if given = '?' then
    Result := Plugin.Installed
  else
    Result := Pos(',' + Lowercase(Plugin.Id) + ',', ',' + Lowercase(given) + ',') > 0;
end;

{ Shows the plugins that are installed, or the others, under a heading. }
procedure ShowPart(Installed: Boolean; Heading: string);
var
  i: Integer;
  caption, version: string;
begin
  for i := 0 to GetArrayLength(Plugins) - 1 do
  begin
    if Plugins[i].Installed <> Installed then
      continue;
    if Heading <> '' then
    begin
      if List.Items.Count > 0 then
        List.AddGroup(' ', '', 0, nil);
      List.ItemFontStyle[List.AddGroup(Heading, '', 0, nil)] := [fsBold];
      Heading := '';
    end;
    caption := Plugins[i].Name;
    if Plugins[i].Kind = 'file' then
    begin
      if caption <> ExtractFileName(Plugins[i].Id) then
        caption := caption + ' (' + ExtractFileName(Plugins[i].Id) + ', not checked by us)'
      else
        caption := caption + ' (not checked by us)';
    end
    else if (Plugins[i].Kind = 'missing') and not Installed then
      caption := caption + ' (not available now)';
    version := Plugins[i].Version;
    if Plugins[i].Now <> '' then
      version := Plugins[i].Now + ' ' + #$2192 + ' ' + version;
    Plugins[i].Row := List.AddCheckBox(caption, version, 0, Wanted(Plugins[i]), (Plugins[i].Kind <> 'missing') or Installed,
      False, True, nil);
    if Plugins[i].Description <> '' then
      List.AddGroup('      ' + Plugins[i].Description, '', 0, nil);
  end;
end;

procedure LoadPlugins();
var
  lines: TArrayOfString;
  i, n: Integer;
  line: string;
begin
  if Loaded then
    exit;
  { The engine is needed before anything is installed. }
  ExtractTemporaryFiles('{app}\engine\*');
  ListProblem := RunEngine(TempEngine(), 'choices "' + ForJava(ExpandConstant('{src}\plugins')) + '"', lines);
  List.Items.Clear;
  SetArrayLength(Plugins, 0);
  for i := 1 to GetArrayLength(lines) - 1 do
  begin
    line := lines[i];
    if line = '' then
      continue;
    n := GetArrayLength(Plugins);
    SetArrayLength(Plugins, n + 1);
    Plugins[n].Kind := Part(line);
    Plugins[n].Installed := Part(line) = '1';
    Plugins[n].Id := Part(line);
    Plugins[n].Version := Part(line);
    Plugins[n].Name := Part(line);
    Plugins[n].Description := Part(line);
    Plugins[n].Now := Part(line);
  end;
  ShowPart(True, 'Installed (untick to remove)');
  ShowPart(False, 'Available (tick to add)');
  if GetArrayLength(Plugins) = 0 then
    Note.Caption := 'There are no plugins to choose from. ' + ListProblem
  else
    Note.Caption := ListProblem;
  Loaded := True;
end;

function IsTicked(Plugin: Integer): Boolean;
begin
  Result := List.Checked[Plugins[Plugin].Row];
end;

{ --- the questions of a plugin ----------------------------------------------------------------- }
function AnswersFile(Plugin: Integer): string;
begin
  Result := ExpandConstant('{tmp}\answers-') + IntToStr(Plugin) + '.txt';
end;

{ Gets the questions of the plugins that were ticked. Returns what went wrong, or ''. }
function LoadQuestions(): string;
var
  lines: TArrayOfString;
  i, j, n, first: Integer;
  line: string;
  ask: Boolean;
begin
  Result := '';
  SetArrayLength(Asking, 0);
  SetArrayLength(Questions, 0);
  Asked := 0;
  for i := 0 to GetArrayLength(Plugins) - 1 do
  begin
    DeleteFile(AnswersFile(i));
    if not IsTicked(i) or (Plugins[i].Kind = 'missing') then
      continue;
    Result := RunEngine(TempEngine(), 'questions "' + Plugins[i].Id + '"', lines);
    if Result <> '' then
    begin
      Result := Plugins[i].Name + ': ' + Result;
      exit;
    end;
    first := GetArrayLength(Questions);
    ask := False;
    for j := 1 to GetArrayLength(lines) - 1 do
    begin
      line := lines[j];
      if line = '' then
        continue;
      n := GetArrayLength(Questions);
      SetArrayLength(Questions, n + 1);
      Questions[n].Plugin := i;
      Questions[n].Key := Part(line);
      Questions[n].Kind := Part(line);
      Questions[n].Required := Part(line) = '1';
      Questions[n].Answer := Part(line);
      Questions[n].Options := Part(line);
      Questions[n].Text := Part(line);
      { One that is there already has its answers, unless its new version asks something new. }
      if not Plugins[i].Installed or (Questions[n].Required and (Questions[n].Answer = '')) then
        ask := True;
    end;
    if ask then
    begin
      SetArrayLength(Asking, GetArrayLength(Asking) + 1);
      Asking[GetArrayLength(Asking) - 1] := i;
    end
    else
      SetArrayLength(Questions, first);
  end;
end;

procedure Browse(Sender: TObject);
var
  q: Integer;
  answer, filter: string;
begin
  q := TNewButton(Sender).Tag;
  answer := TNewEdit(Questions[q].Field).Text;
  if Questions[q].Kind = 'FOLDER' then
  begin
    if BrowseForFolder(Questions[q].Text, answer, False) then
      TNewEdit(Questions[q].Field).Text := answer;
    exit;
  end;
  filter := Questions[q].Options;
  StringChangeEx(filter, '|', ';*.', True);
  if filter <> '' then
    filter := '*.' + filter + '|*.' + filter + '|';
  if GetOpenFileName('', answer, ExtractFileDir(answer), filter + 'All files|*.*', '') then
    TNewEdit(Questions[q].Field).Text := answer;
end;

{ Keeps a control, to remove it when the page is for another plugin. }
procedure Place(Control: TControl; Left, Top, Width: Integer);
begin
  Control.SetBounds(Left, Top, Width, Control.Height);
  SetArrayLength(Controls, GetArrayLength(Controls) + 1);
  Controls[GetArrayLength(Controls) - 1] := Control;
end;

procedure ShowQuestions();
var
  i, top, width: Integer;
  caption: TNewStaticText;
  edit: TNewEdit;
  button: TNewButton;
  box: TNewCheckBox;
  combo: TNewComboBox;
  options: string;
begin
  for i := 0 to GetArrayLength(Controls) - 1 do
    Controls[i].Free;
  SetArrayLength(Controls, 0);
  QuestionsPage.Caption := Plugins[Asking[Asked]].Name;
  top := 0;
  width := QuestionsPage.SurfaceWidth;
  for i := 0 to GetArrayLength(Questions) - 1 do
  begin
    if Questions[i].Plugin <> Asking[Asked] then
      continue;
    if Questions[i].Kind = 'YES_NO' then
    begin
      box := TNewCheckBox.Create(QuestionsPage);
      box.Parent := QuestionsPage.Surface;
      box.Caption := Questions[i].Text;
      box.Checked := Questions[i].Answer = 'yes';
      Place(box, 0, top, width);
      Questions[i].Field := box;
      top := top + box.Height + ScaleY(14);
      continue;
    end;
    caption := TNewStaticText.Create(QuestionsPage);
    caption.Parent := QuestionsPage.Surface;
    caption.AutoSize := False;
    caption.WordWrap := True;
    caption.Caption := Questions[i].Text;
    if not Questions[i].Required then
      caption.Caption := caption.Caption + ' (optional)';
    Place(caption, 0, top, width);
    caption.AdjustHeight();
    top := top + caption.Height + ScaleY(4);
    if Questions[i].Kind = 'CHOICE' then
    begin
      combo := TNewComboBox.Create(QuestionsPage);
      combo.Parent := QuestionsPage.Surface;
      combo.Style := csDropDownList;
      options := Questions[i].Options;
      StringChangeEx(options, '|', #9, True);
      while options <> '' do
        combo.Items.Add(Part(options));
      combo.ItemIndex := combo.Items.IndexOf(Questions[i].Answer);
      Place(combo, 0, top, width);
      Questions[i].Field := combo;
      top := top + combo.Height + ScaleY(14);
      continue;
    end;
    edit := TNewEdit.Create(QuestionsPage);
    edit.Parent := QuestionsPage.Surface;
    edit.Text := Questions[i].Answer;
    Place(edit, 0, top, width);
    Questions[i].Field := edit;
    if Questions[i].Kind <> 'TEXT' then
    begin
      button := TNewButton.Create(QuestionsPage);
      button.Parent := QuestionsPage.Surface;
      button.Caption := 'Browse...';
      button.Tag := i;
      button.OnClick := @Browse;
      button.Height := edit.Height + ScaleY(2);
      Place(button, width - ScaleX(80), top - ScaleY(1), ScaleX(80));
      edit.Width := width - ScaleX(88);
    end;
    top := top + edit.Height + ScaleY(14);
  end;
end;

{ Saves what was filled in. }
procedure KeepAnswers();
var
  i, n: Integer;
  lines: TArrayOfString;
begin
  for i := 0 to GetArrayLength(Questions) - 1 do
  begin
    if Questions[i].Plugin <> Asking[Asked] then
      continue;
    if Questions[i].Kind = 'YES_NO' then
    begin
      Questions[i].Answer := 'no';
      if TNewCheckBox(Questions[i].Field).Checked then
        Questions[i].Answer := 'yes';
    end
    else if Questions[i].Kind = 'CHOICE' then
      Questions[i].Answer := TNewComboBox(Questions[i].Field).Text
    else
      Questions[i].Answer := Trim(TNewEdit(Questions[i].Field).Text);
    n := GetArrayLength(lines);
    SetArrayLength(lines, n + 1);
    lines[n] := Questions[i].Key + #9 + Questions[i].Answer;
  end;
  SaveStringsToUTF8File(AnswersFile(Asking[Asked]), lines, False);
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := (PageID = QuestionsPage.ID) and (GetArrayLength(Asking) = 0);
end;

function BackButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if CurPageID <> QuestionsPage.ID then
    exit;
  KeepAnswers();
  if Asked > 0 then
  begin
    Asked := Asked - 1;
    ShowQuestions();
    Result := False;
  end;
end;

{ The plugin checks the answers. Returns whether the wizard can go to its next page. }
function AcceptAnswers(): Boolean;
var
  lines: TArrayOfString;
  problem: string;
begin
  Result := False;
  KeepAnswers();
  problem := RunEngine(TempEngine(), 'check "' + Plugins[Asking[Asked]].Id + '" "'
    + ForJava(AnswersFile(Asking[Asked])) + '"', lines);
  if problem <> '' then
    MsgBox(problem, mbError, MB_OK)
  else if Asked < GetArrayLength(Asking) - 1 then
  begin
    Asked := Asked + 1;
    ShowQuestions();
  end
  else
    Result := True;
end;

function InitializeSetup(): Boolean;
begin
  Result := FileExists(LauncherExe());
  if not Result then
    SuppressibleMsgBox('The Jagex Launcher was not found on this computer. Install it first, then run this again.',
      mbError, MB_OK, IDOK);
end;

procedure InitializeWizard();
begin
  PluginsPage := CreateCustomPage(wpWelcome, 'Plugins', 'Which plugins do you want in the Jagex Launcher?');
  Note := TNewStaticText.Create(PluginsPage);
  Note.Parent := PluginsPage.Surface;
  Note.AutoSize := False;
  Note.WordWrap := True;
  Note.Width := PluginsPage.SurfaceWidth;
  Note.Height := ScaleY(32);
  Note.Top := PluginsPage.SurfaceHeight - Note.Height;
  Note.Anchors := [akLeft, akRight, akBottom];
  List := TNewCheckListBox.Create(PluginsPage);
  List.Parent := PluginsPage.Surface;
  List.Width := PluginsPage.SurfaceWidth;
  List.Height := Note.Top - ScaleY(8);
  List.Anchors := [akLeft, akTop, akRight, akBottom];
  List.Flat := True;
  QuestionsPage := CreateCustomPage(PluginsPage.ID, 'Questions', 'This plugin needs to know a few things.');
  StartMusic();
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  progress: TOutputMarqueeProgressWizardPage;
  problem: string;
begin
  Result := True;
  { A silent run goes through the pages too. It has its answers in a file. }
  if WizardSilent() and ((CurPageID = PluginsPage.ID) or (CurPageID = QuestionsPage.ID)) then
    exit;
  if CurPageID = QuestionsPage.ID then
  begin
    Result := AcceptAnswers();
    exit;
  end;
  if CurPageID = PluginsPage.ID then
  begin
    progress := CreateOutputMarqueeProgressPage('Plugins', 'Looking at the plugins that you chose...');
    progress.Show;
    try
      progress.Animate;
      problem := LoadQuestions();
    finally
      progress.Hide;
    end;
    if problem <> '' then
      MsgBox(problem, mbError, MB_OK)
    else if GetArrayLength(Asking) > 0 then
      ShowQuestions();
    Result := problem = '';
    exit;
  end;
  if (CurPageID <> wpWelcome) or Loaded then
    exit;
  progress := CreateOutputMarqueeProgressPage('Plugins', 'Looking for plugins...');
  progress.Show;
  try
    progress.Animate;
    LoadPlugins();
  finally
    progress.Hide;
  end;
end;

function UpdateReadyMemo(Space, NewLine, MemoUserInfoInfo, MemoDirInfo, MemoTypeInfo, MemoComponentsInfo, MemoGroupInfo,
  MemoTasksInfo: string): string;
var
  i: Integer;
  what: string;
begin
  Result := '';
  for i := 0 to GetArrayLength(Plugins) - 1 do
  begin
    what := '';
    if not IsTicked(i) and Plugins[i].Installed then
      what := 'Remove '
    else if IsTicked(i) and not Plugins[i].Installed then
      what := 'Install '
    else if IsTicked(i) then
      what := 'Keep ';
    if what <> '' then
      Result := Result + what + Plugins[i].Name + NewLine;
  end;
  if Result = '' then
    Result := 'No plugins';
end;

{ --- doing it ---------------------------------------------------------------------------------- }
function PrepareToInstall(var NeedsRestart: Boolean): string;
var
  java: string;
  i: Integer;
  stream: TFileStream;
begin
  Result := '';
  if not IsReadable(AppDir()) then
  begin
    Result := 'Java cannot run from ' + AppDir() + ', because of the letters in that name. Choose another folder with /DIR=<folder>.';
    exit;
  end;
  LoadPlugins(); { a silent run skips the pages }
  CloseLauncher();
  { The launcher may have started our Java to look for updates. Windows refuses to replace a running program. }
  java := ExpandConstant('{app}\engine\jre\bin\javaw.exe');
  for i := 1 to 40 do
  begin
    if not FileExists(java) then
      exit;
    try
      stream := TFileStream.Create(java, fmOpenReadWrite or fmShareDenyNone);
      stream.Free;
      exit;
    except
      Sleep(500);
    end;
  end;
  Result := 'A client is open, or the launcher is still looking for updates. Close the client, or try again in a minute.';
end;

procedure Report(Plugin: Integer; Problem: string);
begin
  if Problem <> '' then
  begin
    Problems := Problems + #13#10 + Plugins[Plugin].Name + ': ' + Problem;
  end;
end;

{ For scripts: a plugin in /PLUGINS that cannot be installed must not look like a success. }
procedure ReportUnknown();
var
  i, comma: Integer;
  given, name: string;
  found: Boolean;
begin
  given := ExpandConstant('{param:PLUGINS|}');
  while given <> '' do
  begin
    comma := Pos(',', given + ',');
    name := Trim(Copy(given, 1, comma - 1));
    Delete(given, 1, comma);
    found := name = '';
    for i := 0 to GetArrayLength(Plugins) - 1 do
      found := found or (CompareText(Plugins[i].Id, name) = 0);
    if not found then
      Problems := Problems + #13#10 + name + ': there is no plugin with this name.';
  end;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  i: Integer;
  lines: TArrayOfString;
  answers, problem: string;
begin
  if CurStep <> ssPostInstall then
    exit;
  if TestLauncher() <> '' then
    SaveStringToFile(ExpandConstant('{app}\test-launcher.txt'), UTF8Encode(TestLauncher()), False);
  { First what goes away: a plugin that does not fit the launcher any more could stop the others. }
  for i := 0 to GetArrayLength(Plugins) - 1 do
    if Plugins[i].Installed and not IsTicked(i) then
    begin
      WizardForm.StatusLabel.Caption := 'Removing ' + Plugins[i].Name + '...';
      Report(i, RunEngine(ExpandConstant('{app}\engine'), 'uninstall "' + Plugins[i].Id + '"', lines));
    end;
  ReportUnknown();
  for i := 0 to GetArrayLength(Plugins) - 1 do
    if IsTicked(i) and (Plugins[i].Kind = 'missing') and not Plugins[i].Installed then
      Report(i, 'It is not available now.')
    else if IsTicked(i) and (Plugins[i].Kind <> 'missing') then
    begin
      WizardForm.StatusLabel.Caption := 'Installing ' + Plugins[i].Name + '...';
      answers := AnswersFile(i);
      if not FileExists(answers) then
        answers := ExpandConstant('{param:ANSWERS|}');
      if (answers <> '') and (FileExists(AnswersFile(i)) or not Plugins[i].Installed) then
        answers := ' "' + ForJava(ExpandFileName(answers)) + '"'
      else
        answers := '';
      Report(i, RunEngine(ExpandConstant('{app}\engine'), 'install "' + Plugins[i].Id + '"' + answers, lines));
    end;
  { A plugin that stays as it is must also get the engine of this installer. }
  WizardForm.StatusLabel.Caption := 'Finishing the Jagex Launcher...';
  problem := RunEngine(ExpandConstant('{app}\engine'), 'refresh', lines);
  if problem <> '' then
    Problems := Problems + #13#10 + problem;
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if CurPageID <> wpFinished then
    exit;
  if Problems = '' then
    WizardForm.FinishedLabel.Caption := 'The Jagex Launcher has the plugins that you chose. Start it to use them.'
      + #13#10#13#10 + 'Run this again to add or remove plugins.'
  else
    WizardForm.FinishedLabel.Caption := 'Not everything worked. The rest was done, and the Jagex Launcher still works.'
      + #13#10 + Problems;
end;

{ For scripts: 1 when a plugin failed. }
function GetCustomSetupExitCode(): Integer;
begin
  Result := 0;
  if Problems <> '' then
    Result := 1;
end;

{ --- uninstall --------------------------------------------------------------------------------- }
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  lines: TArrayOfString;
  problem: string;
begin
  if CurUninstallStep <> usUninstall then
    exit;
  CloseLauncher();
  problem := RunEngine(ExpandConstant('{app}\engine'), 'uninstallAll', lines);
  if problem <> '' then
    SuppressibleMsgBox('Not all plugins could be removed from the Jagex Launcher. Reinstall the Jagex Launcher to get rid of them.'
      + #13#10#13#10 + problem, mbInformation, MB_OK, IDOK);
end;
