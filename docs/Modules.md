# Modules

패키지·클래스를 역할별로 정리. 한 줄 설명 + 파일 링크.

## UI 레이어 (`kr.blogspot.charlie0301.wimple`)

### Activities
| 클래스 | 역할 |
|---|---|
| [SplashScreenActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SplashScreenActivity.kt) | 첫 화면. 약관 동의, 앱 잠금, 후잉 로그인 webview, token 교환, 초기 데이터 로딩. |
| [WimpleActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/WimpleActivity.kt) | 메인 호스트. drawer + toolbar + fragment 컨테이너. |
| [PaymentNoticeActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/PaymentNoticeActivity.kt) | API 한도 초과 시 안내. |
| [PostNewsActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/PostNewsActivity.kt) | 외부 앱에서 공유 인텐트 받아 후잉 BBS에 게시. |
| [BankNotificationListActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationListActivity.kt) | 아직 후잉으로 보내지 않은 은행 알림 표시·삭제·전송. |
| [BankNotificationReviewActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationReviewActivity.kt) | 은행 알림 검수. 분류 실행, 확정, 이체 합치기, 월별연결, 수동 입력 연결. |
| [UnsupportedBankNotificationListActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/UnsupportedBankNotificationListActivity.kt) | 후잉이 파싱 실패한 알림 표시·재전송·삭제. |
| [BankAppPickerActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankAppPickerActivity.kt) | 시스템 설치된 앱 중 은행/카드/페이 앱 선택 UI. |
| [AiClassificationLogActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/AiClassificationLogActivity.kt) | 개발자용 분류 로그 화면. 오픈소스 라이선스 항목을 10번 누르면 설정에 나타남. |
| [OpenSourceLicensesActivity](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/OpenSourceLicensesActivity.kt) | OSS 라이선스 전문 표시. |

### 핵심 기능 Fragments
| Fragment | 화면 |
|---|---|
| [TransactionInsertFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TransactionInsertFragment.kt) | 거래 입력 / 수정 / 매월 거래 입력. 계산기 패드, 거래명 추천, 쓰던 내용 보존, 은행 알림 수동 입력 패널. |
| [TransactionListFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TransactionListFragment.kt) | 날짜별 거래 목록, 이전 거래 이어 받기, 삭제, 접을 수 있는 예정 월별 거래. |
| [FinancialStateSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/FinancialStateSummaryFragment.kt) | 자산부채 종합 (BS) 차트. |
| [SavingStateSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SavingStateSummaryFragment.kt) | 자산 상세. |
| [DebtStateSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/DebtStateSummaryFragment.kt) | 부채 상세. |
| [IncomeExpenseSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/IncomeExpenseSummaryFragment.kt) | 비용수익 종합 (PL) 차트, 예산 비교. |
| [IncomeSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/IncomeSummaryFragment.kt) / [ExpenseSummaryFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/ExpenseSummaryFragment.kt) | 수익 / 지출 상세. |

### 두 칸 (sw600dp+) Pair Fragments
[TwoPaneFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TwoPaneFragment.kt) 베이스로 좌우 fragment 동시 호스팅:
- [TransactionPairFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/TransactionPairFragment.kt) — 거래 입력 + 거래 목록
- [IncomeExpensePairFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/IncomeExpensePairFragment.kt) — 수익 + 지출
- [SavingDebtPairFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SavingDebtPairFragment.kt) — 자산 + 부채

### 설정 Fragments
[SettingsHostFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SettingsHostFragment.kt) +
[SettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SettingsFragment.kt) (공통 키 상수) +
헤더별:
- [GeneralSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/GeneralSettingsFragment.kt) — 로그아웃, 섹션, 화면 모드, FAB, 앱 잠금
- [EntrySettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/EntrySettingsFragment.kt) — 메모창, 매월 거래 표시
- [BankNotificationSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationSettingsFragment.kt) — 은행 알림 후잉 전송 (외부입력)
- [LocalReviewSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/LocalReviewSettingsFragment.kt) — 은행 알림 자동 분류 입력, 분류 로그 보내기, 학습 데이터 백업
- [FinancialStateSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/FinancialStateSettingsFragment.kt) / [IncomeExpenseSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/IncomeExpenseSettingsFragment.kt) — 그래프 옵션
- [AboutSettingsFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/AboutSettingsFragment.kt) — 문의 / OSS 라이선스

