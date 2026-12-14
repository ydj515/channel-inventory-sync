# 작업 01 기록: 스키마와 테스트 기반

[작업 01](../../tasks/01-schema-and-fixtures.md)의 기록입니다. 이 작업에는 시나리오 테스트가 없어 진행 절차의 1, 2단계를 건너뛰었습니다.

## 요약

| 항목 | 내용 |
| --- | --- |
| 완료 조건 | Flyway V1 적용, 스키마 검증 테스트(예약 키 유니크, 재고 원장 유일성, `CHECK (sold >= 0)`과 `sold <= total` 제약 없음), 테스트 픽스처와 동시 요청 도구, `mise run verify` 통과 |
| 테스트 커밋 | 없음. 01은 `(의도된 실패)` 커밋이 없는 작업 |
| 구현 커밋 | `5b0bf0e` (스키마와 테스트 기반), `8a659b6` (1회차 리뷰 지적 반영), `e32c907` (2회차 제안 반영), `a948ce1` (Codex 2회차 지적 반영), `7056ed8` (3회차 제안 반영), `2bb57c1` (Codex 3회차 지적 반영), `85c1feb` (4회차 제안 반영) |
| 최종 검증 | `mise run verify` 통과. 2026-12-13 01:25 KST, 테스트 46건에 실패 0건 |
| 실행 방식 | 직접 수행, 현재 작업 공간. 스키마, 픽스처, 검증 테스트가 서로 얽혀 있고 쓰는 쪽이 하나라서 나누지 않음. 리뷰어 두 명만 위임 |

## 작성자 승인

| 단계 | 승인 근거 (무엇을 확인했는지) |
| --- | --- |
| 테스트 승인 | 해당 없음 (1, 2단계 없음) |
| 구현 승인 | 리뷰 지적은 작성자가 세 리뷰의 1회차 지적을 모두, 이어서 Claude 리뷰어의 2회차 제안 2건, Codex의 2회차 지적 3건, Claude 리뷰어의 3회차 제안 2건, Codex의 3회차 지적 3건도 반영하라고 지시함. Codex 4회차 없이 마감하기로 작성자가 정함. Claude 리뷰어의 4회차 제안 3건도 반영을 지시함. 작업 브랜치는 PR을 열어 CI 통과를 확인한 뒤 작성자가 머지 커밋으로 합치기로 정함. DDL이 설계 문서의 데이터 모델 서술과 맞는지는 확인 대기. 2026-12-14 작성자가 확인함(사후 메모) |

## AI 제안과 판단

작업 파일에 정해지지 않아 AI가 정한 것입니다. 판단 칸은 작성자가 확인한 뒤 채웁니다.

| AI 제안의 핵심 | 판단 | 근거 | 검증 |
| --- | --- | --- | --- |
| `channel.code`를 기본키로 두고 `reservation.channel`이 참조. 채널 유형 값은 `PRE_RESERVE`, `NOTIFY` | 작성자 확인(2026-12-14) | 구현 규칙의 진입 SQL이 `channel` 컬럼에 채널 코드를 넣음 | 스키마 검증 테스트 |
| 오버부킹 표시(`overbooked`)와 감지 시각(`detected_at`)을 CHECK로 묶음 | 작성자 확인(2026-12-14) | 표시와 감지 시각이 따로 놀면 감지 지연을 계산할 수 없음. 아래 "계약 미정" 1번과 함께 정해야 함 | 스키마 검증 테스트 |
| 날짜별 차감 기록의 기본키를 (예약, 숙박일)로 두고, 차감 여부와 버전을 CHECK로 묶음 | 작성자 확인(2026-12-14) | 한 예약의 한 날짜에 기록이 둘이면 취소가 두 번 복구함 | 스키마 검증 테스트 |
| 스냅샷과 운영 알림을 `outbox_delivery` 한 테이블에 두고, 유형별 필수 컬럼을 CHECK로 구분. 성공 상태 이름은 `DELIVERED` | 작성자 확인(2026-12-14) | 구현 규칙 9가 운영 알림도 같은 Outbox로 발행한다고 정함 | 스키마 검증 테스트 |
| 테스트 풀 110(동시 요청 100 + 테스트용 10), 컨테이너 `max_connections` 200. 동시 요청 도구는 요청 수가 100을 넘거나 유휴 커넥션이 모자라면 시작하지 않음 | 작성자 확인(2026-12-14) | 풀이 요청 수보다 작으면 요청이 풀에서 줄을 서서 행 락 경합이 일어나지 않음 | 100건이 서로 다른 DB 세션을 같은 시점에 잡는 테스트 |
| 통합 테스트를 `@IntegrationTest` 하나로 묶어 컨텍스트를 공유 | 작성자 확인(2026-12-14) | 컨텍스트가 여럿이면 컨테이너와 풀이 그만큼 생겨 커넥션 한도를 넘음 | 테스트 로그의 컨텍스트 기동 1회 |

