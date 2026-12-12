# 설계 리뷰 원문과 판단

설계와 문서에 대해 받은 리뷰의 목록입니다. 리뷰마다 지적별 판단 표와 원문을 [reviews/](reviews/)의 파일 하나에 둡니다. 구현 diff에 대한 리뷰는 여기에 두지 않고 작업별 기록(`task-NN.md`)에 남깁니다.

- 원문은 받은 그대로 옮겼고 편집하지 않았습니다.
- "판단" 표는 AI가 원문을 문서와 대조해 제안하고, 작성자가 승인하거나 반영을 지시한 결과입니다.
- 설계 리뷰 4회의 회차별 요약은 [AI_USAGE.md](../../AI_USAGE.md)의 "설계 리뷰 기록"에 있습니다.

| 리뷰 | 대상 | 리뷰어 | 지적 | 판단 |
| --- | --- | --- | --- | --- |
| [1차 설계 리뷰](reviews/design-review-1.md) | README 초안 | 별도 Claude 세션, Fable 5.2 | 13 | 수용 11, 부분 수용 1, 기각 1 |
| [2차 설계 리뷰](reviews/design-review-2.md) | README 초안 | 별도 Claude 세션, Fable 5.2 | 12 | 수용 10, 부분 수용 2 |
| [3차 설계 리뷰](reviews/design-review-3.md) | README 초안 | 별도 Claude 세션, Fable 5.2 | 7 | 수용 5, 조정 2 |
| [4차 설계 리뷰](reviews/design-review-4.md) | README 초안 | 별도 Claude 세션, Fable 5.2 | 5 | 수용 4, 조정 1 |
| [구현 착수 전 Codex 리뷰](reviews/pre-implementation-codex-review.md) | 구현 규칙, 검증 시나리오, API 계약, 작업 정의 | Codex, `gpt-6.2-astra` | 8 | 수용 7, 수정 1 |

리뷰를 새로 받으면 `reviews/`에 파일을 추가하고 이 표에 한 행을 더합니다.