### 보조 컴포넌트
| 클래스 | 역할 |
|---|---|
| [MenuFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/MenuFragment.kt) | enum: drawer 메뉴 id ↔ Fragment 팩토리 매핑 |
| [FloatingActionButtonController](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/FloatingActionButtonController.kt) | FAB 위치·아이콘·드래그 처리. 위치는 접힘 상태별로 저장 |
| [WimpleApplication](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/WimpleApplication.kt) | 프로세스 시작 시 화면 모드 적용 |
| [ThemeMode](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/ThemeMode.kt) | 화면 모드 (시스템 / 밝게 / 어둡게) |
| [PageTitle](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/PageTitle.kt) | 툴바의 화면 이름과 보고서 기간 |
| [AppLock](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/AppLock.kt) | 앱 잠금. 생체 인증 또는 단말의 PIN·패턴·비밀번호 |
| [SessionActions](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/SessionActions.kt) | 로그아웃·섹션 전환 시 지울 데이터 정리와 재시작 |
| [LocalReviewSuggestion](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/LocalReviewSuggestion.kt) | 자동 분류 입력 사용 권유 다이얼로그 |
| [LocalReviewDevice](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/LocalReviewDevice.kt) | 이 기기의 분류 방식(AI / 확정 내역) 안내 문구 |
| [BackupRestoreOffer](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BackupRestoreOffer.kt) | 첫 실행·기능 활성화 시 백업 복원 제안, 파일 선택 창 |
| [BankNotificationConfirmController](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationConfirmController.kt) | 검수 화면의 확정·일괄 확정 순서 제어와 결과 표시 |
| [BankNotificationSendNow](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationSendNow.kt) | 설정과 목록 화면이 함께 쓰는 "지금 전송" |
| [ClassificationLogSender](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/ClassificationLogSender.kt) | 분류 로그 전송 동의 다이얼로그와 메일 앱 호출 |
| [PostNewsText](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/PostNewsText.kt) | 뉴스 공유 화면의 텍스트 처리 |
| [WimpleListenerBinder](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/WimpleListenerBinder.kt) | impl ↔ fragment 메시지 라우팅 어댑터 |
| [CommandID](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/CommandID.kt) | UI ↔ impl 메시지 종류 식별자 |
| [IWimpleFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/IWimpleFragment.kt) | 메인 fragment 공통 인터페이스 (`handleMessage`, `setActivityInstance`) |

### 위젯 / 어댑터 (`widget/`)
- [AccountExpandableListAdapter](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/AccountExpandableListAdapter.java) / [AccountStateExpandableListAdapter](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/AccountStateExpandableListAdapter.java) — 거래 입력 / 자산부채 화면의 계정 목록.
- [accountstate/](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/accountstate/) / [budgetstate/](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/budgetstate/) / [entry/](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/entry/) — 각 row의 ItemView 와 ListAdapter 쌍.
- [DatePickerFragment](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/DatePickerFragment.kt) — 날짜 선택 다이얼로그.
- [AccountChip](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/AccountChip.java) — 화면 전체가 함께 쓰는 계정 이름 칩.
- [ItemListView](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/ItemListView.java) / [OnItemSelectionListener](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/widget/OnItemSelectionListener.java) — 항목 목록 뷰와 선택 콜백.

### 홈 화면 위젯
| 클래스 | 역할 |
|---|---|
| [MonthlySummaryWidgetProvider](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/MonthlySummaryWidgetProvider.kt) | AppWidgetProvider. 캐시 우선 렌더링, 월 이동·새로고침 핸들러, 백그라운드 fetch. |
| [MonthlySummaryWidgetService](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/MonthlySummaryWidgetService.kt) | RemoteViewsService. 캐시만 읽어 GridView 셀 생성. |

### 시스템 서비스 / 리시버
| 클래스 | 역할 |
|---|---|
| [BankNotificationListener](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/BankNotificationListener.kt) | NotificationListenerService. 선택된 앱의 알림을 정규화해 후잉 전송용 저장소([BankNotifications](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotifications.kt))와 검수 큐([LocalReviewQueue](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/LocalReviewQueue.kt))에 넣음. 앱 목록은 두 기능이 함께 씀. |

---

## Impl 레이어 (`kr.blogspot.charlie0301.wimple.impl`)

