Unicode true
!include "MUI2.nsh"
!include "x64.nsh"
!include "WinVer.nsh"
Name "VrayVPN 1.9.99 R7"
Caption "VrayVPN Windows x64"
OutFile "VrayVPN-1.9.99-R7-Setup-x64.exe"
InstallDir "$LOCALAPPDATA\Programs\VrayVPN"
RequestExecutionLevel user
SetCompressor /SOLID zlib
VIProductVersion "1.9.99.7"
VIAddVersionKey "ProductName" "VrayVPN"
VIAddVersionKey "FileDescription" "VrayVPN Windows Installer"
VIAddVersionKey "FileVersion" "1.9.99 R7"
VIAddVersionKey "LegalCopyright" "VrayVPN"
!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN "$INSTDIR\VrayVPN.exe"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "Farsi"

; Match Wails SingleInstanceLock in main_windows.go. Prevent partially
; overwriting/removing the engine while the GUI is in the tray.
!macro RequireClosed
  System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "wails-app-6c9eb277-f018-4d45-bb4d-f0d78636a21fsim") p.r0'
  ${If} $0 != 0
    System::Call 'kernel32::CloseHandle(p r0)'
    MessageBox MB_ICONSTOP "ابتدا از منوی کنار ساعت برنامهٔ VrayVPN را کامل ببندید."
    Abort
  ${EndIf}
!macroend

Function un.onInit
  !insertmacro RequireClosed
FunctionEnd

Function .onInit
  !insertmacro RequireClosed
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "این نسخه برای ویندوز ۶۴ بیتی است."
    Abort
  ${EndIf}
  ${IfNot} ${AtLeastWin10}
    MessageBox MB_ICONSTOP "ویندوز ۱۰ یا جدیدتر لازم است."
    Abort
  ${EndIf}
FunctionEnd
Section
  SetShellVarContext current
  SetOutPath "$INSTDIR"
  SetDateSave off
  File /r "package\*.*"
  ${If} ${FileExists} "$INSTDIR\Uninstall.exe"
  ${AndIf} ${FileExists} "$INSTDIR\engine\converter.jar"
    !include "previous-runtime.nsh"
  ${EndIf}
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\VrayVPN.lnk" "$INSTDIR\VrayVPN.exe"
  CreateShortCut "$DESKTOP\VrayVPN.lnk" "$INSTDIR\VrayVPN.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\VrayVPN" "DisplayName" "VrayVPN Windows"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\VrayVPN" "DisplayVersion" "1.9.99 R7"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\VrayVPN" "DisplayIcon" "$INSTDIR\VrayVPN.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\VrayVPN" "UninstallString" '"$INSTDIR\Uninstall.exe"'
SectionEnd
Section "Uninstall"
  SetShellVarContext current
  Delete "$SMPROGRAMS\VrayVPN.lnk"
  Delete "$DESKTOP\VrayVPN.lnk"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\VrayVPN"
  !include "uninstall-files.nsh"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