## 테스트 검토

- **경합 재현 조건**: 커넥션 풀 110, 한 번에 보낼 수 있는 요청 100건, 출발 래치(`CountDownLatch`), 격리 수준 READ COMMITTED(`SHOW transaction_isolation`으로 확인). 테스트 커넥션에는 `statement_timeout` 20초를 걸었습니다.
- **직접 만든 반례와 결과**: 작업 파일에는 반례 항목이 없습니다. 리뷰 지적을 반영한 뒤, 새로 넣은 테스트가 결함을 잡는지 AI가 아래 5가지를 한 번에 되돌려 `mise run test`로 확인했습니다. 커밋하지 않고 되돌렸으며, 되돌린 뒤의 diff가 이전과 같은지 해시로 확인했습니다. 작성자가 직접 확인한 반례는 아직 없습니다.

| 되돌린 것 | 실패한 테스트 | 실패 내용 |
| --- | --- | --- |
| 출발 래치 대기(`startGate.await()`) 제거 | `no request starts before every worker has reached the start gate` | 마지막 워커를 붙잡아 둔 동안 요청이 시작됨 |
| 종료 시 워커 대기(`awaitTermination`) 제거 | `timed-out run returns only after its blocked worker has ended` | 실행기가 반환한 뒤에도 락을 기다리는 세션 1개 |
| `created_at` 기본값을 `now()`로 | `outbox row is stamped when it is written, after the lock wait of its transaction` | 기록 시각이 락 해제 시각보다 앞섬 |
| FAILED의 재시도 시각 CHECK 제거 | `failed outbox row must carry the time of its next retry` | 재시도 시각 없는 FAILED 전이가 성공 |
| 스냅샷 유니크 인덱스를 일반 인덱스로 | `outbox keeps one snapshot row per target channel, inventory unit and version` | 같은 키의 두 번째 삽입이 성공 |

그 외 테스트는 모두 통과했고, 위 5건만 실패했습니다.

2회차 제안을 반영한 뒤에도 같은 방법으로 아래 2가지를 되돌려 확인했고, 해당 테스트 2건만 실패했습니다.

| 되돌린 것 | 실패한 테스트 | 실패 내용 |
| --- | --- | --- |
| 예약 상태 CHECK에 네 번째 값(`PENDING`) 추가 | `reservation status accepts only the three internal states` | 허용 값 집합이 4개 |
| `lockWaits()`가 차단 세션을 돌려주지 않게 함 | `started request is observed waiting for a row lock before the lock is released` | 대기 세션의 차단 세션 목록이 비어 있음 |

Codex 2회차 지적을 반영한 뒤에는 아래 3가지를 되돌렸고, 해당 테스트 5건만 실패했습니다.

| 되돌린 것 | 실패한 테스트 | 실패 내용 |
| --- | --- | --- |
| `received_at`에 `DEFAULT now()` 복원 | `reservation stores the receipt time it is given and has no default for it` | 수신 시각 없는 삽입이 성공 |
| `start()` 실패 시 워커 종료를 기다리지 않게 함 | `interrupted start stops the workers that already wait at the start gate`, `start that fails while creating workers stops the workers it already created` | 출발 게이트의 워커가 WAITING으로 남음 |
| `lockWaits()`가 실행 중 SQL을 돌려주지 않게 함 | `LockWaitProbeIntegrationTest`의 2건 | 대기 세션의 SQL이 비어 있음 |