| 클래스 | 역할 |
|---|---|
| [WimpleImpl](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleImpl.java) | 싱글턴 코어. 인증 / 세션 / API 메서드 / DB handler 보유. UI에서 `WimpleImpl.getInstance()`로 접근. |
| [IWimpleImpl](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/IWimpleImpl.java) | 패키지 내부용 인터페이스 (Manager 클래스가 의존). |
| [EntryManager](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/EntryManager.kt) | 거래 fetch / 등록 / 수정 / 삭제 task thread 모음. |
| [ItemManager](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/ItemManager.kt) | 자주쓰는·최신·매월 item fetch task. |
| [RestAPIInvoker](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/RestAPIInvoker.kt) | OkHttp 4.x 기반 REST 클라이언트. `X-API-KEY` 헤더 생성, GET/POST/PUT/DELETE. |
| [RestResponseHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/RestResponseHandler.kt) | 402(한도 초과 안내)와 405(재로그인) 공통 처리. |
| [WimpleApiGate](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleApiGate.java) | API 종류별 동시 호출 1회 제한. |
| [WimpleApiQuota](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleApiQuota.java) | 남은 API 호출 횟수. |
| [WimpleAuthStore](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleAuthStore.java) / [WimpleProfileStore](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleProfileStore.java) | 로그인 토큰 / 프로필 사진 저장. |
| [BankNotifications](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotifications.kt) | 후잉 전송용 알림 저장소 (stored / pending / rejected) + 앱별 묶음 전송. |
| [BankNotificationPayloadBuilder](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotificationPayloadBuilder.kt) | 외부입력 페이로드 문자열 생성. |
| [WhooingNotifications](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WhooingNotifications.kt) | 툴바 알림 인디케이터용 `api/notifications.json` GET (PUT은 호출 X). |

### 은행 알림 자동 분류
동작 방식은 [BankNotificationLocalReview](BankNotificationLocalReview.md) 참고.

| 클래스 | 역할 |
|---|---|
| [LocalReviewQueue](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/LocalReviewQueue.kt) | 검수 대기 알림 큐 (SharedPreferences JSON, 최대 300건). |
| [BankNotificationClassifier](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/BankNotificationClassifier.kt) | 분류 파이프라인. 추출, 이체·월별·계좌 매칭, 유사도. |
| [ClassifierEngine](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/ClassifierEngine.kt) | 분류 방식(AI / RULE)과 선택 기준. |
| [RuleBasedExtractor](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/RuleBasedExtractor.kt) | AI 없이 금액·방향·거래처 추출. |
| [ConfirmBookings](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/ConfirmBookings.kt) | 확정한 거래의 전송과 학습. 화면이 닫혀도 끝까지 처리. |
| [OwnerNames](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/OwnerNames.kt) | 사용자 본인 이름 판별. 이체 상대가 본인이면 학습하지 않음 (RULE). |
| [LearningDataCleanup](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/LearningDataCleanup.kt) | 규칙이 바뀌었을 때 잘못 학습된 데이터 정리. |
| [LocalReviewGates](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/LocalReviewGates.kt) | 화면이 쓰는 판단 로직 중 테스트를 위해 분리한 것. |
| [ClassificationBackupManager](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/ClassificationBackupManager.kt) | 학습 데이터 백업·복원 (`Documents/Wimple`). |
| [AiClassificationLog](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/AiClassificationLog.kt) | 분류 로그 링 버퍼 (90건). |
| [AiLogConsentManager](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/AiLogConsentManager.kt) | 분류 로그 전송 동의를 물을 시점과 메일 내용. |
| [ShadowMode](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/ShadowMode.kt) | debug 전용. AI 기기에서 RULE 방식의 정확도를 비교 기록. |

