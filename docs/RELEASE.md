# 새 APK 내기 (소유자용)

교사들은 앱 스토어가 아니라 GitHub Releases 의 **최신 릴리스**에서 APK를 받습니다.
주소는 항상 같습니다: `https://github.com/sehunYang/post-it/releases/latest/download/post-it.apk`
앱은 하루 두 번 GitHub API 로 최신 태그를 확인해, 새 버전이 있으면 **스스로 받아서 설치 화면을 띄웁니다**
(`Update.kt`). 처음 한 번은 "이 출처의 앱 설치 허용" 과 "업데이트" 를 눌러 줘야 하고, Android 12 이상에서는
그렇게 한 번 업데이트한 뒤부터 위젯 동기화 때 묻지 않고 조용히 올라갑니다.
1.3 이하에는 이 기능이 없어서(배너의 "내려받기" 로 브라우저가 열림) 1.4 로는 손으로 한 번 설치해야 합니다.

Windows 위젯도 같은 릴리스의 `latest.yml` 을 6시간마다 확인해 스스로 업데이트합니다(`desktop/src/updater.js`).

## 준비물 (한 번만)

- `android/keystore/post-it-release.jks` 와 `android/keystore.properties`
  둘 다 **커밋되지 않습니다**(.gitignore). 잃어버리면 기존 설치 위에 업데이트를 덮어쓸 수 없으니
  Google Drive 등에 백업해 두세요.
- 이 키의 SHA-1 이 Firebase 콘솔 → 프로젝트 설정 → Android 앱 `kr.ai.shy.postit` 에 등록돼 있어야
  배포된 APK에서 Google 로그인이 됩니다.
  ```
  0C:E5:20:29:62:E1:1E:D8:37:5D:3C:E6:E2:72:0C:9F:0C:09:9C:7D
  ```
- `gh` CLI 로그인 (`gh auth status`)

## 순서

1. `android/app/build.gradle.kts` 에서 `versionCode` 를 1 올리고 `versionName` 을 정합니다 (예: `"1.2"`).
2. 빌드:
   ```bash
   cd android
   ./gradlew assembleRelease
   ```
   결과: `android/app/build/outputs/apk/release/app-release.apk`
3. 릴리스 (태그는 `v` + versionName 이어야 앱의 버전 비교가 맞습니다):
   ```bash
   cp android/app/build/outputs/apk/release/app-release.apk post-it.apk
   gh release create v1.2 post-it.apk --title "v1.2" --notes "무엇이 바뀌었는지 한두 줄"
   rm post-it.apk
   ```
   파일 이름은 반드시 `post-it.apk` 여야 고정 주소가 유지됩니다.

## 확인

- `https://github.com/sehunYang/post-it/releases/latest/download/post-it.apk` 가 새 파일을 내려주는지
- 폰에 설치된 이전 버전 위에 그대로 덮어 설치되는지 (서명 키가 같아야 됩니다)
- 앱을 열었을 때 업데이트 배너가 사라졌는지

## 바탕화면 위젯 (Windows) 함께 내기

웹앱의 내려받기 버튼은 `releases/latest/download/post-it-desktop-setup.exe` 를 가리킵니다.
"최신 릴리스"는 하나뿐이므로 **APK 와 설치 파일을 같은 릴리스에 함께 올려야** 둘 다 끊기지 않습니다.

1. `desktop/package.json` 의 `version` 을 올립니다. **올리지 않으면 설치된 위젯이 새 버전으로 알아보지 못합니다.**
   (릴리스 태그와 달라도 됩니다. 위젯은 태그가 아니라 `latest.yml` 안의 버전을 봅니다.)
2. 빌드와 검증:
   ```bash
   cd desktop
   npm run test:e2e
   npm run dist            # → desktop/release/post-it-desktop-setup.exe 와 latest.yml
   npm run test:sandbox    # 깨끗한 Windows 에서 설치·자동 실행 확인
   ```
3. 릴리스에 함께 올립니다:
   ```bash
   gh release create v1.2 post-it.apk desktop/release/post-it-desktop-setup.exe desktop/release/latest.yml --title "v1.2" --notes "…"
   # 이미 만든 릴리스에 더하려면
   gh release upload v1.2 desktop/release/post-it-desktop-setup.exe desktop/release/latest.yml
   ```
   `latest.yml` 은 **그 설치 파일과 한 쌍**입니다(버전과 해시가 들어 있음). 설치 파일만 바꿔 올리면 위젯이 받은 파일을
   깨진 것으로 보고 버립니다. 위젯을 바꾸지 않은 릴리스에도 직전 릴리스의 설치 파일과 `latest.yml` 을 그대로 다시 올리세요.
   빠뜨려도 위젯은 멀쩡하고(확인만 실패), 다음 릴리스에 올리면 다시 업데이트됩니다.

자동 업데이트는 1.3.0 부터 들어 있습니다. 그보다 옛 버전을 쓰는 사람은 설치 파일을 한 번 직접 받아 덮어 설치해야 합니다.
받은 새 버전은 위젯에 글을 쓰거나 파일을 주고받는 중이 아닐 때 조용히 설치되고 위젯이 다시 뜹니다.
트레이 메뉴 맨 아래에서 버전과 진행 상황을 볼 수 있습니다.

설치 파일은 코드 서명이 없어서 처음 열 때 SmartScreen 경고가 뜹니다(추가 정보 → 실행).
