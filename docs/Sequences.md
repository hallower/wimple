# Sequences

핵심 흐름을 시간 순서로 정리. 클래스 설명은 [Modules](Modules.md), 스레드와 메시지 구조는
[Architecture](Architecture.md) 참고.

1. [앱 시작과 로그인](#1-앱-시작과-로그인)
2. [거래 입력](#2-거래-입력)
3. [거래 목록](#3-거래-목록)
4. [은행 알림 수신](#4-은행-알림-수신)
5. [은행 알림 후잉 전송](#5-은행-알림-후잉-전송)
6. [은행 알림 분류와 확정](#6-은행-알림-분류와-확정)
7. [홈 화면 위젯](#7-홈-화면-위젯)

## 1. 앱 시작과 로그인

```mermaid
sequenceDiagram
    actor U as User
    participant S as SplashScreenActivity
    participant W as WimpleImpl
    participant H as Whooing
    participant M as WimpleActivity
    U->>S: 앱 실행
    opt 첫 실행
        S->>U: 약관 동의
    end
    opt 앱 잠금 사용
        S->>U: 생체 인증 또는 단말 잠금
    end
    alt 저장된 토큰 없음
        W->>H: POST app_auth/request_token
        S->>H: webview로 app_auth/authorize
        U->>H: 로그인과 승인
        H-->>S: PIN
        W->>H: POST app_auth/access_token
        H-->>W: token, token_secret
    end
    W->>H: 섹션, 계정, 최근 항목, 월별 거래 조회
    S->>M: 로그인과 잠금 해제가 모두 끝나면 이동
    opt 이전 백업 발견
        M->>U: 학습 데이터 복원 제안
    end
    opt 자동 분류 입력이 꺼져 있고 권유 조건에 맞음
        M->>U: 사용 권유
    end
```

- 앱 잠금과 로그인은 함께 진행되고, 둘 다 끝나야 메인 화면으로 넘어감.
- 앱 프로세스가 새로 시작되면 어떤 화면으로 돌아오든 잠금을 다시 확인함
  (`AppLock.guard`).

핵심 파일:
[SplashScreenActivity.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SplashScreenActivity.kt),
[AppLock.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/AppLock.kt),
[BackupRestoreOffer.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BackupRestoreOffer.kt)

## 2. 거래 입력

```mermaid
sequenceDiagram
    actor U as User
    participant F as TransactionInsertFragment
    participant W as WimpleImpl
    participant E as EntryManager
    participant H as Whooing
    U->>F: 거래 입력 버튼
    F->>F: 계산 마무리, 입력값 확인
    F->>W: makeEntry(...)
    W->>E: PostEntryTaskThread 시작
    E->>H: POST api/entries/latest.json_array
    alt 성공
        H-->>E: 200
        E-->>F: GET_MAKE_ENTRY_RESPONSE_RECEIVED, 성공
        F->>F: 입력 화면 비우기
    else 거절
        H-->>E: 오류 코드
        E-->>F: 실패, 입력 내용 유지
    else 응답 없음
        E-->>F: MAKE_ENTRY_UNKNOWN
        F->>U: 후잉에서 등록 여부 확인 안내
    end
```

수정은 `PutEntryTaskThread`, 삭제는 `DeleteEntryTaskThread`가 같은 방식으로 처리함. 거래가
바뀌면 3초 뒤 위젯도 다시 받아옴 (`MonthlySummaryWidgetProvider.onEntriesChanged`).

핵심 파일:
[TransactionInsertFragment.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TransactionInsertFragment.kt),
[EntryManager.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/EntryManager.kt)

## 3. 거래 목록

```mermaid
sequenceDiagram
    actor U as User
    participant L as TransactionListFragment
    participant W as WimpleImpl
    participant H as Whooing
    U->>L: 당겨서 새로고침 또는 끝까지 스크롤
    L->>W: getAllEntries(latest, oldest)
    alt 다른 거래 요청이 실행 중
        W-->>L: false, 끝난 뒤 다시 요청
    else 요청 가능
        W->>H: GET api/entries.json_array
        H-->>W: rows, 최대 40건
        W->>W: 삭제된 거래(x0) 제외, 캐시 갱신
        W-->>L: GET_ENTRIES_RECEIVED
    end
```

- 과거로 갈 때는 한 달 단위로 요청함. 응답이 비었을 때만 이전 달로 넘어가고, 빈 달이 여섯
  번 이어지면 멈춤.
- 하루 거래가 한 번의 응답보다 많으면 그날의 나머지를 이어서 받음.

핵심 파일:
[TransactionListFragment.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TransactionListFragment.kt)

## 4. 은행 알림 수신

```mermaid
flowchart TD
    A[onNotificationPosted] --> B{사용자가 고른 앱인가?}
    B -- 아니오 --> X[무시]
    B -- 예 --> C[진행 중 알림과 묶음 요약 제외,<br/>본문 정규화]
    C --> D{자동 분류 입력 켜짐?}
    D -- 예 --> E{거래 알림으로 보이는가?}
    E -- 예 --> F[LocalReviewQueue에 저장]
    C --> G{후잉 전송 켜짐?}
    G -- 예 --> H{인증번호 알림인가?}
    H -- 아니오 --> I[BankNotifications에 저장]
```

- 두 기능은 앱 목록을 함께 쓰고 저장소는 따로 가짐. 둘 다 켜면 같은 알림이 양쪽에
  저장됨.
- 본문은 `EXTRA_BIG_TEXT`를 우선 사용함. 방향 제어 문자를 지우고 NFKC로 정규화함.
- 다시 게시된 같은 알림은 저장하지 않음.

핵심 파일:
[BankNotificationListener.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationListener.kt)

## 5. 은행 알림 후잉 전송

```mermaid
flowchart TD
    A[stored에 저장] --> B{설정한 개수 이상?}
    B -- 아니오 --> W[대기]
    B -- 예 --> C[stored를 pending으로 옮김]
    S[지금 전송] --> C
    C --> D[앱별로 묶어<br/>POST api/entries/outside.json]
    D --> E{응답}
    E -- "2xx, cnt 1 이상" --> F[pending에서 제거]
    E -- "2xx, cnt 0" --> R[rejected로 이동]
    E -- "그 밖의 4xx" --> R
    E -- "401, 402, 403, 405, 429" --> P[pending에 유지]
    E -- "5xx, 네트워크 오류" --> P
    P --> Q[WimpleActivity.onResume에서 재시도]
    Q --> C
```

- 앱별로 나누어 보내는 이유: 후잉이 한 요청을 한 은행의 형식으로만 읽음.
- rejected는 설정의 "인식되지 않은 알림 보기"에 나옴. 14일 또는 100건까지 보관함.
- 페이로드 형식은 [Whooing](Whooing.md#외부입력-페이로드-형식) 참고.

핵심 파일:
[BankNotifications.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotifications.kt),
[BankNotificationPayloadBuilder.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotificationPayloadBuilder.kt)

## 6. 은행 알림 분류와 확정

```mermaid
sequenceDiagram
    actor U as User
    participant R as BankNotificationReviewActivity
    participant C as BankNotificationClassifier
    participant Q as LocalReviewQueue
    participant B as ConfirmBookings
    participant H as Whooing
    U->>R: 알림 검수 열기
    loop 분류 결과가 없는 알림마다
        R->>C: classify(item)
        C-->>R: 상태, 거래명, 금액, 양쪽 계정
        R->>Q: 결과 저장
    end
    alt 확정
        U->>R: 확정
        R->>B: submit(...)
        B->>H: makeEntry
        H-->>B: 성공
        B->>B: 가맹점과 계정 학습
        B->>Q: 알림 제거
    else 수동 입력
        U->>R: 수동 입력
        R->>R: 거래 입력 화면으로 전달
        Note over R,Q: 등록에 성공하면 저장한 내용으로 학습하고 알림 제거
    end
```

- 단말 AI는 앱이 화면에 있을 때만 호출할 수 있어 알림을 받을 때가 아니라 검수 화면에서
  분류함.
- 확정한 거래의 날짜는 확정한 날이 아니라 알림을 받은 날임.

분류 규칙은 [BankNotificationLocalReview](BankNotificationLocalReview.md) 참고.

## 7. 홈 화면 위젯

```mermaid
sequenceDiagram
    participant L as Launcher
    participant P as MonthlySummaryWidgetProvider
    participant C as 위젯 캐시
    participant H as Whooing
    participant S as MonthlySummaryWidgetService
    L->>P: 추가, 한 시간마다 갱신, 버튼 누름
    P->>C: 캐시 읽기
    P->>L: 캐시로 먼저 표시
    P->>H: GET api/entries.json_array
    alt 성공
        H-->>P: rows
        P->>C: 일별 합계 저장
    else 실패
        P->>P: 기존 내용 유지, 안내 문구 표시
    end
    P->>L: 다시 표시
    L->>S: 날짜 칸 요청
    S->>C: 캐시만 읽어 칸 생성
```

- 위젯의 연월을 누르면 이번 달로 돌아감 (`ACTION_GOTO_TODAY`).
- 크기를 바꾸면 `sizesFor()`가 글자 크기를 다시 계산함. 칸의 너비와 줄 높이가 허용하는 값 중
  작은 쪽을 쓰고, 줄 수는 그 달의 실제 주 수를 따름.
- 로그아웃하거나 섹션을 바꾸면 이전 계정의 내용을 지움 (`onSessionChanged`).

핵심 파일:
[MonthlySummaryWidgetProvider.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/MonthlySummaryWidgetProvider.kt),
[MonthlySummaryWidgetService.kt](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/MonthlySummaryWidgetService.kt)
