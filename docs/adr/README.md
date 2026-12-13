# 결정 기록 (ADR)

[구현 규칙](../implementation-rules.md) 11개의 결정 근거를 결정 단위로 나눈 문서입니다. 규칙 문서는 무엇을 지키는지를, 이 문서들은 왜 그렇게 정했는지와 무엇이 그것을 지키는지를 적습니다. 규칙 문장과 ADR이 다르면 규칙 문서가 정본입니다.

| ADR | 결정 | 규칙 |
| --- | --- | --- |
| [0001](0001-entry-pattern.md) | 예약 키 선삽입과 기존 행 잠금으로 시작하는 진입 패턴 | 1, 2, 6 |
| [0002](0002-lock-order-and-deadlock-retry.md) | 날짜 오름차순 1박씩의 락 순서와 경계 밖 데드락 재시도 | 3 |
| [0003](0003-inventory-ledger-update.md) | 조건부 UPDATE와 RETURNING으로 갱신하는 재고 원장, 통보형의 조건 없는 차감 | 4, 5 |
| [0004](0004-rejection-rollback.md) | 재고 기반 거절의 롤백과 경계 밖 응답 변환 | 7 |
| [0005](0005-write-path-jdbcclient.md) | 쓰기 경로의 JdbcClient 통일 | 8 |
| [0006](0006-outbox-publisher.md) | 채널별 전달 행, 폴링 상한, 재고 단위 대체로 발행하는 Outbox 발행기 | 9 |
| [0007](0007-read-committed.md) | 쓰기 경로의 READ COMMITTED | 10 |
| [0008](0008-external-status.md) | 외부에 CONFIRMED와 CANCELLED만 노출 | 11 |

## 양식

각 문서는 상태, 맥락, 결정, 검토한 대안, 지키는 장치, 전환 조건, 출처 순서로 씁니다.

- **상태**: 채택, 대체됨(대체한 ADR 링크) 중 하나
- **지키는 장치**: 결정이 깨지면 실패하는 테스트, DB 제약, 정적 검사, 측정
- **출처**: 결정이 나온 리뷰와 작업 기록. 결정 과정의 대화는 [의사결정 기록](../ai-usage/design-conversation-log.md)에 있습니다.

규칙을 바꾸려면 작성자의 승인이 필요합니다. 바꾼 경우 새 ADR을 쓰고 이전 ADR의 상태를 "대체됨"으로 바꿉니다.