3회차 제안을 반영한 뒤에는 합산 검사를 호출 하나의 작업 수만 보도록 되돌렸고, `refuses an overlapping run when both runs together exceed what the pool can serve` 1건만 실패했습니다(용량을 넘는 두 번째 실행이 받아들여짐). S3-1은 단정의 메시지만 바꾼 것이라 반례가 없습니다.

Codex 3회차 지적을 반영한 뒤에는 두 가지로 확인했습니다. 두 경우 모두 아래 테스트만 실패했습니다.

| 되돌린 것 | 실패한 테스트 | 실패 내용 |
| --- | --- | --- |
| 실행 도구를 반영 전(`6031cf0`)으로 되돌리고 새 테스트를 실행 | `refuses to start while the pool is not filled to its configured size`, `capacity returns when the workers end even if closing the run was interrupted` | 커넥션 1개뿐인 풀에서 출발함. 인터럽트된 종료 뒤 용량이 돌아오지 않아 100건 실행이 거절됨 |
| 종료 시 워커 대기(`awaitTermination`) 제거 | `timed-out run returns only after its blocked worker has ended` 외 2건 | 실행기가 반환한 뒤에도 락을 기다리는 세션 1개. 나머지 2건은 종료를 기다리지 않아 용량 반환이 늦어진 데 따른 실패 |

타임아웃 테스트는 1회차에도 같은 반례로 실패를 확인했지만, 그때는 워커가 락 대기에 들어간 뒤에 타임아웃이 났는지를 테스트가 보장하지 않았습니다. 지금은 락 대기를 먼저 확인하므로 스케줄 순서와 무관하게 실패합니다.

Codex가 든 반례(취소가 재고 행에서 기다림)는 되돌려 보는 대신 테스트로 남겼습니다. `request waiting on the inventory row has the same blockers but is reported with its update`가 두 번째 요청을 재고 UPDATE로 바꿔, 차단 세션은 키 대기와 같고 SQL만 다르다는 것을 확인합니다.

## diff 리뷰

1회차의 세 리뷰는 같은 커밋(`5b0bf0e`)을 서로의 결과를 보지 않고 따로 봤습니다. Codex 1회차는 `/codex:adversarial-review --base main`으로 작성자가 실행했습니다(`gpt-6.2-astra`, effort high). Codex의 최상위 지적이 high여서 반영 뒤 2회차를 돌렸습니다. Codex 2회차는 작성자의 지시로 AI가 같은 명령과 같은 초점 문구로 실행했고, 대상은 `29ef10a`까지의 브랜치 diff입니다. 2회차도 최상위 지적이 high여서 반영 뒤 Claude 리뷰어 3회차와 Codex 3회차(대상 `6031cf0`)를 돌렸습니다. Codex 3회차의 지적은 모두 medium이고 테스트 도구에 관한 것이어서, 작성자가 반영 뒤 Codex 4회차 없이 마감하기로 정했습니다. 반영분은 Claude 리뷰어 4회차(대상 `2bb57c1`)와 반례로 확인했습니다.

