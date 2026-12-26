마음 일기장 - Google Play 신규 프로젝트

이 프로젝트는 이번에 제공된 마음일기장_PWA(1).zip만을 기준으로 새로 만들었습니다.
이전 Android 프로젝트/AAB 설정은 사용하지 않았습니다.

앱 ID: com.maeum.minddiary
앱 이름: 마음 일기장
versionCode: 1
versionName: 1.0.0
compileSdk: 36
targetSdk: 36
minSdk: 26
Java: 17
Android Gradle Plugin: 8.9.1

주요 기능
- 일기 작성/수정/삭제
- 앱 전용 폴더에 저장 (글은 files/diary/entries.json, 사진은 files/diary/photos에 한 장씩)
- 사진 여러 장 선택
- JSON 백업 내보내기(안드로이드 문서 저장창 사용)
- JSON 백업 가져오기
- 자동 백업 (한 번 고른 파일에 일기가 바뀔 때마다 저장)
- 인터넷 권한을 요청하지 않는 로컬 앱

Android Studio에서 이 폴더를 Open한 뒤 Gradle Sync를 진행하세요.
Android SDK 36과 JDK 17이 설치되어 있어야 합니다.
처음 열 때 Gradle Wrapper가 없다는 안내가 나오면 Android Studio가 제안하는 Gradle 설정/Wrapper 생성을 진행하면 됩니다.

Google Play 제출 전 실제 휴대폰에서 반드시 확인할 항목
1. 일기 저장 후 앱 종료/재실행 시 내용 유지
2. 사진 1장 및 여러 장 첨부
3. 기존 일기 수정/삭제
4. JSON 백업 저장
5. JSON 백업 복원
6. 화면 회전이 세로로 유지되는지 확인

AAB 생성: Android Studio > Build > Generate Signed App Bundle or APK > Android App Bundle
