# 3차 설계 리뷰

README 초안에 대한 3차 리뷰입니다. 원문은 작성자가 받은 그대로 옮겼고 편집하지 않았습니다. 원문 속 행 번호는 당시 README 초안 기준이라 지금 README와 맞지 않습니다. 전체 목록은 [설계 리뷰 원문과 판단](../design-reviews.md)에 있습니다.

## 판단

| 지적 | 판단 | 근거 |
| --- | --- | --- |
| SOLD\_OUT과 INVENTORY\_NOT\_OPEN 구분 | 수용 | 거절 경로에서만 EXISTS 조회 |
| 최신 버전의 FAILED가 대체되지 않음 | 수용, 보완 | 수동 재처리보다 긴 간격 자동 재시도를 우선 |
| 진입 분기 서술 | 수용 | 규칙 2에 반영 |
| MySQL JDBC 반환값 | 수용, 대안 조정 | INSERT IGNORE는 중복 외 오류도 경고로 낮춰 useAffectedRows=true로 대체 |
| 물리 삭제 금지 전제 | 수용 | 규칙으로 명시 |
| id > last\_id 커서의 누락 위험 | 수용 | 금지 규칙으로 명시 |
| 쓰기 경로를 JdbcClient로 통일 | 수용 | 1차 캐시와 DB 불일치 방지 |

## 원문

```text
결론부터 말씀드리면, README 초안 (2)는 핵심 설계(진입 패턴, 락 순서, 상태 머신, 롤백 규칙, 버전 스냅샷 Outbox)의 논리적 구멍이 사실상 모두 닫혀 구현에 바로 착수해도 되는 수준입니다. 아래 2건의 작은 빈틈만 반영하고 문서 리뷰를 마무리하세요.

권장: 아래 2건의 작은 빈틈만 반영한 뒤 문서 리뷰를 종료하고 즉시 구현(DDL·핵심 로직·통합 테스트)으로 전환
이유:
  1. 동시성·멱등성·순서 역전·Outbox의 구조적 모순이 모두 해소되어 문서 단계의 한계 효용이 낮아짐
  2. 커넥션 풀 경합, JPA/JDBC 영속성 동기화, 롤백 경계 같은 나머지 리스크는 실제 Testcontainers 실행으로만 검증 가능
트레이드오프: README의 기술 스택·DDL·API 계약·실행 명령 섹션은 구현을 진행하면서 채워야 함
전환 조건: 과제 안내서에서 MySQL 강제 또는 사후 통보형 웹훅 전용 조건이 새로 확인되면 구현 전에 문서를 재수정
가정: 현재 문서의 전제(PostgreSQL + 동기 수락/거절 모델)가 최종 구현 환경과 일치한다고 가정

1. 반영하면 좋은 작은 빈틈 (2건)

1. UPDATE 0행 반환 시 SOLD_OUT과 INVENTORY_NOT_OPEN 구분 누락 (143-149행) 및 테스트 누락 (69-85행)
   * 조건부 UPDATE ... AND sold < total이 0행을 반환할 때, 행이 없어 실패한 것(INVENTORY_NOT_OPEN)인지 매진(SOLD_OUT)인지 해당 쿼리만으로는 구분되지 않습니다.
   * 보완: 0행 반환(거절 경로)일 때만 해당 (room_type_id, stay_date)의 EXISTS를 1회 조회해 사유를 분기하면 정상 경로의 쿼리 수를 늘리지 않고 구분할 수 있습니다. 성공 기준 표에도 미개방 날짜 거절(INVENTORY_NOT_OPEN) 1건을 추가하면 선언한 3개 거절 사유가 전부 테스트로 검증됩니다.
2. Outbox FAILED 대체 조건의 경계 (130행)
   * "같은 키에 더 높은 버전이 발행되면 낡은 실패 건은 대체되므로, FAILED는 관측용 기록이다"라고 적혀 있지만, 해당 날짜의 마지막(최신) 버전 이벤트가 FAILED가 되고 이후 추가 예약·취소가 없으면 대체되지 않고 대사 배치 전까지 채널 불일치가 남습니다.
   * 보완: "후속 변경이 없는 최신 버전의 FAILED는 대사 배치 또는 수동 재처리로 복구한다"는 단서 한 줄만 덧붙이면 논리적 허점이 사라집니다.

2. 구현 시 참고할 세부 정확성 메모 (2건, 문서 수정은 선택)

* 진입 분기와 판정 순서 구분 (125행): ON CONFLICT DO NOTHING이 1행을 삽입한 경로(신규 예약 -> 바로 재고 차감)와 0행을 반환한 경로(기존 행 FOR UPDATE -> 상태 검사 -> CONFIRMED면 해시 검사 -> 기존 결과 반환 또는 409)가 코드에서는 분기됩니다.
* MySQL 확장 메모의 JDBC 반환값 (165행): MySQL JDBC 기본 설정(useAffectedRows=false)에서는 변경 없는 ON DUPLICATE KEY UPDATE도 반환값이 1이라 신규 삽입(1)과 구분되지 않습니다. 실제로 MySQL로 전환할 때는 INSERT IGNORE(중복 시 0) 또는 useAffectedRows=true 설정이 필요합니다.

3. 주의사항

* 제약: ON CONFLICT DO NOTHING 이후 SELECT ... FOR UPDATE가 항상 행을 찾는다는 보장은 reservation 테이블에서 물리 삭제(DELETE)를 하지 않는다는 전제 위에서만 성립합니다.
* 위험: Outbox 폴러(130행) 구현 시 WHERE status = 'PENDING' ORDER BY id 대신 id > last_id 커서 방식으로 최적화하면, 먼저 id를 발급받은 트랜잭션이 늦게 커밋될 때 해당 이벤트가 영구 누락됩니다.
* 예외: JPA와 네이티브 SQL(ON CONFLICT DO NOTHING, UPDATE ... RETURNING)을 같은 트랜잭션에서 혼용하면 1차 캐시와 DB 상태가 어긋날 수 있으므로, 쓰기 핵심 경로는 JdbcClient/JdbcTemplate으로 통일하는 편이 안전합니다.
```