| 리뷰어 | 회차 | 판정 | 심각 / 중요 / 제안 | 검사 범위 | 검사 안 됨 |
| --- | --- | --- | --- | --- | --- |
| concurrency-reviewer | 1 | 통과 | 0 / 0 / 3 | main 1, test 11, diff 10개 파일 | 있음 (표 아래) |
| spec-reviewer | 1 | 통과 | 0 / 0 / 1 | main 1, test 11, diff 10개 파일, 대조한 시나리오 0개 | 있음 (표 아래) |
| Codex adversarial-review | 1 | needs-attention | 지적 4건 (high 1, medium 3) | 해당 없음 | 해당 없음 |
| concurrency-reviewer | 2 | 통과 | 0 / 0 / 1 | main 1, test 14, diff 13개 파일 | 1회차와 같음 |
| spec-reviewer | 2 | 통과 | 0 / 0 / 1 | main 1, test 14, diff 13개 파일, 대조한 시나리오 0개 | 1회차와 같음 |
| Codex adversarial-review | 2 | needs-attention | 지적 3건 (high 1, medium 2) | 해당 없음 | 해당 없음 |
| concurrency-reviewer | 3 | 통과 | 0 / 0 / 1 | main 1, test 15, diff 20개 파일 | 1회차와 같음 |
| spec-reviewer | 3 | 통과 | 0 / 0 / 1 | main 1, test 15, diff 20개 파일, 대조한 시나리오 0개 | 1회차와 같음. 작업 02~04의 수신 시각 문장은 구현이 없어 문서끼리만 대조 |
| Codex adversarial-review | 3 | needs-attention | 지적 3건 (medium 3) | 해당 없음 | 해당 없음 |
| concurrency-reviewer | 4 | 통과 | 0 / 0 / 2 | main 1, test 15, diff 20개 파일 | 1회차와 같음 |
| spec-reviewer | 4 | 통과 | 0 / 0 / 1 | main 1, test 15, diff 20개 파일, 대조한 시나리오 0개 | 1회차와 같음 |
| Codex adversarial-review | 4 | 생략 (작성자 결정) | | | |

2회차에서 두 리뷰어는 이전 지적 C1-1, C1-2, C1-3, S1-1을 모두 해소로 확인했습니다. Codex 2회차는 이전 지적의 해소 여부를 따로 밝히지 않았고, 테스트는 실행하지 않았습니다. 3회차(대상 `a948ce1`)에서 두 리뷰어는 C2-1, S2-1과 Codex 2회차의 지적 3건을 모두 해소로 확인했습니다. Codex 3회차도 이전 지적의 해소 여부는 따로 밝히지 않았고, 테스트는 실행하지 않았습니다. 4회차(대상 `2bb57c1`)에서 두 리뷰어는 C3-1, S3-1과 Codex 3회차의 지적 3건을 모두 해소로 확인했습니다.

1회차의 "검사 안 됨":

- **concurrency-reviewer**: 쓰기 경로 구현 파일이 0개여서 규칙 1의 진입 SQL과 대기 동작, 규칙 2, 3, 4의 갱신·거절 사유 코드, 규칙 6의 애플리케이션 DELETE, 규칙 7, 8, 9의 발행기 동작, 규칙 10의 쓰기 트랜잭션 격리 설정, 규칙 11, MySQL 전용 구문을 뺀 금지 사항을 대조하지 못함. 시나리오 동시성 테스트도 0건. 스키마와 도구로 대조한 것은 규칙 1의 충돌 대상 유니크 제약, 규칙 4의 날짜별 차감 기록과 버전 컬럼, 규칙 5, 규칙 6의 FK 삭제 동작, 규칙 9의 스키마 부분, 출발 게이트, 풀 크기, `Thread.sleep` 용도.
- **spec-reviewer**: 컨트롤러, 응답 DTO, 서비스가 0개여서 응답 항목 4개와 규칙 11, 상태 코드와 결과 매트릭스와 오류 코드 표, 시나리오 테스트 항목 4개, 내부 이벤트 계약의 페이로드 내용을 대조하지 못함. Outbox 컬럼이 계약 필드를 담을 수 있는지만 대조.
- **Codex**: 실제 생성·취소의 락 순서와 거절 롤백은 아직 판정할 수 없다고 밝힘. 테스트는 실행하지 않음.

지적별 판단입니다. 1회차의 8건, Claude 리뷰어 2회차의 2건, Codex 2회차의 3건 모두 작성자가 반영을 지시했습니다. 3회차에 새로 나온 제안 2건과 Codex 3회차의 3건도 작성자가 반영을 지시했습니다. 4회차에 새로 나온 제안 3건도 작성자가 반영을 지시했습니다. 제안이어서 반영 뒤 5회차 리뷰는 돌리지 않았습니다.

