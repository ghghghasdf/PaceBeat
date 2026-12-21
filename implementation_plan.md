# PaceBeat — 안드로이드 러닝 BPM 음악 & 메트로놈 앱 구현 계획

좋아하는 유튜브/유튜브 뮤직 플레이리스트나 로컬 음원을 목표 러닝 케이던스(기본 **180 BPM**)에 맞춰 자동 배속하고, **노래 박자(Beat Grid)와 0ms 오차로 맞물리는 메트로놈**을 함께 재생하는 개인용 안드로이드 전용 앱입니다.

> [!NOTE]
> 로컬 Mac 환경 점검 결과 **OpenJDK 21**과 **Android SDK (`platforms/android-36`, `build-tools/36.0.0`, `adb`)**가 이미 설치되어 있어, 프로젝트 생성 후 바로 **APK 빌드**까지 진행할 수 있습니다.
> 프로젝트 위치: `/Users/kim_minsoo/Documents/Coding/PaceBeat`

---

## 1. 핵심 동작 원리 (BPM 매칭 & 메트로놈)

### 1.1. 원터치 `180 ↔ 90` 매칭 수학 모델
분석된 곡의 BPM($B_{\text{det}}$)을 2배/절반 정규화하여 항상 $(T/2,\; T]$ 범위(목표 $T=180$일 때 `90 < B ≤ 180`)로 통일합니다. 이 정규화 덕분에 분석기가 2배/절반 템포로 오인하는 문제(Octave error)가 자동으로 상쇄되며, 모든 곡은 딱 2가지 매칭 상태를 가집니다.

- **180 매칭 (빠르게 / ≥1배속, 기본)**: `speed = T / B_norm` (`1.0x ~ 2.0x`) — 곡 1박자당 메트로놈 1틱 (180 BPM)
- **90 매칭 (절반 / ≤1배속)**: `speed = (T / 2) / B_norm` (`0.5x ~ 1.0x`) — 곡 1박자당 메트로놈 2틱 (`틱-톡`, 메트로놈은 계속 **180 BPM 유지**)

> 예시: **95 BPM** 곡
> - 기본(`180 매칭`): `1.89x` 배속 + 180 BPM 메트로놈
> - 뛰다가 너무 빠를 때 **`[180 ↔ 90]`** 원터치 → 즉시 **`0.95x` 배속(90 BPM)** + **180 BPM 메트로놈**으로 전환되고 해당 곡 설정에 자동 저장!

### 1.2. 전역 기본 배속 모드 (2가지 옵션 모두 제공)
- **1배속 이상 우선 (기본)**: 모든 곡을 `180 매칭`(≥1.0x)으로 시작
- **자연 배속 자동 선택**: `180 매칭`과 `90 매칭` 중 원속(`1.0x`)에 비율이 더 가까운 쪽을 자동 선택 (약 127 BPM 미만은 90 매칭, 이상은 180 매칭)

### 1.3. 피치(음정) 유지 토글
- ExoPlayer `PlaybackParameters(speed, pitch)` 활용
  - **피치 유지 ON (기본)**: `pitch = 1.0f` (속도만 변경, 음정 유지)
  - **피치 유지 OFF**: `pitch = speed` (속도와 음정이 함께 올라가는 나이트코어 감각)

### 1.4. 곡 내 BPM 변화(변박/라이브 흔들림) 대응
- 분석 시 평균 BPM 1개만 저장하지 않고 **전체 박자 타임스탬프(`beats[]`)**와 **구간별 템포 맵(`tempoSegments[]`)**을 추출합니다.
- **일정한 곡** (현대 팝/K-pop 등 박자 편차 < 2.5%): 깔끔한 단일 고정 그리드로 재생 (음속 출렁임 방지)
- **변박/템포 흔들림 곡**: 구간 전환 시 배속을 부드럽게 자동 조정하여 러너 귀에는 계속 목표 BPM(180)이 유지되도록 처리 + 곡 목록에 `[변박]` 뱃지 표시

### 1.5. 블루투스에서도 안 밀리는 샘플 단위 메트로놈
- 메트로놈을 별도 타이머로 울리지 않고, ExoPlayer(Media3)의 커스텀 `AudioProcessorChain`에서 **`SonicAudioProcessor`(배속/피치 처리) 직후의 PCM 오디오 버퍼에 메트로놈 클릭 파형을 직접 합성**합니다.
- 결과:
  - 배속을 아무리 바꿔도 메트로놈 소리가 뭉개지거나 피치가 변하지 않음
  - 블루투스 이어폰 지연(Latency)이 노래와 메트로놈에 똑같이 적용되어 **상대 싱크 오차 0ms**
  - 화면을 끈 백그라운드 러닝 상태에서도 완벽 유지

---

## 2. 기술 스택 & 아키텍처

| 영역 | 선택 기술 | 선정 이유 |
| :--- | :--- | :--- |
| **언어 / UI** | Kotlin + Jetpack Compose (Material 3 Dark) | 러닝 중 한 손 조작에 최적화된 큰 버튼 UI 빠른 구현 |
| **오디오 / 백그라운드** | AndroidX Media3 (ExoPlayer + `MediaSessionService`) | 고품질 타임스트레칭, 커스텀 PCM 믹싱, 잠금화면/블루투스 이어폰 버튼 연동 |
| **유튜브 플레이리스트** | `NewPipeExtractor` (순수 JVM) | 유튜브/유튜브 뮤직 플리 URL 파싱 및 오디오 스트림 추출, 가벼운 APK 용량 |
| **로컬 음원 지원** | Android SAF (`OpenMultipleDocuments`) | 폰에 저장된 MP3/M4A/WAV/FLAC 파일도 동일하게 분석·재생 |
| **BPM/비트 분석기** | Android `MediaExtractor`/`MediaCodec` + 순수 Kotlin DSP (FFT Spectral Flux + Ellis DP Beat Tracker) | NDK 없이 순수 Kotlin으로 온디바이스 1~3초 내 정밀 비트맵 추출 |
| **로컬 DB / 캐시** | Room DB + 앱 내부 파일 캐시 (`filesDir/audio_cache`) | 분석 데이터, 사용자 보정값, 오프라인 오디오 캐시 영구 저장 |

