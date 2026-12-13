# 0001. 예약 키 선삽입과 기존 행 잠금으로 시작하는 진입 패턴

- **상태**: 채택
- **규칙**: [구현 규칙](../implementation-rules.md) 1(진입 패턴), 2(진입 분기와 판정 순서), 6(삭제 금지)

## 맥락

채널은 같은 예약을 타임아웃 뒤 다시 보내고(at-least-once), 같은 요청이 동시에 두 번 오기도 합니다. 사전 확보형 채널은 응답을 못 받으면 생성 대신 취소를 보낼 수 있어, 취소가 생성보다 먼저 도착합니다. 생성과 취소가 각각 "키가 있는지 조회한 뒤 쓰기"를 하면 두 요청이 모두 "없음"을 보고 함께 진행합니다.

## 결정

- 생성과 취소 모두 (채널, 채널 예약번호) 키 행을 `INSERT ... ON CONFLICT DO NOTHING`으로 먼저 넣습니다. 1행이면 새 키, 0행이면 같은 트랜잭션에서 기존 행을 `FOR UPDATE`로 잠급니다.
- 0행 경로에서는 상태를 해시보다 먼저 봅니다. 취소된 키면 해시 비교 없이 ALREADY\_CANCELLED, CONFIRMED면 해시가 같을 때 저장된 결과, 다를 때 409입니다.
- 먼저 온 취소는 별도 테이블이 아니라 같은 키 공간에 `CANCELLED_BEFORE_CREATE` 행으로 남깁니다.
- 예약 행은 물리 삭제하지 않습니다. 0행을 받은 요청이 `FOR UPDATE`로 반드시 행을 찾는다는 보장이 이 전제에 기댑니다.

## 검토한 대안

| 대안 | 버린 이유 |
| --- | --- |
| 일반 INSERT 후 유니크 위반(23505) catch | PostgreSQL은 위반 순간 트랜잭션을 aborted(25P02)로 만들어 같은 트랜잭션에서 기존 행을 다시 읽을 수 없고, Spring은 rollback-only로 표시함. 동시 중복이 500이 됨 |
| 조회 후 삽입 | 두 요청이 모두 "없음"을 보고 둘 다 차감함 |
| 선도착 취소를 별도 tombstone 테이블에 기록 | 생성과 취소가 서로 다른 키 공간을 보므로, 동시에 도착하면 서로를 보지 못하고 둘 다 성공함 |
| 해시를 상태보다 먼저 비교 | 선도착 취소 행은 해시가 없어 늦게 온 생성이 409로 오판됨 |

## 지키는 장치

- DB: `reservation`의 (`channel`, `channel_reservation_id`) 유니크 제약. 진입 패턴의 충돌 대상입니다.
- 테스트: `ReservationIdempotencyIntegrationTest`의 "순차 재전송 멱등성", "동시 중복 멱등성", "페이로드 불일치", "채널 간 같은 예약번호". `ReservationCancellationIntegrationTest`의 "취소 선도착", "취소 후 늦은 중복 생성", "중복 취소", "생성·취소 동시 도착"
- 반례: 일반 INSERT 후 catch를 넣으면 "동시 중복 멱등성" 등 3건이 500으로 실패합니다. 취소에서 채널 조건을 빼는 반례는 마무리 반례 테스트에서 테스트를 보강해 세 변형(조건만 제거, 가장 먼저 만든 행, 가장 나중에 만든 행) 모두 실패하게 했습니다.
- 부하: L3(중복 재전송 혼합)에서 확정 응답 키와 DB 확정 키가 양방향으로 같고, 같은 키의 결과 불일치가 0건([실측](../load-test.md)).

## 전환 조건

- 네이티브 SQL을 쓸 수 없는 환경: `DataIntegrityViolationException`을 트랜잭션 경계 밖에서 잡아 새 트랜잭션으로 다시 조회합니다(규칙의 전환 조건).
- MySQL: `INSERT ... ON DUPLICATE KEY UPDATE id = id`와 `useAffectedRows=true`로 삽입과 중복을 구분합니다. `INSERT IGNORE`는 중복 외 오류도 경고로 낮추므로 쓰지 않습니다([설계 문서](../design.md) 한계 표).
- 보관 정책이 필요해지면 삭제 대신 별도 아카이브로 옮기되 키 공간은 유지합니다.

## 출처

- 설계 리뷰 [1차](../ai-usage/reviews/design-review-1.md)(취소 선도착 재정의, 같은 키 공간), [2차](../ai-usage/reviews/design-review-2.md)(ON CONFLICT, 상태 먼저), [3차](../ai-usage/reviews/design-review-3.md)(삭제 금지), [4차](../ai-usage/reviews/design-review-4.md)(취소의 기존 행 분기)
- [구현 착수 전 Codex 리뷰](../ai-usage/reviews/pre-implementation-codex-review.md): 선행 삽입의 커밋(0행)과 롤백(1행) 구분
- 작업 기록 [02](../ai-usage/task-02.md)