| ID | 리뷰어 | 지적 | 겹침 | 판단 | 근거 |
| --- | --- | --- | --- | --- | --- |
| C1-1 | concurrency-reviewer | 동시 요청 도구가 모든 작업이 끝나야 반환해, 잠금 대기로 순서를 정하는 시나리오(03 "거절과 취소의 동시 도착")를 표현하지 못함 | Codex(둘째 지적의 권고 일부) | 수용 | 출발 후 바로 반환하는 `start()`와 잠금 대기 세션을 세는 `LockWaitProbe` 추가. 03에서 쓰기 전에 01의 기록 시각 테스트가 먼저 사용 |
| C1-2 | concurrency-reviewer | 타임아웃 뒤 남은 작업의 종료를 기다리지 않아 다음 테스트의 데이터에 섞일 수 있음 | Codex(셋째 지적) | 수용 | 종료 시 워커가 끝날 때까지 대기. JDBC 락 대기는 인터럽트로 풀리지 않으므로 테스트 커넥션에 `statement_timeout` 20초 설정 |
| C1-3 | concurrency-reviewer | 스냅샷의 (대상 채널, 객실 타입, 숙박일, 버전) 인덱스가 유니크가 아님 | 단독 | 수용 | 규칙 4대로면 이 조합은 항상 유일함. 유니크 부분 인덱스로 변경 |
| S1-1 | spec-reviewer | 픽스처의 `available`(음수 가능)이 계약의 `available`(0 이상)과 이름이 같음 | 단독 | 수용 | `remaining`으로 변경 |
| | Codex | [high] 재시도 시각이 없는 FAILED 행은 발행기 조회 조건에 다시 잡히지 않음 | 단독 | 수용 | `CHECK (status <> 'FAILED' OR next_retry_at IS NOT NULL)` 추가 |
| | Codex | [medium] 100건 테스트의 배리어가 출발 래치 결함을 가림. 래치를 없애도 통과 | 단독 | 수용 | 마지막 워커를 붙잡은 동안 어떤 요청도 시작하지 않는지 보는 테스트를 따로 추가 |
| | Codex | [medium] 타임아웃 뒤에도 워커가 다음 테스트의 DB 상태를 바꿀 수 있음 | concurrency-reviewer(C1-2) | 수용 | C1-2와 같은 조치. 락을 쥔 채 실행기 제한을 넘기는 테스트 추가 |
| | Codex | [medium] `now()`는 트랜잭션 시작 시각이라, 재고 락을 기다려도 수신과 Outbox 기록의 차이가 0 | 단독 | 수용 | `outbox_delivery.created_at` 기본값을 `clock_timestamp()`로 변경. `received_at`은 수신 시각이므로 `now()` 유지. `detected_at`은 04에서 `clock_timestamp()`로 기록 |
| C2-1 | concurrency-reviewer | `LockWaitProbe`가 대기 세션 수만 세어, 어느 락에서 기다리는지는 검증하지 못함. 03의 "생성은 재고 행에서, 취소는 키 행에서 기다림"을 확인하려면 `pg_blocking_pids`가 필요 | 단독 | 수용 | 대기 세션마다 `pg_blocking_pids`를 돌려주는 `lockWaits()` 추가. 잠금 대기 테스트가 대기 세션이 락 보유 세션에 막혀 있는지 확인. 03의 "생성은 락 보유 세션에, 취소는 생성 세션에 막힘" 확인은 03의 테스트가 이 조회로 작성 |
| S2-1 | spec-reviewer | 예약 상태 테스트가 값 하나의 거절만 확인해, CHECK에 네 번째 상태가 추가돼도 통과 | 단독 | 수용 | `ck_reservation_status` 정의에서 허용 값 전체를 읽어 세 값과 비교 |
| | Codex (2회차) | [high] 재고 행에서 잘못 기다리는 취소도 차단 세션은 키 행 대기와 같아, 차단 세션만으로는 락 순서 위반을 구별하지 못함 | concurrency-reviewer(C2-1과 같은 영역. C2-1의 조치가 모자랐음) | 수용 | `lockWaits()`가 대기 세션의 실행 중 SQL을 함께 반환. 대기자가 둘인 테스트 2건으로 키 INSERT 대기와 재고 UPDATE 대기를 구분하는지 확인 |
| | Codex (2회차) | [medium] 출발 대기 중 호출 스레드가 인터럽트되거나 워커 생성이 실패하면 이미 만든 워커가 열리지 않는 게이트에 남음 | 단독 | 수용 | `start()`가 핸들을 반환하지 못하면 항상 워커를 종료하고 끝나기를 기다림. 인터럽트와 생성 실패 테스트 추가 |
| | Codex (2회차) | [medium] `received_at`의 기본값 `now()`는 트랜잭션 시작 시각이라 커넥션을 기다린 시간이 감지 지연에서 빠짐 | 단독 | 수용 | 기본값 제거. 요청 진입 시점에 잡아 진입 INSERT가 넣도록 작업 02, 03, 04에 반영. 구현 규칙 1의 진입 SQL은 컬럼 목록을 열어 두어 규칙 변경은 없음 |
| C3-1 | concurrency-reviewer | 겹쳐 실행되는 `start()` 호출의 작업 수 합계가 풀 용량을 넘어도 막지 못함. 용량 검사와 유휴 커넥션 검사가 호출 하나의 작업 수만 봄 | 단독 | 수용 | 닫히지 않은 실행의 작업 수를 합산해 `maxConcurrency`와 비교. 실행을 닫아 워커가 끝나면 용량을 돌려줌 |
| S3-1 | spec-reviewer | 기록 시각 테스트의 `received_at` 단정이 이제 테스트가 직접 넣은 값을 다시 읽을 뿐이라 스키마를 검증하지 않음 | 단독 | 수용 | 단정은 남기되 메시지를 "워커가 락 해제 전에 예약 행을 넣었다"는 전제 확인으로 바꿈. 수신 시각의 성질은 `reservation stores the receipt time it is given and has no default for it`가 검증 |
| | Codex (3회차) | [medium] 겹친 두 실행이 같은 유휴 커넥션을 중복으로 계산함. 풀이 덜 찬 상태면 일부 요청이 풀에서 기다림 | concurrency-reviewer(C3-1과 같은 영역. C3-1은 작업 수 합계만 막았음) | 수용 | 출발 전에 풀이 설정 크기까지 찼는지 확인. 덜 찬 풀을 거절하는 테스트와, 겹친 두 실행이 100개 커넥션을 동시에 보유하는 테스트 추가 |
| | Codex (3회차) | [medium] 타임아웃 테스트가 락 대기에 진입하지 않은 워커도 정상 종료로 판정함. 종료 대기를 빼도 통과할 수 있음 | 단독 | 수용 | `start()`로 핸들을 얻어 락 대기를 먼저 확인한 뒤 타임아웃과 종료를 단정 |
| | Codex (3회차) | [medium] `close()`의 종료 대기가 인터럽트되면 실행 용량이 영구히 차감됨 | 단독. C3-1 반영으로 생긴 결함 | 수용 | 용량 반환을 executor가 실제로 종료되는 시점(`terminated()`)으로 옮김. 인터럽트된 종료 뒤 워커가 끝나면 용량이 돌아오는지 보는 테스트 추가 |
| C4-1 | concurrency-reviewer | 타임아웃 테스트의 1초 제한이 풀 채움 대기까지 포함함. 이 테스트가 JVM의 첫 실행이면 풀이 1초 안에 차지 않아 다른 이유로 실패할 수 있음(리뷰어 추정, 실행해 확인하지 않음) | 단독. Codex 3회차 반영으로 생긴 문제 | 수용 | 풀 채움 대기에 별도 제한 시간(기본 30초)을 두고, 실행 제한 시간은 풀이 찬 뒤부터 셈. 이 경우를 재현하는 테스트는 없음. 새 JVM에서 그 테스트만 실행해야 재현되는데 허용된 명령으로는 테스트 하나만 돌릴 수 없음 |
| C4-2 | concurrency-reviewer | 합산 검사가 실행 도구 인스턴스별이라, 같은 풀을 쓰는 다른 인스턴스의 열린 실행은 세지 않음. 지금 깨지는 테스트는 없음 | 단독 | 수정 | 코드는 그대로 두고, 겹치는 실행은 같은 인스턴스로 시작해야 한다는 점을 클래스 문서 주석에 적음. 지금 두 인스턴스를 겹쳐 쓰는 테스트가 없음. 02 이후에 생기면 열린 작업 수를 풀 단위로 공유 |
| S4-1 | spec-reviewer | 풀 미충전 거절 테스트가 예외 타입만 확인해, 같은 타입을 던지는 다른 실패 경로와 구분되지 않음 | 단독 | 수용 | 예외 메시지가 풀 상태 문구(`of 12 connections`)를 담는지 확인 |

