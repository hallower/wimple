# Architecture

## 레이어 구조

```
+--------------------------------------------------------------+
|  UI  (kr.blogspot.charlie0301.wimple)                        |
|  SplashScreenActivity, WimpleActivity, *Fragment, widget/*   |
|  BankNotificationReviewActivity, MonthlySummaryWidget*       |
|  BankNotificationListener (system service)                   |
+--------------------------------------------------------------+
|  WimpleListenerBinder  (impl callback -> UI message)         |
+--------------------------------------------------------------+
|  Impl  (kr.blogspot.charlie0301.wimple.impl)                 |
|  WimpleImpl, EntryManager, ItemManager, RestAPIInvoker       |
|  BankNotifications            (forward to outside.json)      |
|  BankNotificationClassifier   (on-device classification)     |
|  LocalReviewQueue, ConfirmBookings                           |
+--------------------------------------------------------------+
|  Persistence                                                 |
|  impl/db/* (SQLite), SharedPreferences, Documents/Wimple     |
+--------------------------------------------------------------+
|  External: Whooing REST (https://whooing.com)                |
+--------------------------------------------------------------+
```

- **UI**: 화면 그리기와 사용자 입력 수집. `WimpleImpl`을 직접 호출.
- **Impl**: 인증, REST 호출, 캐시, 은행 알림 처리. 결과는 메시지로 비동기 전달.
- **Persistence**: 후잉 응답 캐시, 학습 데이터, 설정과 토큰.
- **External**: 후잉 REST만 호출. 예외로 뉴스 공유 화면이 공유된 링크에서 제목을
  읽음([PostNewsActivity.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/PostNewsActivity.kt)).
  은행 알림 분류는 단말 안에서 실행됨.

## 핵심 엔진: `WimpleImpl`

[WimpleImpl.java](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleImpl.java)는
약 2,500줄짜리 싱글턴 (`getInstance()`). 후잉 관련 로직의 진입점.

- **상태**: 로그인 여부, 작업 중인 섹션 ID, 사용자 정보, 캐시용 DB handler
- **API 메서드**: `getAllEntries`, `getAllAccounts`, `getFinancialState`, `makeEntry` 등
- **나뉜 책임**: 거래는 `EntryManager`, 거래명 추천과 월별 거래는 `ItemManager`, 토큰은
  `WimpleAuthStore`, 동시 호출 제한은 `WimpleApiGate`, 남은 호출 횟수는
  `WimpleApiQuota`

세션이 준비되기 전(`isInitializedFinished() == false`)에는 대부분의 API 메서드가
`false`를 돌려주고 아무것도 보내지 않음. 이 경우 응답 콜백도 오지 않으므로 호출한 쪽이
반환값을 확인해야 함.

## 메시지 흐름

`CommandID`가 두 개이므로 주의. impl 안에서 쓰는 `WimpleImpl.CommandID`(`CMD_*`)와 UI에서
쓰는 [CommandID.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/CommandID.kt)는
서로 다름.

```mermaid
sequenceDiagram
    participant F as Fragment
    participant W as WimpleImpl
    participant T as Task thread
    participant D as Dispatching thread
    participant B as WimpleListenerBinder
    F->>W: getAllEntries(...)
    W->>T: start()
    T->>T: REST 호출, DB 캐시 갱신
    T->>D: sm(CMD_GET_ENTRIES, status, list)
    D->>B: onGetEntriesResponseReceived(...)
    B->>F: handleMessage(GET_ENTRIES_RECEIVED), 메인 스레드
```

Fragment는 콜백을 직접 받지 않고 `WimpleActivity`가 전달하는 `Message`를
`handleMessage`에서 처리함.
[WimpleListenerBinder.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/WimpleListenerBinder.kt)가
impl의 listener 인터페이스를 UI 메시지로 바꿔 줌.

## 스레딩 모델

- **메인 스레드**: UI, `RemoteViews`, 간단한 설정 읽기.
- **Task thread**: 네트워크 호출마다 `Thread`를 새로 시작.
- **Dispatching thread**: `WimpleImpl`의 `HandlerThread`. Task의 결과를 받아 listener를
  호출함. listener가 메인 스레드에서 불린다고 가정하면 안 됨.
