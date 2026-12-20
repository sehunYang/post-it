; 제거할 때, 앱이 스스로 등록한 "Windows 시작 시 자동 실행" 값도 함께 지웁니다.
; 새 버전을 덮어 설치할 때도 이전 버전의 제거 프로그램이 돌기 때문에, 그때(isUpdated)는 지우지 않습니다.
!macro customUnInstall
  ${ifNot} ${isUpdated}
    DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "Post-it"
    DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" "Post-it"
  ${endIf}
!macroend