1회차 기준으로 Codex 단독 지적은 3건, Claude 리뷰어 단독 지적은 2건입니다. 2회차에서는 Codex 단독 2건, Claude 리뷰어 단독 1건(S2-1)이고, 잠금 대기 구분은 양쪽이 같은 영역을 짚었습니다. 3회차에서는 Codex 단독 2건, Claude 리뷰어 단독 1건(S3-1)이고, 겹친 실행의 풀 용량은 양쪽이 같은 영역을 짚었습니다. 두 번 모두 Claude 리뷰어의 제안을 반영한 조치가 모자라거나 새 결함을 만든 것을 Codex가 다음 회차에 찾았습니다. 리뷰어 전환 조건은 작업 02~03의 결과로 판단하므로 이 수치는 참고용입니다.

spec-reviewer의 "계약 미정"은 지적이 아니라 문서 결정이 필요한 항목이며, 작성자 판단을 기다립니다. 1, 2번은 1회차부터 이월된 것이고 3, 4번은 3회차에 새로 나왔습니다. 4회차에서도 4건이 그대로 이월됐습니다.

1. `INVENTORY_NOT_OPEN`만 감지된 통보형 예약에 오버부킹 표시를 세우는지 정해지지 않았습니다. 규칙 4는 잔여가 0보다 작을 때의 표시만 말합니다. 지금 스키마는 표시와 `detected_at`을 묶어 두므로, 표시하지 않기로 하면 그 예약의 감지 시각을 `reservation`에 남길 수 없습니다. 작업 04 전에 정해야 합니다.
2. `channelReservationId`의 최대 길이가 계약에 없습니다. 스키마는 `VARCHAR(100)`이라 초과 입력의 응답을 02 전에 정해야 합니다.
3. 수신 시각은 애플리케이션 시계로, 감지 시각은 DB의 `clock_timestamp()`로 기록하게 되어 감지 지연에 두 시계의 차이가 섞입니다. 어느 시계를 기준으로 하는지, 차이가 음수일 때 어떻게 하는지가 문서에 없습니다. 04나 07에서 `detected_at >= received_at`을 단정하기 전에 정해야 합니다.
4. 감지 시각이 `reservation.detected_at`, 알림 페이로드의 `detectedAt`, `OVERBOOKING_DETECTED` 전달 행의 `created_at` 세 곳에 있는데, 지표의 원천이 어느 것인지와 세 값이 같아야 하는지가 문서에 없습니다.