- **Coroutine**: 은행 알림 분류, 학습 데이터 백업·복원 등 비교적 새로운 코드에서 사용.
- **단일 스레드 executor**: 알림 수신 후 큐 저장(`BankNotificationListener`)과 확정 후
  학습(`ConfirmBookings`).
- **동시 호출 제한**: `WimpleApiGate`가 거래, 자산부채, 비용수익, 예산, 뉴스 등록을
  종류별로 한 번에 하나씩만 허용. 이미 실행 중이면 새 요청은 거절됨.

## 화면 구성

- `WimpleActivity`가 drawer, toolbar, FAB, fragment 컨테이너를 가짐.
- `MenuFragment` enum이 메뉴 ID와 Fragment를 연결하고, `replaceWimpleFragment(menuId)`가
  화면을 교체함.
- `sw600dp` 이상에서는 `TransactionPairFragment`, `IncomeExpensePairFragment`,
  `SavingDebtPairFragment`가 두 화면을 나란히 표시함.
- 거래 입력 화면은 쓰던 내용을 보존함. 화면 이동, 접기·펴기, 시스템에 의한 재생성에서
  모두 유지됨.

## 거래 쓰기와 응답 유실

거래 등록·수정·삭제는 두 번 실행되면 안 됨.

- `RestAPIInvoker`는 쓰기 요청의 본문을 한 번만 보냄 (`SentOnceBody`). 연결이 끊겨도 자동
  재전송하지 않음.
- 응답을 받지 못했지만 서버에 도달했을 수 있으면 실패와 구분해서 알림
  (`Reply.maybeDelivered`). UI는 후잉에서 등록 여부를 확인하라고 안내함.
- 검수 화면에서 확정한 거래는 `ConfirmBookings`가 처리하므로 화면이 닫혀도 학습과 큐
  정리까지 끝남.

## 저장소

| 저장소 | 내용 | 로그아웃 | 섹션 전환 |
|---|---|---|---|
| `wimple` (캐시 DB) | 계정, 거래, 예산 등 후잉 응답 | 삭제 | 삭제 |
| `wimple_review*.db` | 학습한 가맹점 매핑. 섹션별 파일 | 삭제 | 유지 |
| `wimple_extraction.db` | AI 추출 예시 | 삭제 | 유지 |
| `wimple.localreview` | 검수 대기 알림 | 삭제 | 유지, 분류 결과만 초기화 |
| `wimple.ailog` | 분류 로그 90건 | 삭제 | 유지 |
| 기본 SharedPreferences | 설정 | 초기화 (화면 모드는 유지) | 유지 |
| `Documents/Wimple/` | 학습 데이터 백업. 켠 경우에만 | 유지 | 유지 |

캐시 DB에는 최근 3개월 거래가 들어 있음. `EntryManager.syncEntryCacheIfNeeded`가 주기적으로
나누어 받으며, 분류기가 비슷한 과거 거래를 찾을 때 사용함.

## 인증과 세션

- 첫 로그인은 `SplashScreenActivity`의 webview에서 진행. 후잉이 준 PIN을
  `app_auth/access_token`에서 token으로 교환함.
- `token`과 `tokenSecret`은 `WimpleAuthStore`가 저장하고 다음 실행 때 읽음.
- 모든 API 호출에 `X-API-KEY` 헤더를 붙임. 형식은
  [Whooing](Whooing.md#인증-헤더-x-api-key) 참고.
- `app_secret`은 빌드할 때 `local.properties`나 환경변수 `WIMPLE_APP_SECRET`에서 읽어
  `BuildConfig`에 넣음. 소스에는 없지만 **배포된 앱에서는 추출할 수 있는 값**이므로 비밀로
  가정한 설계를 하지 말 것.
- 서버가 405를 돌려주면 로그인 정보와 캐시를 지우고 로그인 화면으로 다시 시작함. 학습
  데이터는 유지됨.