### `impl/db/` — SQLite 캐시
| 클래스 | 역할 |
|---|---|
| [DatabaseHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/DatabaseHandler.java) | SQLite open helper, 공통 CRUD. |
| [SQLQueries](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/SQLQueries.java) | 공통 SQL 헬퍼. |
| [IDatabaseRecord](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/IDatabaseRecord.java) / [DatabaseRecordImpl](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/DatabaseRecordImpl.java) | 모델 클래스가 구현하는 DB 변환 인터페이스. |
| [AccountDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/AccountDBHandler.java) | 계정 캐시. |
| [AccountStateDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/AccountStateDBHandler.java) | 자산부채 행별 잔액. |
| [BudgetDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/BudgetDBHandler.java) | 예산 캐시. |
| [EntryDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/EntryDBHandler.java) | 거래 캐시. |
| [IncomeExpenseDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/IncomeExpenseDBHandler.java) | 비용수익 행별 합계. |
| [ItemDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/ItemDBHandler.java) | 자주쓰는·최신·매월 item. |
| [SectionDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/SectionDBHandler.java) | 섹션 목록. |
| [UserInfoDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/UserInfoDBHandler.java) | 사용자 정보. |
| [MerchantMappingDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/MerchantMappingDBHandler.kt) | 가맹점 → 계정 학습 매핑. 섹션별 `wimple_review*.db`. |
| [ExtractionExampleDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/ExtractionExampleDBHandler.kt) | AI 추출 프롬프트에 넣을 확정 예시. `wimple_extraction.db`. |
| [ShadowEvalDBHandler](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/db/ShadowEvalDBHandler.kt) | ShadowMode 결과. `wimple_shadow.db`, debug 전용. |

### `impl/util/` — 유틸리티
| 클래스 | 역할 |
|---|---|
| [Calculator](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/Calculator.java) | 거래 입력 화면의 사칙연산 계산기. |
| [ChartUtils](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/ChartUtils.java) | MPAndroidChart 도넛 차트 helper. |
| [DateFormatUtils](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/DateFormatUtils.java) | `yyyyMMdd` 등 후잉 서버 포맷 변환. |
| [DrawableBitmapCache](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/DrawableBitmapCache.java) | 비트맵 LRU 캐시. |
| [GenAiAvailability](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/GenAiAvailability.kt) | 단말 AI 지원 여부 확인과 모델 다운로드 요청. |
| [ImageUtils](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/ImageUtils.java) | 원형 비트맵 등 가공. |
| [KoreanWordSearch](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/KoreanWordSearch.kt) | 자주 쓰는 거래 한글 초성 검색. |
| [LocalFile](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/LocalFile.java) | 내부 저장소 read/write. |
| [RemoteContent](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/RemoteContent.java) | URL 내용 다운로드 (프로필 사진, 공유된 글의 제목). |
| [Utils](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/Utils.java) | sha1, JSON helper, … 잡유틸. |
| [WidgetItem](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/util/WidgetItem.java) | (앱 내) ImageView 비트맵 교체 helper. |

---

## Model 레이어 (`kr.blogspot.charlie0301.wimple.model`)

| 모델 | 의미 | 비고 |
|---|---|---|
| [Account](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/Account.java) | 후잉의 계정 (자산/부채/수익/비용/자본). | `what`이 분류, `id`는 `xN` 형식. |
| [AccountState](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/AccountState.java) | 특정 계정의 잔액·상태. | BS 화면 데이터. |
| [Budget](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/Budget.java) | 항목별 예산. | PL의 예산 비교. |
| [Entry](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/Entry.java) | 거래 1건. | `Item` 상속. `l_account*`, `r_account*`, `money`, `entry_date`, `memo`. |
| [Item](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/Item.java) | 거래의 공통 골격. | Entry / Frequent / Monthly item의 공통 부모. |
| [Section](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/Section.java) | 가계부 단위. | 한 사용자가 여러 섹션 보유 가능. |
| [UserInfo](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/model/UserInfo.java) | 사용자 프로필. | API count, 프로필 이미지 등. |

---

## Listener 인터페이스

| 인터페이스 | 역할 |
|---|---|
| [IWimpleResponseListener](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/IWimpleResponseListener.java) | API 응답 콜백. `WimpleListenerBinder`가 메시지로 변환. |
| [IWimpleStatusListener](../wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/IWimpleStatusListener.java) | 인증·초기화 상태 변경 알림. |

---

## 테스트와 개발 도구

| 위치 | 내용 |
|---|---|
| [app/src/test/](../wimple/app/src/test/java/kr/blogspot/charlie0301/wimple/) | 단위·화면 테스트. 실행 방법은 [Home](Home.md#테스트) 참고. |
| [tools/build_golden_local.py](../wimple/tools/build_golden_local.py) | debug 단말의 데이터로 `GoldenReplayTest`용 로컬 데이터셋 생성. 결과는 개인 금융정보이므로 커밋 금지. |
| [tools/shadow_report.py](../wimple/tools/shadow_report.py) | ShadowMode 결과 요약. 입력과 출력 모두 커밋 금지. |