## 의사결정 기록에 옮긴 결정

[의사결정 기록](design-conversation-log.md) "5. 구현"에 아래 5행을 추가했습니다.

- `01 동시성 테스트의 커넥션 풀 크기와 요청 수`
- `01 Outbox 전달 행의 DB 방어선`
- `01 지표용 시각의 기준`
- `01 Codex 재리뷰를 멈춘 기준`
- `작업 브랜치를 합치는 방식`

## 문서 역반영

DB가 문서의 전제와 다르게 동작한 일은 없었습니다. 리뷰 반영으로 작업 문서 3개를 고쳤습니다.

- [작업 02](../../tasks/02-entry-and-idempotency.md): 수신 시각을 요청 진입 시점에 잡아 진입 INSERT에 넣는다는 범위 항목 추가
- [작업 03](../../tasks/03-pre-reserve-deduction.md): 데드락 재시도가 처음 잡은 수신 시각을 그대로 넘긴다는 항목 추가
- [작업 04](../../tasks/04-notify-detection.md): 수신 시각 기록을 02로 옮기고, 감지 시각은 `clock_timestamp()`로 기록한다고 명시
- [작업 절차](../../tasks/README.md) 5단계: 작업 브랜치를 PR로 올려 CI 통과를 확인한 뒤 머지 커밋으로 합친다고 변경

