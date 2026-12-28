!include MUI2.nsh
!include nsDialogs.nsh
!ifndef BUILD_UNINSTALLER
Var espCheck
Var espChoice
Function DcbEspPage
  !insertmacro MUI_HEADER_TEXT "可选组件" "选择是否为 ESP32 开发板安装烧录工具"
  nsDialogs::Create 1018
  Pop $0
  ${NSD_CreateCheckbox} 0 6u 100% 16u "下载 ESP32 支持（esptool，约 65 MB）"
  Pop $espCheck
  ${If} $espChoice == 1
    ${NSD_Check} $espCheck
  ${EndIf}
  ${NSD_CreateLabel} 0 32u 100% 55u "安装时从 Espressif 官方发布页下载到安装目录。完成后在设置中选择设备。仅使用代码助手无需勾选。"
  Pop $0
  nsDialogs::Show
FunctionEnd
Function DcbEspLeave
  ${NSD_GetState} $espCheck $espChoice
FunctionEnd
!endif

!macro customPageAfterChangeDir
  Page custom DcbEspPage DcbEspLeave
!macroend
!macro customInstall
  ${If} $espChoice == 1
    InitPluginsDir
    File /oname=$PLUGINSDIR\dcb-esp.ps1 "${BUILD_RESOURCES_DIR}\esp.ps1"
    DetailPrint "Downloading ESP32 tools..."
    espRetry:
    nsExec::ExecToLog '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PLUGINSDIR\dcb-esp.ps1" -Destination "$INSTDIR\esp32"'
    Pop $0
    ${If} $0 != 0
      MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "ESP32 下载或校验失败。重试下载，或取消此组件并继续安装主程序。" /SD IDCANCEL IDRETRY espRetry
    ${EndIf}
  ${EndIf}
!macroend
