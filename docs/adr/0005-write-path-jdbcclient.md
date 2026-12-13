# 0005. 쓰기 경로의 JdbcClient 통일

- **상태**: 채택
- **규칙**: [구현 규칙](../implementation-rules.md) 8(쓰기 경로 기술)

## 맥락

진입 패턴(`ON CONFLICT DO NOTHING`, `FOR UPDATE`), 조건부 UPDATE의 `RETURNING`, 부분 유니크 인덱스를 쓰는 Outbox는 모두 SQL 문장 자체가 정합성을 지킵니다. 쓰기 경로에 ORM을 섞으면 SQL로 바꾼 행과 영속성 컨텍스트의 1차 캐시가 어긋나고, 쓰기 시점이 flush에 맡겨져 [0002](0002-lock-order-and-deadlock-retry.md)의 락 순서를 코드가 정하지 못합니다.

## 결정

- 진입, 재고 갱신, Outbox 기록은 Spring `JdbcClient`로 씁니다. 문장 하나가 곧 잠금 하나이고, 실행 순서가 코드 순서입니다.
- 조회와 관리 API는 JPA를 써도 된다고 열어 두었지만, 구현에서는 조회(작업 06의 운영 화면과 조회 API)도 `JdbcClient`로 썼습니다. 의존성에 JPA가 없습니다.

## 검토한 대안

| 대안 | 버린 이유 |
| --- | --- |
| 쓰기 경로에 JPA | 1차 캐시와 DB 상태의 불일치, flush 시점에 따라 바뀌는 쓰기 순서. `ON CONFLICT`, `RETURNING`은 어차피 네이티브 쿼리가 필요함 |
| 쓰기는 JdbcClient, 조회는 JPA | 허용했지만 조회가 집계와 JSON 페이로드 해석이라 엔티티 매핑의 이점이 없어 쓰지 않음 |

## 지키는 장치

- 빌드: `build.gradle.kts`에 JPA 의존성이 없습니다.
- 정적 검사: Konsist `ArchitectureKonsistTest`가 `@Transactional`마다 READ COMMITTED 선언을 요구하고, 계층 의존 방향(presentation, application, domain, infrastructure)을 검사합니다.

## 전환 조건

- 네이티브 SQL을 쓸 수 없는 환경이면 [0001](0001-entry-pattern.md)의 전환 조건을 따릅니다. 불변 규칙을 바꾸는 일이라 작성자 승인이 필요합니다.

## 출처

- [3차 설계 리뷰](../ai-usage/reviews/design-review-3.md): 쓰기 경로를 JdbcClient로 통일
- 작업 기록 [01](../ai-usage/task-01.md), [06](../ai-usage/task-06.md)