## 마주한 문제와 대응

| 문제 | 어떻게 드러났는지 | 대응 | 남은 영향 |
| --- | --- | --- | --- |
| AI가 Claude 리뷰 지적을 Codex 리뷰보다 먼저 반영하자고 제안함 | 작성자가 순서를 되물음 | 세 리뷰가 같은 커밋을 보도록 Codex를 먼저 받고 한 커밋으로 반영 | 02부터도 세 리뷰를 같은 커밋에 받은 뒤 반영 |
| 풀이 다 채워지기 전에 테스트가 시작됨 (추정) | 100건 동시 테스트 하나만 4초가 걸림. 원인은 측정하지 않음 | 동시 요청 도구가 유휴 커넥션 수를 확인한 뒤 출발시킴 | 첫 동시성 테스트가 수 초 더 걸릴 수 있음 |
| `JdbcClient`의 `list()`가 nullable 원소 타입을 반환해 컴파일 실패 | `mise run lint`의 컴파일 단계 | NOT NULL 컬럼 조회에 `filterNotNull()` 사용 | 02부터 조회 코드에서 같은 처리가 필요 |
| AI가 `received_at`은 수신 시각이라며 `now()`를 유지함. 트랜잭션 시작 전에 커넥션을 기다린 시간을 고려하지 않음 | Codex 2회차 | 기본값을 없애고 애플리케이션이 진입 시각을 넣게 함 | 02의 진입 INSERT가 `received_at`을 넣지 않으면 NOT NULL 위반으로 실패 |
| C2-1을 반영하며 차단 세션만 조회하게 함. 같은 행의 두 번째 대기자도 앞선 대기자에게 막힌다는 점을 확인하지 않음 | Codex 2회차. 같은 영역의 지적이 두 번 연속 나와 멈추고 작성자에게 보고 | 실행 중 SQL을 함께 조회하고, 대기자가 둘인 경우를 테스트로 고정 | 03의 락 순서 테스트는 차단 세션과 SQL을 함께 확인해야 함 |
| C3-1을 반영하며 용량 반환을 `close()`의 종료 대기 뒤에 둠. 그 대기가 인터럽트되면 용량이 돌아오지 않음 | Codex 3회차 | 반환 시점을 executor의 실제 종료로 옮김 | 없음 |
| 1회차에 넣은 타임아웃 테스트가 워커의 락 대기를 확인하지 않고 타임아웃만 단정함. 반례 확인 때는 실패했지만 스케줄 순서에 따라 통과할 수 있었음 | Codex 3회차 | 락 대기를 `LockWaitProbe`로 먼저 확인한 뒤 단정 | 02 이후의 동시성 테스트도 "대기에 들어갔다"를 확인한 뒤에 결과를 단정해야 함 |
| Codex 3회차를 반영하며 풀 채움 대기를 실행 제한 시간 안에 둠. 제한이 1초인 테스트가 JVM의 첫 실행이면 풀 채움 때문에 실패할 수 있음 (리뷰어 추정, 재현하지 않음) | concurrency-reviewer 4회차 | 풀 채움 대기를 실행 제한 시간과 분리 | 없음 |
| 커밋된 V1을 리뷰 반영으로 다시 고침 | 지적 3건이 스키마 변경 | V1이 main에 없으므로 V2를 만들지 않고 V1을 고침 | 이전 V1을 적용한 로컬 DB가 있으면 Flyway 체크섬이 맞지 않아 DB를 다시 만들어야 함. main에 합친 뒤에는 V1을 고치지 않음 |