```mermaid
flowchart LR
    YT["유튜브/YTM 플리 URL"] --> Ext["NewPipeExtractor"]
    Local["로컬 음원 (MP3/M4A)"] --> Cache
    Ext --> Cache["오프라인 오디오 캐시"]
    Cache --> Analyzer["온디바이스 BPM & 비트맵 분석기<br/>(MediaCodec + FFT + DP Beat Tracker)"]
    Analyzer --> DB[("Room DB<br/>BPM · BeatGrid · 변박구간 · 보정값")]
    DB --> Player["Media3 ExoPlayer Service"]
    Cache --> Player
    Player --> Sonic["SonicAudioProcessor<br/>(배속 + 피치 토글)"]
    Sonic --> Metro["MetronomeAudioProcessor<br/>(PCM 직접 합성 · 0ms 싱크)"]
    Metro --> Out["스피커 / 블루투스 이어폰"]
```

---

## 3. 화면 구성 (3개 탭)

1. **보관함 (Library)**
   - `[+ 유튜브 플리 추가]` (URL 붙여넣기 — 공개/일부 공개 플레이리스트 및 단일 영상 지원)
   - `[+ 내 음원 추가]` (로컬 파일 선택)
   - 플레이리스트 상세 화면: **`[전체 캐시 & BPM 분석]`** 버튼 (진행률 표시), 곡별 분석 상태 / 원곡 BPM / `[변박]` 뱃지 표시
2. **러닝 플레이어 (Player)**
   - **상단**: 목표 BPM 조절 (`-5 / -1 / 180 BPM / +1 / +5` + 빠른 프리셋) 및 현재 적용 상태 표시 (`원곡 95 BPM → 90 매칭 · 0.95x`)
   - **중앙 핵심 조작부 (큰 버튼)**:
     - **`[180 매칭 ↔ 90 매칭]`** 원터치 즉시 전환 (곡별 자동 기억)
     - **`[피치 유지 ON/OFF]`** 토글
     - **`[메트로놈 ON/OFF]`** + **노래 / 메트로놈 개별 볼륨 슬라이더**
   - **박자 미세 보정 패널**:
     - `[반박자 밀기 (+1/2)]` · `[-10ms]` · `[+10ms]` · **`[원래 분석값으로 초기화]`** (모든 보정은 곡별 저장되며, 초기화 버튼으로 언제든 원복 가능)
   - **하단**: 이전 곡 / 재생·일시정지 / 다음 곡 / 셔플 / 반복
3. **설정 (Settings)**
   - 기본 배속 전략 (`1배속 이상 우선` vs `자연 배속 자동`)
   - 기본 피치 유지 ON/OFF
   - 메트로놈 사운드 선택 (`우드블록` / `전자 틱` / `림샷`) & 강박 패턴 (`균일 180` / `2박 왼·오른발` / `4박 강세`)
   - 오프라인 오디오 캐시 용량 확인 및 전체 비우기

---

## 4. 구현 단계 및 검증 계획

1. **프로젝트 골격 & Gradle 구성**: `/Users/kim_minsoo/Documents/Coding/PaceBeat`에 Android Kotlin/Compose 프로젝트 생성 (Media3, Room, NewPipeExtractor, Coroutines)
2. **핵심 DSP 엔진 구현 & 단위 테스트**:
   - 순수 Kotlin FFT + Spectral Flux + DP Beat Tracker + 변박 감지기 구현
   - **합성 테스트(JVM Unit Test)**: 정확한 95 BPM, 128 BPM, 172 BPM 및 중간에 120→150 BPM으로 변하는 합성 클릭 트랙 오디오를 생성해 분석기 정확도(±0.5 BPM, 박자 오차 ±15ms 이내)를 자동 검증
   - `BpmMatcher`(180/90 정규화, 두 가지 기본 모드, 사용자 보정 및 초기화 로직) 단위 테스트 검증
3. **커스텀 오디오 파이프라인 (`MetronomeAudioProcessor` + `PlaybackService`)**:
   - `SonicAudioProcessor` 후단에 `MetronomeAudioProcessor`를 배치한 커스텀 `AudioProcessorChain` 구현
   - 변박 구간 자동 배속 전환, 볼륨 믹싱, 백그라운드 포그라운드 서비스(`MediaSessionService`) 연동
   - PCM 출력 버퍼에 클릭이 정확한 샘플 위치에 합성되는지 JVM 단위 테스트 검증
4. **유튜브 추출기 & 캐시/분석 파이프라인**:
   - `NewPipeExtractor` 기반 플레이리스트/영상 파싱 및 오디오 다운로드
   - 로컬 음원 가져오기 + Room DB 저장
5. **Compose UI 완성 및 APK 빌드**:
   - 3개 탭 UI + MiniPlayer 연동
   - `./gradlew testDebugUnitTest assembleDebug`로 전체 테스트 통과 및 설치 가능한 `app-debug.apk` 빌드 확인
   - 안드로이드 폰 설치 방법(USB `adb install` 또는 APK 파일 전송 설치) 안내
