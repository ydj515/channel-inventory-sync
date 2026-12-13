# 0003. 조건부 UPDATE와 RETURNING으로 갱신하는 재고 원장, 통보형의 조건 없는 차감

- **상태**: 채택
- **규칙**: [구현 규칙](../implementation-rules.md) 4(재고 갱신과 거절 사유), 5(DB 제약)

## 맥락

재고를 읽고 애플리케이션에서 계산해 쓰면 두 요청이 같은 잔여를 보고 모두 성공합니다(lost update). 채널에 보내는 스냅샷도 같은 문제를 겪어, 갱신 전에 읽은 값으로 계산하면 동시 갱신에서 두 스냅샷이 같은 잔여를 알립니다. 통보형 채널은 이미 판매한 예약을 통보하므로 거절할 수 없고, 그 초과를 기록하고 감지해야 합니다.

## 결정

- 사전 확보형은 날짜마다 `UPDATE ... SET sold = sold + 1, version = version + 1 WHERE ... AND sold < total RETURNING total - sold, version`으로 차감합니다. 0행이면 그 날짜 행이 있는지 한 번만 조회해 SOLD\_OUT과 INVENTORY\_NOT\_OPEN을 나눕니다. 정상 경로의 쿼리 수는 늘지 않습니다.
- 통보형은 조건 없이 차감합니다. RETURNING의 잔여가 0보다 작은 날짜는 OVERSOLD로, 재고 행이 없는 날짜는 차감 없이 INVENTORY\_NOT\_OPEN으로 감지합니다. 감지 날짜가 하나라도 있으면 그 예약에 오버부킹을 표시하고, 감지 날짜를 모두 담은 알림 1건을 같은 트랜잭션의 Outbox에 기록합니다. 날짜별 차감 여부를 기록해 취소 때 차감한 날짜만 복구합니다.
- 스냅샷에는 RETURNING이 돌려준 잔여와 버전만 씁니다. 채널에 보내는 잔여는 0 아래로 내려가지 않게 맞춥니다.
- DB 제약은 `CHECK (sold >= 0)`만 둡니다. `CHECK (sold <= total)`은 두지 않습니다.

## 검토한 대안

| 대안 | 버린 이유 |
| --- | --- |
| 조회 후 애플리케이션에서 차감 | 두 요청이 같은 잔여를 보고 모두 성공함 |
| 갱신 전 SELECT 값으로 스냅샷과 초과 판단 | 동시 갱신에서 같은 잔여를 두 번 알리고, 초과 감지 건수가 어긋남 |
| 거절 사유를 미리 조회해 구분 | 정상 경로마다 쿼리가 늘어남. 거절 경로에서만 조회하면 충분함. 조회와 UPDATE 사이에 상태가 바뀌어도 거절이라는 결과는 같음 |
| `CHECK (sold <= total)` | 통보형의 초과 판매를 그대로 기록해야 하고, 총 재고 감소 작업까지 막음 |
| 통보형 예약의 미개방 날짜 거절 | 통보형은 이미 판매된 예약이라 거절할 수 없음. 개방된 날짜를 차감하지 않으면 다른 채널이 그 날짜를 더 팔 수 있음 |

## 지키는 장치

- DB: `room_inventory`의 `CHECK (sold >= 0)`, `reservation_stay_date`의 차감 여부와 차감 버전
- 테스트: `PreReserveConcurrencyIntegrationTest`의 "사전 확보형 오버부킹 0건"(재고 10실에 동시 100건), `NotifyDetectionIntegrationTest`의 "통보형 초과 감지와 알림"(잔여 2실에 동시 5건, 감지 정확히 3건), `NotifyNotOpenIntegrationTest`의 "연박 감지 알림 1건", "미개방 날짜가 섞인 연박 취소", `ReservationIdempotencyIntegrationTest`의 `snapshots carry the remainder each update returned when two reservations wait on one row`
- 반례: 조건 없는 UPDATE를 넣으면 확정이 100건, 갱신 전 SELECT로 판단하면 감지 0건, 날짜마다 알림을 기록하면 "연박 감지 알림 1건"이 실패합니다(마무리 반례 테스트).
- 부하: L1에서 확정 100건과 날짜별 `sold`가 정확하고, L2에서 사전 확보형 초과 0건, 통보형 초과·표시·감지 이벤트가 같은 수([실측](../load-test.md)).

## 전환 조건

- 다수량 예약을 받으면 차감 수만 바꾸고 같은 조건부 UPDATE를 씁니다.
- 운영 중 재고 개방이나 총 재고 감소를 넣으면, 미차감 예약과 초과분을 반영하는 절차가 따로 필요합니다([설계 문서](../design.md) 한계 표).

## 출처

- [2차 설계 리뷰](../ai-usage/reviews/design-review-2.md)(RETURNING 스냅샷, `sold >= 0`만), [3차](../ai-usage/reviews/design-review-3.md)(거절 사유 구분), [4차](../ai-usage/reviews/design-review-4.md)(EXISTS 판별의 타이밍)
- [의사결정 기록](../ai-usage/design-conversation-log.md) "혼합 채널 모델", "외부 리뷰 반영"(개방된 날짜만 차감, 차감한 날짜만 복구)
- 작업 기록 [03](../ai-usage/task-03.md), [04](../ai-usage/task-04.md)
