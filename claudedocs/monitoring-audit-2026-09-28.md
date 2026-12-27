# Investment OS Monitoring System — 독립 감사 (2026-09-28)

- 대상: `feat/continuous-monitoring` @ `e2becab` (PR #56 배포본과 동일 코드)
- 범위: `analysis-service/app/monitoring/*`, `trading-backend/.../monitoring/*`, `notification/*`, `intelligence/ingestion/*`, `V47__create_continuous_monitoring_state.sql`, `application.yml`, `compose.staging.credentialed.yaml`, Doppler `trade/stg` (이름만)
- 코드 수정 없음. 증거 생성은 세션 scratchpad에서만 수행.

## 0. 실행 증거

| 항목 | 결과 |
|---|---|
| analysis-service pytest (전체) | 56 passed (monitoring 22) |
| Java `Monitoring*`, `NotificationOutbox*`, `Telegram*`, `AutomatedMarketEventIngestion*` (JDK21 + Testcontainers/colima) | 43 tests, 0 fail |
| 합성 시나리오 (`scenarios.py`, 실제 `evaluate()` 호출) | 필수 A/B/C/E/E' PASS, D/D' FAIL, 추가 FP/FN 4건 FAIL |
| 순차 replay (`replay.py`, 실제 evaluator + persister 알림 게이트 **복제본**) | 아래 §13 |
| FRED 실데이터 (2026-09-28 조회) | DEXKOUS/DEXJPUS/DTWEXBGS 최신 **2026-09-18**(10일 전), BAMLH0A0HYM2·DFII10·SOFR 최신 2026-09-24, DFII10 = **2.85%** |
| 스테이징 DB/로그 | **미검증** (접근 불가: cloudflared/대시보드 로그인 필요) |

---

## A. Executive Verdict

```text
현재 수준: Prototype (상위) — Usable 직전
```

**서버를 켜놓고 실제 포트폴리오 감시를 맡겨도 되는가? → 아니오.**

설계 골격(Vulnerability/Shock/Contagion/Buffers 분리, 4축 velocity, 상태 저장·전이 이력, outbox→Telegram, LLM·주문 분리)은 올바르다. 그러나:

1. **감시 루프가 죽거나 데이터가 끊겨도 아무 알림이 없다** (heartbeat·freshness 알림 부재, fingerprint skip이 stale 감지를 막음).
2. **포트폴리오 리스크 경로가 운영에서 대부분 비활성**: sector/factor 한도 항상 null, thesis invalidation 입력 항상 빈 리스트, USD/KRW가 주 대부분 stale → weight 계산 불가 가능성(미검증·고확률).
3. **P0_SYSTEMIC는 운영에서 사실상 도달 불가** (SEC 요약이 `"8-K for AAPL"` 수준이라 키워드 분류기가 절대 매칭 안 함). 반대로 **분기말 SOFR 스파이크 + 소형주 로테이션만으로 STRONG_RISK_OFF** 가 나온다 (2일 뒤 09-30 분기말).
4. **Shock·Buffers는 계산만 되고 상태 결정에 전혀 쓰이지 않는다.**

---

## B. Scorecard

```text
Production readiness:     30/100
Monitoring completeness:  35/100
Risk detection quality:   40/100
False-positive resistance: 35/100
Failure resilience:       40/100
Portfolio usefulness:     25/100
```

| 영역 | 점수 | 상태 | 핵심 문제 |
|---|---:|---|---|
| Market Risk | 45 | PARTIAL | Shock/Buffer 미사용, P0 도달 불가, FX 축 대부분 UNKNOWN, 절대 drawdown/VIX 없음, 2개 WARN=STRESS로 과민 |
| Portfolio Risk | 25 | IMPLEMENTED BUT UNRELIABLE | sector/factor cap null 고정, invalidation 입력 없음, 장외엔 포지션 0개, KRW 환산 실패 시 weight 전부 null |
| Event Monitoring | 35 | PARTIAL | SEC 8-K/10-Q/10-K만, 전부 “material”, item code 없음, S-3/424B(ATM·증자) 누락, IR 미설정, 장외 filing은 다음 세션까지 지연 |
| Watchlist | 45 | PARTIAL | DB→Rule→Scanner 구조 OK, 경계 oscillation 무방비, 종목당 broker 3회 순차 호출, 장중 누적거래량 vs 일평균 비교 |
| Alert Quality | 40 | PARTIAL | 동일 상태 반복 억제 OK, filing dedup OK / hysteresis·cooldown 없음, 하향 후 재상향마다 재알림, 포지션별 ATTENTION 폭주, severity 없음 |
| Data Reliability | 35 | PARTIAL | point 단위 asOf/collectedAt/source OK, UNKNOWN≠0 OK / H.10 주간 발표를 DAILY 4일로 판정, 핵심 시리즈 stale이 proxy로 가려짐 |
| Scheduler | 35 | UNRELIABLE | lock 없음, 전역 스케줄러 스레드 1개 공유(주문 outbox 포함), heartbeat 없음 |
| Failure Resilience | 40 | PARTIAL | 사용자별 예외 격리·Telegram 재시도 OK / evaluator·FRED·broker 장애가 전부 WARN 로그로만 소멸 |
| Tests | 45 | PARTIAL | 단위·계약 충실 / persister 통합 2개뿐, 알림 dedup·oscillation·scheduler·E2E 테스트 0 |
| **Overall** | **36** | **Prototype** | “동작은 하지만 조용히 실패할 수 있다” |

---

## C. Requirement Coverage

### C-1. Market Risk Engine

| Requirement | Implementation | Evidence | Test | Status |
|---|---|---|---|---|
| Vulnerability 레이어 | `_vulnerability()` 9개 규칙 | `market_risk.py:70-80,196-248` | `test_vulnerability_alone_does_not_raise_market_risk_state` | PARTIAL — 운영 입력은 `rates.real_10y` 1개뿐(FRED DFII10). valuation/ERP/concentration/CRE/private credit/mortgage/consumer/HF leverage **데이터 소스 없음** |
| Vulnerability 단독 Risk-off 금지 | EARLY_WARNING은 `worsening AND 어떤 축 WARN` | `market_risk.py:437` | 시나리오 E' (real 10Y 2.7% 상승, 축 정상) → NORMAL | FULLY IMPLEMENTED |
| nominal/real/breakeven 10Y | FRED DGS10/DFII10/T10YIE, `_yield_decomposition` | `MonitoringFredSeriesAdapter.java:14-24` | FRED adapter test | PARTIAL — nominal·breakeven은 표시만, 상태 영향 없음 |
| RSP/SPY, IWM/SPY, SOXX/SPY | 일봉 비율 21포인트 | `MonitoringQuoteAdapter.java:40-45` | `suppliesTwentyOneDateAlignedRatioPoints...` | PARTIAL — 장중만 수집, 장 종료 30분 후 값 null → EQUITY UNKNOWN |
| Breadth (above DMA, A/D, NH-NL), mega-cap leadership | 규칙만 존재 | `market_risk.py:20-25` | Python 단위 테스트만 | STUB — 공급자 없음 |
| Shock 8유형 | enum + 키워드 분류기 | `models.py:51`, `MonitoringOfficialSignalClassifier` | classifier test | **IMPLEMENTED BUT UNUSED** — `shock.status`는 state 결정 로직(`market_risk.py:426-440`)에 등장하지 않음. 입력 요약(“DFF observation: 4.33”, “8-K for X”)이 키워드를 포함할 일 거의 없음 |
| Contagion 4축 독립 상태 | EQUITY/CREDIT/FUNDING/FX 각각 status | `_axis_results` | 시나리오 A–D | FULLY IMPLEMENTED (구조) |
| Equity 축 | rsp/iwm/soxx 비율 | 위 | 위 | PARTIAL (breadth·leadership 없음) |
| Credit 축 | HY/IG OAS(FRED), HYG/LQD, KRE/XLF | — | 시나리오 B/C | PARTIAL — HY→IG **전파 순서** 로직 없음(동시 여부만), leveraged loan 없음 |
| Funding 축 | SOFR−DFF 파생 1개 | `_with_derived_funding_spread` | `test_fred_sofr_and_fed_funds_series_form_a_funding_spread_signal` | PARTIAL — Repo/SRF usage/MOVE/Treasury liquidity 없음 |
| FX 축 | DEXJPUS, DTWEXBGS | FRED | extra.py | **IMPLEMENTED BUT UNRELIABLE** — H.10 주간 발표(현재 10일 전) vs DAILY MAX_AGE 4일 → 대부분 시간 UNKNOWN |
| 5D/10D/20D velocity | 관측치 offset + 경과일 검증 | `_velocity` | weekly cadence test | FULLY IMPLEMENTED |
| acceleration | 없음 | — | — | NOT IMPLEMENTED |
| cross-axis simultaneity | 축 개수 조건 | `market_risk.py:428-436` | A–C | PARTIAL (FX는 전이 조건에 불포함) |
| Buffers | 9개 규칙 | `_buffer_result` | revenue revisions test | **IMPLEMENTED BUT UNUSED** — state 결정에 미반영, 운영 공급자 0개 |
| 상태 5단계 | NORMAL~P0_SYSTEMIC | `market_risk.py:426-440` | 시나리오 | PARTIAL — P0는 incident 텍스트 경로만 |

### C-2. Portfolio Monitor

| Requirement | Implementation | Evidence | Status |
|---|---|---|---|
| quantity/avgCost/marketValue/weight | 계좌 합산, USD 환산 | `MonitoringPortfolioReader.read` | PARTIAL — KRW 존재 시 USD/KRW(4일 이내) 필요, 현재 FRED 최신 09-18 → **weight 전부 null 가능 (미검증·고확률)** |
| 여러 계좌 동일 종목 합산 | `PositionGroup` | `:81-83` | FULLY IMPLEMENTED |
| sector/factor/beta/correlation/thesis/alpha/conditions | `monitoring_position_contexts` 수동 입력 | V47, `MonitoringController` PUT | PARTIAL — beta/correlation은 저장만, 계산 사용 0 |
| sector/factor 집중도 | Python 로직 존재 | `portfolio_risk.py:57-68` | **STUB in prod** — `RiskPolicyInput(maxConcentration, null, null)` 고정 (`MonitoringPortfolioReader.java:46-47`). 시나리오: SEMIS 85%에서도 breach 0 |
| Portfolio State 5단계 | NORMAL/ATTENTION/REDUCE/THESIS_INVALIDATED/P0 | `portfolio_risk.py:110-119` | PARTIAL — THESIS_INVALIDATED 입력 `List.of()` 고정(`:105`) → **도달 불가** |
| Risk Policy 연결 | maxConcentration만 | 위 | PARTIAL |
| 시장 상태 → 포트폴리오 | 비NORMAL이면 전 종목 ATTENTION | `:116` | PARTIAL — 종목 beta·섹터 무관 일괄 부여 |
| 평균단가 비왜곡 | avgCost는 판단에 미사용 | 코드 전체 | FULLY IMPLEMENTED (좋음) |
| Material event → 포지션 | 없음 | — | NOT IMPLEMENTED (이벤트는 별도 EVENT scope, 포지션 상태 불변) |

### C-3. Material Event Monitor

| Requirement | Evidence | Status |
|---|---|---|
| 실제 SEC adapter | `ConfiguredMarketEventProvider.sec` (submissions API, CIK 자동 매핑) | FULLY IMPLEMENTED (수집) |
| 8-K/10-Q/10-K | `MonitoringEventReader.kind` 정규식 | PARTIAL — 전부 kind=FILING |
| earnings/guidance/ATM/offering/M&A/CEO/rating/default/delay | IR 키워드 분류만, 스테이징 IR feed 미설정 | STUB — S-3, 424B*, SC 13D/G, Form 4, 8-K Item 코드 없음 |
| 중복 방지 | `uq_monitoring_state_source_event` + `MATERIAL:<id>` | FULLY IMPLEMENTED (`rejectsDuplicateSourceEventForTheSameScope`) |
| materiality filter | “official이면 material” | NOT IMPLEMENTED — 모든 10-Q가 THESIS_RECHECK 알림 |
| THESIS_RECHECK_REQUIRED | EVENT scope 상태 | PARTIAL — 포지션 상태와 무연결 |
| 루머 ≠ P0 | SECONDARY 소스 제외 | FULLY IMPLEMENTED (`test_secondary_incident_without_official_verification_cannot_raise_p0`) |
| 적시성 | 장외 → 포트폴리오 positions 비어 symbol 매칭 실패 → **다음 US 정규장까지 지연** (금 16:05 8-K → 월 09:30) | UNRELIABLE |

### C-4. Watchlist

| Requirement | Evidence | Status |
|---|---|---|
| DB→Rules→Scanner→State | `monitoring_watchlist` + 단일 스케줄러 루프 | FULLY IMPLEMENTED |
| WATCH/PREPARE/ACTION_CANDIDATE/INVALIDATED | `watchlist.py`, DB CHECK | FULLY IMPLEMENTED |
| 가격·거래량·RS 공동 게이트 | `watchlist.py:42-56` | FULLY IMPLEMENTED (테스트 3개) |
| breakout/reclaim/support | 사용자 지정 가격 밴드뿐 | PARTIAL |
| INVALIDATED 종결 | `:34` | FULLY IMPLEMENTED (재진입 경로도 없음) |
| 스케줄러 수 고정 | 종목 수 무관 1개 | FULLY IMPLEMENTED |
| 확장성 | 종목당 quote+candles+SPY candles 3회 **순차**, SPY 캐시 없음 → 500종목=1,500 call/cycle | UNRELIABLE at scale |

### C-5. Alert Engine

| 기준 | Evidence | Status |
|---|---|---|
| Market 상승 알림 | `persistMarket` rank 비교 | ✅ |
| Portfolio 상승 알림 | `persistPortfolio` | ✅ (단 종목 수만큼) |
| Risk Policy breach | `EVENT/POLICY:*` | ✅ (maxConcentration만) |
| Thesis invalidation | 입력 없음 | ❌ |
| Material event | ✅ (materiality 없음) |
| Watchlist 변경 | ✅ (상·하향 모두 알림) |
| **수집 실패 알림** | 없음 (WARN 로그만) | ❌ |
| EARLY→EARLY→EARLY 재알림 금지 | `MonitoringStateStore.observe` 동일 상태 → null | ✅ replay t4 |
| 동일 filing 재알림 금지 | unique constraint | ✅ |
| 단일 VIX/금리/헤드라인 무알림 | VIX 없음, 금리 단독 NORMAL(E), 헤드라인은 shock 미사용 | ✅ (단 “못 봐서” 통과) |
| threshold oscillation | hysteresis·cooldown 없음 | ❌ replay t8–t11, watchlist 8사이클 7회 |
| severity | payload에 없음 | ❌ |
| evidence/timestamp/source | evidence map, observedAt | ✅ |

### C-6. 아키텍처 경계

| 기준 | Evidence | Status |
|---|---|---|
| 루프 내 LLM 호출 없음 | grep `openai|anthropic|llm|chatgpt` monitoring 0건 | ✅ |
| 자동매매 없음 | monitoring 패키지에서 order API 호출 0건, 포트폴리오 동기화는 read-only `syncForMonitoring` | ✅ |
| LLM 실패 무관 | LLM 의존성 없음 | ✅ |

---

## D. Critical Gaps

### P0 — 실제 돈 관리에 맡기면 위험

**P0-1. 조용한 실패 (heartbeat·데이터 장애 알림 부재)**
- 현재: `MonitoringScheduler.run`·`MonitoringCoordinator.runCycle` 예외 → WARN 로그. `OperationalReadinessService`는 stock provider 수동 점검만. `alreadyEvaluated`(fingerprint)가 입력 불변 시 평가 자체를 건너뜀 — fingerprint에 `now` 미포함이므로 **수집이 멈추면 평가가 멈추고, 평가가 멈추면 stale 판정도 멈춘다.**
- 실패 시나리오: analysis-service 다운 / FRED 키 만료 / Toss 토큰 만료 → 며칠간 NORMAL 유지, Telegram 무음. 사용자는 “조용함=평온”으로 오인.
- 수정: 사이클 결과(성공/실패/skip, 축별 UNKNOWN 수, 최신 asOf)를 DB에 기록 + `MONITORING_HEALTH` 상태를 MARKET scope와 같은 전이 규칙으로 관리(DEGRADED 진입 시 1회 알림) + fingerprint에 시간 버킷 또는 freshness 경계 포함.
- 영향: False sense of security 대부분 해소.

**P0-2. 포트폴리오 리스크 경로 비활성**
- 현재: sector/factor cap null 고정, invalidation evidence `List.of()`, USD/KRW DAILY 4일 한도 vs H.10 주간 발표(실측 10일 전).
- 실패 시나리오: 반도체 85% 집중 → 무알림(시나리오 실측). KRW 현금 보유 계좌면 모든 weight null → maxConcentration도 무력화, 포지션 INSUFFICIENT_DATA → ATTENTION 알림조차 skip(`persistPortfolio:116`).
- 수정: RiskPolicy에 sector/factor 한도 추가·연결, USD/KRW를 broker 환율 또는 WEEKLY cadence로, 포지션 context 누락 시 명시적 UNKNOWN 알림, invalidation 입력 경로(수동 체크 or 이벤트 연결).
- 부가 효과: cap null 때문에 `policySnapshotComplete`가 영원히 false → `closeMissingPositions`·sector/factor breach 해제 **절대 실행 안 됨** (replay 전 단계 posDataQuality=PARTIAL로 확인).

**P0-3. 스케줄러 단일 스레드 공유**
- 현재: `spring.task.scheduling.pool.size`·virtual thread 설정 없음 (application.yml, compose, Doppler 이름 확인). Spring 기본 1 스레드를 Monitoring·Telegram·NotificationOutbox·**OrderOutbox**·Ingestion·Sheet·Refresh가 공유.
- 실패 시나리오: watchlist 100종목 × 3 broker call × 타임아웃 → 모니터링 사이클 수 분 → 주문 outbox·Telegram 전달 동일 시간 정지.
- 수정: 스케줄러 pool 분리 또는 모니터링 전용 executor, 사이클 시간 metric.

**P0-4. 상태 규칙의 FP/FN 양극단**
- FP: 분기말 SOFR +12bp(5D) 단독으로 FUNDING STRESS(임계 5D 10bp) + IWM·RSP 각 −2.5% → EQUITY STRESS(WARN 2개=STRESS) → **STRONG_RISK_OFF**, buffer SUPPORTIVE 무시. 09-30 분기말에 실제 발생 가능(plausible).
- FN: 엔캐리 청산형(USDJPY −8%, 반도체 −10% rel, 신용 후행) → **NORMAL** (FX는 전이 조건에 없음 + 실데이터 stale). 지수 전반 −12% 폭락(비율 불변) → **NORMAL** (절대 drawdown·VIX 없음). Funding+Credit 극단 → P0 아님.
- 수정: FX를 전이 조건에 포함, SPY 절대 drawdown/VIX 추가, 월말·분기말 SOFR 계절성 보정(또는 SOFR−IORB, 2일 지속 조건), WARN 2개=STRESS 규칙 재검토, Buffers를 1단계 감쇄 요소로, P0를 시장 지표 기반 경로로도 정의.

### P1 — 조기 보완

| # | Gap | 실패 시나리오 | 수정 |
|---|---|---|---|
| P1-1 | hysteresis/cooldown 없음 | NORMAL↔EARLY 왕복마다 시장 1 + 보유종목 N 알림 (replay t9·t11: 각 9건) | 하향은 N사이클 지속 요구, 재상향 cooldown |
| P1-2 | ATTENTION 폭주 | 50종목 보유 시 시장 1단계 상승 = 51 Telegram, batch 1/15s → 약 13분 | 포트폴리오 요약 1건으로 집계 |
| P1-3 | 이벤트 materiality 없음·폼 누락 | 매 10-Q 알림, ATM(424B5)·S-3 무시 | 8-K Item 파싱, 폼 화이트리스트, severity |
| P1-4 | 장외 filing 지연 | 금요일 장후 8-K 월요일 개장까지 미알림 | 이벤트 매칭은 최신 성공 snapshot 보유목록 사용(ingestion과 동일) |
| P1-5 | stale 핵심 시리즈가 proxy로 은폐 | HY OAS 6일 stale인데 CREDIT=NORMAL(HYG/LQD 신선) | 축별 필수 시리즈 정의, 결손 시 축 DEGRADED |
| P1-6 | 월요일 FRED 결손 | 월요일 US 장중 DFII10/HY OAS 최신이 목요일 → 4일 초과 → UNKNOWN | business-day 기반 freshness |
| P1-7 | multi-instance lock 없음 | 2 인스턴스 → broker 호출 2배(상태 전이는 FOR UPDATE로 직렬화되어 중복 알림 가능성 낮음) | DB lease(ingestion의 `MarketEventIngestionLease` 재사용) |
| P1-8 | vulnerability worsening 임계 과민 | real 10Y 10D +3bp면 worsening; 현재 2.85% → HIGH 상시 → 사실상 “축 WARN 1개 = EARLY_WARNING” | 임계 상향/정규화 |

### P2 — 품질/확장성

- SPY candles 종목마다 재조회 → 사이클 내 캐시. 순차 호출 → 제한된 병렬 + rate limit.
- `monitoring_event_cursors.baseline` 전진 안 함 → 매 사이클 baseline 이후 전체 스캔(LIMIT 5000).
- `monitoring.macro-interval` 설정 미사용(dead config).
- 장중 누적 거래량 vs 일평균 비교(코드 주석 인정) → 개장 초반 ACTION_CANDIDATE 거의 불가.
- 알림 payload severity/우선순위 없음, Telegram 전송 순서 created_at 순.

---

## E. False Sense of Security

| 겉모습 | 실제 |
|---|---|
| “Shock 8유형 지원” | 계산 후 state 결정에서 **미사용** + 입력 요약에 키워드 없음 |
| “Buffers로 과잉 Risk-off 방지” | state 결정에 **미사용**, 운영 공급자 0 |
| “P0_SYSTEMIC” | 공식 소스 요약에 “forced liquidation”+“fund/bank” 필요 — SEC 요약은 `"8-K for AAPL"` → **도달 불가** |
| “sector/factor 집중도” | Python 로직·테스트만, 운영 입력 null 고정 |
| “THESIS_INVALIDATED” | 입력 경로 없음 → 도달 불가 |
| “FX 축(엔캐리)” | 실데이터 10일 stale → UNKNOWN, 살아있어도 전이 조건에 없음 |
| “breadth·MOVE·repo·mega-cap” | 규칙만 있고 공급자 없음, dataQuality 항상 PARTIAL이라 구분 안 됨 |
| “Telegram 조용함 = 시장 평온” | 루프 정지·evaluator 422·FRED 장애 모두 무음 |
| “포지션 청산 반영” | `closeMissingPositions` 조건이 영원히 false |
| “통합 테스트 통과” | persister 통합 2개(정책 해제, 계약 거부). 알림 dedup·oscillation·스케줄러·E2E 없음 |

---

## F. Missing Detection

- **시장**: SPY/QQQ 절대 drawdown, VIX/VIX term structure, MOVE, 실현변동성, 원유·인플레이션 서프라이즈 수치, 엔캐리(FX 실시간), 신용 전파 순서, 한국 계좌 관점 USD/KRW 급변.
- **포트폴리오**: 섹터·팩터 집중, beta 가중 익스포저, 종목 간 상관 급등, 포지션 일중 급락(가격 기반 ATTENTION 없음), 현금 비중, 레버리지·증거금, 실적 발표일 사전 경고.
- **기업 이벤트**: 증자/ATM(S-3·424B), 대주주 매도(Form 4/13D), 8-K Item 별 중요도(2.02 실적, 5.02 경영진, 1.01/1.02 계약, 2.04 가속조항), 신용등급, 거래정지.
- **데이터 장애**: 모니터링 루프 정지, analysis-service 계약 불일치(422 실측 — Java는 WARN만), 브로커 토큰 만료, 캘린더 조회 실패(fail-closed → 장중 가격 감시 무음 중단), FRED 발표 지연.

---

## §4 필수 시나리오 결과 (실행 증거)

| 시나리오 | 기대 | 결과 | 축 상태 |
|---|---|---|---|
| A 실질금리 급등 + breadth 악화 | EARLY_WARNING | **EARLY_WARNING ✅** | EQ=WARN 나머지 NORMAL |
| B A + HY 급확대 | RISK_TRANSITION | **RISK_TRANSITION ✅** | EQ=WARN CR=STRESS |
| C HY→IG + 리더십 붕괴 | STRONG_RISK_OFF | **STRONG_RISK_OFF ✅** | EQ=STRESS CR=STRESS |
| D Repo/Funding + Credit 급악화 | P0_SYSTEMIC | **RISK_TRANSITION ❌** | CR=STRESS FU=STRESS |
| D' D + Equity stress | P0_SYSTEMIC | **STRONG_RISK_OFF ❌** | 3축 STRESS |
| E 10Y 5.5% 돌파 단독 | 자동 Risk-off 금지 | **NORMAL ✅** | — |
| E' + real 10Y 2.7% 상승 | NORMAL | **NORMAL ✅** | vuln=HIGH |
| Vuln HIGH + EQ WARN + EPS 양호 | 과도 분류 금지 | EARLY_WARNING ✅ | buffers SUPPORTIVE |
| 분기말 SOFR +12bp + 소형주 −2.5% | ≤EARLY_WARNING | **STRONG_RISK_OFF ❌ (FP)** | EQ=STRESS FU=STRESS |
| 엔캐리 청산 | ≥RISK_TRANSITION | **NORMAL ❌ (FN)** | EQ=STRESS FX=STRESS |
| 지수 −12% (비율 불변) | ≥EARLY_WARNING | **NORMAL ❌ (FN)** | 전부 NORMAL |
| HY OAS 6일 stale + B | CREDIT 결손 표시 | EARLY_WARNING, **CREDIT=NORMAL** (proxy가 은폐) | — |
| H.10 두 시리즈 10일 stale + USDJPY −8% | FX 감지 | FX=UNKNOWN, NORMAL | — |
| C 장 종료 후(비율 null) | 유지 | evaluator EARLY_WARNING, persister `holdStage`로 STRONG 유지 ✅ | EQ=UNKNOWN |

## §11 장애 테스트

| 장애 | 결과 | 근거 |
|---|---|---|
| 외부 API timeout | 사용자·루프 단위 격리, 전체 생존 | code-read (`runCycle` try/catch, broker 예외→empty) |
| FRED 불가 | FRED 시리즈 사라짐 → 축 UNKNOWN, 포트폴리오 계속 | code-read. 단 **알림 없음** |
| price feed 불가 | quote/candle null → watchlist unknownFields, 이전 상태 유지 | `test_missing_watchlist_inputs_keep_previous_state...`, `returnsUnknownRatioPointsWhenSourceObservationIsStale` |
| PostgreSQL 일시 장애 | 사이클 예외 → WARN, 다음 주기 재시도. failure state 없음 | code-read, 미테스트 |
| Telegram 불가 | 상태·outbox·delivery row DB 보존, 1→60분 backoff 무한 재시도 | code-read (`TelegramNotificationDeliveryProcessor`), 전달 프로세서 전용 테스트 없음 |
| malformed 응답/요청 | FastAPI 422 (unknown field·NaN·naive ts 실측), Java `requireResponse`가 계약 불일치 거부 | 실측 + `rejectsPartialPositionResponseBeforePersistingAnyState`. 단 **422가 영구 반복돼도 무음** |
| duplicate event | 재알림 없음 | `rejectsDuplicateSourceEventForTheSameScope` |

## §13 운영 replay (evaluator 실제 + persister 알림 게이트 **복제본**, 보유 8종목)

| t | 입력 변화 | market | 시장 알림 | 포지션 알림 | 기대 부합 |
|---|---|---|---|---|---|
| t0 | 평온 | NORMAL | – | 0 | ✅ |
| t1 | 실질금리만 급등 | NORMAL | – | 0 | ✅ |
| t2 | 주가 조정만(RSP/SPY −3.5%) | NORMAL | – | 0 | ✅ (vuln 비악화) |
| t3 | 금리+breadth | EARLY_WARNING | ✅ | **8** | ⚠ 과다 |
| t4 | 동일 입력 반복 | EARLY_WARNING | 없음 | 0 | ✅ dedup |
| t5 | Credit 악화 | RISK_TRANSITION | ✅ | 0 | ✅ |
| t6 | Funding 쇼크 | RISK_TRANSITION | 없음 | 0 | ❌ P0 미도달 |
| t7 | broad deleveraging | STRONG_RISK_OFF | ✅ | 0 | ✅ |
| t8 | 회복 | NORMAL | 없음(하향 무알림) | 0 | ⚠ 회복 통지 없음 |
| t9 | A 재발 | EARLY_WARNING | ✅ | 8 | ⚠ cooldown 없음 |
| t10 | 평온 | NORMAL | – | 0 | |
| t11 | A 재발 | EARLY_WARNING | ✅ | 8 | ❌ oscillation FP |

Watchlist: 가격 99.8–100.2 왕복 8사이클(≈2시간) → 상태 변경·알림 7회.

## §15 확장성

| 규모 | 평가 |
|---|---|
| holdings 10/50 | 포트폴리오는 스냅샷 1회 읽기로 OK. `positionContext` 종목별 쿼리(N+1 DB) — 50까지 무해. 시장 상승 시 알림 N+1건이 실질 문제 |
| watchlist 100 | 300 broker call 순차/사이클, 단일 스케줄러 스레드 점유 → 다른 잡 지연 |
| watchlist 500 | 1,500 call/15분, SPY 중복 조회 500회, rate limit 대응 없음 → 사이클이 간격 초과 가능. **구조적 확장 불가** |

---

## G. 최종 판정

```text
1. 현재 시스템이 잘하는 것: 데이터 시점(asOf/collectedAt/source)을 point 단위로 들고 다니며 UNKNOWN을 0으로 바꾸지 않고, 동일 상태·동일 filing 재알림을 DB 제약으로 막으며, 상태 전이를 append-only 이력과 원자적 outbox로 남기고, LLM·주문 경로와 완전히 분리돼 있다. 금리 단독·Vulnerability 단독으로 Risk-off를 내지 않는다.
2. 현재 시스템이 놓칠 가능성이 가장 큰 것: 자기 자신의 고장(루프 정지·데이터 stale·evaluator 거부)과, 신용이 뒤따르지 않는 급락(지수 전반 폭락·엔캐리 청산), 그리고 섹터 집중·증자(ATM/S-3) 같은 포트폴리오 고유 위험.
3. 실제 돈을 맡기기 전에 반드시 고칠 것: (a) 모니터링 heartbeat + 데이터 freshness DEGRADED 알림, (b) sector/factor 한도·USD/KRW 환산·invalidation 입력을 운영 경로에 연결, (c) 스케줄러 스레드 분리, (d) 분기말 SOFR FP·FX/절대 drawdown FN 규칙 수정과 hysteresis/cooldown·포트폴리오 알림 집계.
4. 수정 후 목표 수준까지 남은 거리: P0 4건 해결 시 “Usable”(개인 보조 감시) 도달, 약 2–3주 규모. “Reliable”에는 breadth/MOVE/VIX 공급자, 이벤트 materiality(8-K Item), E2E·장애 테스트, 수주간 스테이징 실측 로그가 추가로 필요.
```

**원했던 Investment OS(서버 24시간 감시·계산·이상탐지, 중요한 변화만 알림, ChatGPT는 고수준 판단)와의 일치도: 약 40%.**

근거: 역할 경계(서버=결정론 규칙, LLM 없음, 주문 없음)와 상태·dedup 인프라는 목표와 거의 일치(구조 기여 ~70%). 그러나 “24시간 감시”는 장중 한정 가격·장외 이벤트 지연·무음 장애로, “중요한 변화만”은 oscillation·ATTENTION 폭주·분기말 FP로, “이상탐지”는 Shock/Buffer 미사용·P0 도달 불가·포트폴리오 경로 비활성으로 크게 깎인다.

---

### 미검증 항목 (운영 접근 필요)
- 스테이징 `monitoring_evaluation_cursors.evaluated_at`, `monitoring_current_states` 실데이터 — 루프 실제 가동 여부.
- Toss 계좌 `marketValueAmounts`에 KRW 키 존재 여부 (P0-2 weight null 확정용).
- Toss API rate limit 수치.
