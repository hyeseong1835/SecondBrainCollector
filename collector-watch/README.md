# SecondBrain Watch Collector (`collector-watch`)

갤럭시 워치5(Wear OS)용 **초경량 HRV·스트레스 수집기**입니다.
워치 앱(`SecondBrainWatch`)과 분리되어 Compose/QuickJS/JDBC 없이 백그라운드에서 IBI(심박 간격)와 스트레스 지수만 수집·업로드합니다.

## 1. 삼성 Sensor SDK 연동 (선택)
- `app/libs/`에 `samsung-health-sensor-api-<version>.aar` 파일을 넣으면 자동으로 `src/shs/java`가 빌드되어 `HEART_RATE_CONTINUOUS`의 실제 `IBI_LIST`로 RMSSD·SDNN·스트레스(0~100)를 계산합니다.
- `.aar`가 없으면 `src/noshs/java`(Wear OS 표준 `TYPE_HEART_RATE` 기반 폴백)로 즉시 빌드·실행됩니다.

## 2. 빌드 & 워치 설치 (Wi-Fi ADB)
```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat testDebugUnitTest assembleDebug
adb connect <워치_IP>:<포트>
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## 3. 프로비저닝 (워치에서 키 입력 없이 1줄 설정)
```powershell
adb shell am broadcast `
  -a dev.hyeseong.secondbrain.collector.watch.PROVISION `
  -n dev.hyeseong.secondbrain.collector.watch/dev.hyeseong.lifelog.collector.watch.ProvisionReceiver `
  --es url https://sb.hsdev.kr `
  --es key "<COLLECTOR_API_KEY>" `
  --es device watch5
```

## 4. 업로드 스키마
- `POST /api/collector/rows?table=health__point@1`:
  - `stress` (`score`, 0~100 — 기존 `widget-stress`와 바로 호환)
  - `hrv_rmssd` (`ms`)
  - `heart_rate` (`bpm`)
- `POST /api/nodes/heartbeat`: 워치 배터리/충전 상태 및 수집기 상태 보고
