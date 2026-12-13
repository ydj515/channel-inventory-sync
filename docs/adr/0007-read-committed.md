# 0007. 쓰기 경로의 READ COMMITTED

- **상태**: 채택
- **규칙**: [구현 규칙](../implementation-rules.md) 10(격리 수준)

## 맥락

정합성은 격리 수준이 아니라 행 잠금과 조건부 UPDATE가 지킵니다([0001](0001-entry-pattern.md), [0003](0003-inventory-ledger-update.md)). 격리 수준은 이 장치들이 잠금을 기다린 뒤 어떤 행을 보느냐를 정합니다.

## 결정

- 쓰기 트랜잭션은 PostgreSQL READ COMMITTED로 실행하고, 데이터베이스 기본값에 맡기지 않고 `@Transactional`에 명시합니다.
- READ COMMITTED에서 조건부 UPDATE는 잠금을 기다린 뒤 최신 커밋 행으로 조건을 다시 평가하고, `ON CONFLICT`로 기다린 요청은 커밋된 기존 행을 `FOR UPDATE`로 읽습니다.

## 검토한 대안

| 대안 | 버린 이유 |
| --- | --- |
| REPEATABLE READ | 같은 행을 동시에 갱신하면 직렬화 오류(40001)가 나서 재시도가 필요함. 커밋되지 않은 키를 기다린 요청이 기다린 뒤 커밋된 행을 읽지 못함 |
| SERIALIZABLE | 같은 이유에 더해 실패율이 부하에 따라 늘어남 |
| 데이터베이스 기본값에 맡김 | 운영 DB 설정이 바뀌면 규칙이 조용히 깨짐 |

## 지키는 장치

- 정적 검사: Konsist `ArchitectureKonsistTest`의 "transactions declare READ COMMITTED instead of relying on the database default"
- 테스트: 동시성 테스트 전체가 READ COMMITTED에서 경합을 재현합니다. 출발 래치와 잠금 대기 확인으로 요청이 실제로 겹쳤는지 봅니다.
- 부하: L1B에서 잠금 대기 최대 29일 때 확정 100건, 5xx 0건([실측](../load-test.md))

## 전환 조건

- MySQL로 옮기면 REPEATABLE READ의 next-key lock이 데드락 면적을 넓히므로 READ COMMITTED 전환을 검토합니다([설계 문서](../design.md) 한계 표).

## 출처

- [1차 설계 리뷰](../ai-usage/reviews/design-review-1.md): PostgreSQL READ COMMITTED
- [설계 문서](../design.md) 도메인 가정 "저장소·격리 수준"
- 작업 기록 [02](../ai-usage/task-02.md)
