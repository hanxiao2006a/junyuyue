; 君语悦 PC 版 Inno Setup 安装脚本（v1.0.8）
; 构建前先跑 electron-builder --win dir 生成 dist\win-unpacked，
; 再用 ISCC installer.iss 编译出 Setup.exe（GitHub Actions windows runner 执行）。
; 功能：选盘选目录、桌面快捷方式（可选）、开机自启（可选）、
;       升级保留用户数据（%APPDATA%\君语悦 不动）、卸载删自启项。

#ifndef MyAppVersion
  #define MyAppVersion "1.0.8"
#endif
#define MyAppName "君语悦"
#define MyAppPublisher "韩晓寒"
#define MyAppExeName "君语悦.exe"
#define MyAppId "{{8F3A2C41-6B7D-4E9A-A1C2-7D5E9B0F4A68}"

[Setup]
AppId={#MyAppId}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
AppPublisherURL=https://github.com/hanxiao2006a/junyuyue
DefaultDirName={autopf}\Junyuyue
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
LicenseFile=docs\使用教程-PC版.txt
OutputDir=dist\installer
OutputBaseFilename=Junyuyue-PC-Setup-v{#MyAppVersion}
SetupIconFile=assets\icon.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
; 升级时关掉正在运行的君语悦，避免文件占用导致覆盖失败
CloseApplications=yes
RestartApplications=no

[Languages]
; 用 Inno 自带英文语言文件保证 runner 上一定能编译（界面英文，App 本体中文）；
; 若本地有 ChineseSimplified.isl，可换成中文向导。
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式 (Create a desktop shortcut)"; GroupDescription: "附加任务："
Name: "autostart"; Description: "开机自启君语悦 (Start Junyuyue when Windows starts)"; GroupDescription: "附加任务："; Flags: unchecked

[Files]
Source: "dist\win-unpacked\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\卸载{#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
; 开机自启（当前用户）；卸载时自动删除这一项
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; \
  ValueType: string; ValueName: "Junyuyue"; \
  ValueData: """{app}\{#MyAppExeName}"""; Tasks: autostart; \
  Flags: uninsdeletevalue

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "立即运行{#MyAppName}"; \
  Flags: nowait postinstall skipifsilent

[UninstallRun]
; 卸载前先结束君语悦进程，避免文件占用；失败不挡卸载
Filename: "{sys}\taskkill.exe"; Parameters: "/IM ""{#MyAppExeName}"" /F"; \
  Flags: runhidden; RunOnceId: "KillJunyuyue"

[Code]
// 说明：用户数据（设置/历史收藏/语音模型/OCR语言数据）在 %APPDATA%\君语悦，
// 本脚本不写入也不删除该目录：升级保留、卸载保留，重装即恢复。
// 如需彻底清理，手动删除 %APPDATA%\君语悦 文件夹。
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usPostUninstall then
  begin
    // 兜底再删一次自启项（Registry 段 uninsdeletevalue 已删，这里防残留）
    RegDeleteValue(HKEY_CURRENT_USER,
      'Software\Microsoft\Windows\CurrentVersion\Run', 'Junyuyue');
  end;
end;
