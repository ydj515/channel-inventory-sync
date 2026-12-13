# 구현 규칙

모든 쓰기 경로는 같은 진입 패턴과 같은 락 순서를 따릅니다. 아래 규칙은 코드 리뷰와 테스트의 기준입니다. 바꾸거나 우회하려면 작성자의 명시적 승인이 필요합니다. 규칙별 결정 근거(맥락, 검토한 대안, 지키는 테스트와 측정)는 [결정 기록](adr/README.md)에 있고, 규칙 번호와 ADR의 대응은 그 색인에 있습니다.

1. **진입 패턴**: 생성·취소 모두 키 행을 ON CONFLICT DO NOTHING으로 먼저 삽입하고, 0행이면 같은 트랜잭션에서 기존 행을 FOR UPDATE로 잠근다. 일반 INSERT의 유니크 위반(23505)을 잡는 방식은 쓰지 않는다. PostgreSQL에서는 그 순간 트랜잭션이 aborted(25P02)가 되고, Spring에서는 rollback-only로 표시되기 때문이다. ON CONFLICT는 같은 키를 먼저 삽입한 트랜잭션이 끝날 때까지 기다린다. 그 트랜잭션이 커밋하면 예외 없이 0행을 돌려주고, 롤백하면(규칙 7의 재고 기반 거절) 삽입에 성공해 1행을 돌려준다. 기다린 요청은 돌려받은 행 수대로 규칙 2를 따른다.
2. **진입 분기와 판정 순서**: 키 행이 새로 삽입되면 생성은 바로 재고 처리로, 취소는 CANCELLED\_BEFORE\_CREATE 기록으로 끝난다. 0행이면 기존 행을 잠근 뒤 상태를 먼저 본다. 취소 상태면 ALREADY\_CANCELLED, CONFIRMED면 페이로드 해시를 비교해 같으면 저장된 결과, 다르면 409를 반환한다. 취소 요청이 0행 경로에서 CONFIRMED를 만나면 CANCELLED로 바꾸고 재고 복구와 Outbox 기록을 하며, 이미 취소 상태면 기존 취소 응답을 반환한다.
3. **락 순서**: 예약 키 행, 재고 행(날짜 오름차순, 1박씩), Outbox INSERT 순서를 따른다. 차감과 복구가 같은 순서를 지키므로 원리상 데드락이 없다. 데드락(40P01)이 나면 보조 안전장치로 트랜잭션 경계 밖에서 횟수를 제한해 재시도한다.
4. **재고 갱신과 거절 사유**: 갱신과 동시에 RETURNING으로 잔여 재고와 버전을 받아 그 값을 그대로 Outbox에 기록하고, 갱신 전에 SELECT한 값으로 계산하지 않는다. 사전 확보형에서 조건부 UPDATE가 0행이면 그 날짜 행의 존재 여부를 한 번 조회해 SOLD\_OUT과 INVENTORY\_NOT\_OPEN을 나눈다. 정상 경로의 쿼리 수는 늘지 않는다. 통보형은 조건 없이 차감하고, RETURNING의 잔여 재고가 0보다 작으면 그 예약에 오버부킹을 표시하고 OVERBOOKING\_DETECTED 이벤트를 같은 트랜잭션의 Outbox에 기록한다. 채널 스냅샷의 잔여 재고는 0 아래로 내려가지 않게 맞춘다. 통보형에서 재고 행이 없으면 그 날짜만 차감 없이 INVENTORY\_NOT\_OPEN 유형으로 감지하고, 같은 예약의 나머지 날짜는 그대로 차감한다. 날짜별 차감 여부를 같은 트랜잭션에 기록하고, 취소 시에는 차감한 날짜만 복구한다. 미개방이던 날짜가 나중에 개방되어도 복구 대상이 아니다.
5. **DB 제약**: CHECK (sold >= 0)를 방어선으로 둔다. 상한은 조건부 UPDATE가 보장한다. CHECK (sold <= total)은 두지 않는다. 통보형 채널의 초과 판매를 그대로 기록해야 하고, 이 제약이 총 재고 감소 작업까지 막기 때문이다.
6. **삭제 금지**: 예약 행은 물리 삭제하지 않는다. 진입 패턴의 FOR UPDATE가 항상 행을 찾는다는 보장이 이 전제 위에 있다. 보관 정책이 필요하면 별도 아카이브로 옮기되 키 공간은 유지한다.
7. **거절 롤백**: 사전 확보형의 재고 기반 거절은 롤백 전용 예외를 던지고, 트랜잭션 경계 밖에서 거절 응답으로 바꾼다. @Transactional 안에서 예외를 삼키면 키 행이 커밋되어 재평가가 막히므로 금지한다. 상태 기반 거절(ALREADY\_CANCELLED)은 저장된 취소 행으로 유지한다.
8. **쓰기 경로 기술**: 진입, 재고 갱신, Outbox 기록은 JdbcClient로 통일한다. JPA와 같은 트랜잭션에서 섞으면 1차 캐시와 DB 상태가 어긋난다. 조회와 관리 API는 JPA를 써도 된다.
9. **발행기**: Outbox는 재고 변경 하나당 대상 채널마다 전달 행을 하나씩 만든다. 단일 인스턴스가 PENDING 행과 next\_retry\_at이 지난 FAILED 행을 id 순서로 조회한다. `id > last_id` 커서 방식은 금지한다. 시퀀스 발급 순서와 커밋 순서가 달라서 늦게 커밋된 이벤트를 영구히 건너뛰기 때문이다. 실패한 건은 재시도 횟수를 늘리고 건너뛴다. 전달 성공은 어댑터가 성공을 돌려준 뒤에만 기록하고, 호출 전에 성공으로 바꿔 두지 않는다. 호출과 기록 사이에 발행기가 멈추면 그 행은 PENDING이나 FAILED로 남아 다시 발행된다. 이때 생기는 중복 발행은 허용하고, 스냅샷의 중복은 수신 측 버전 비교가 막는다. 같은 (대상 채널, 객실 타입, 숙박일)에 더 높은 버전이 있으면 SUPERSEDED로 끝낸다. 예약번호가 아니라 재고 단위로 판정하므로 다른 예약이 만든 최신 스냅샷도 낡은 실패 건을 대체하고, 다른 채널의 성공은 대체 근거가 되지 않는다. 최신 버전의 전달 실패 횟수가 임계값에 도달하면 대사·수동 재처리 대상임을 ERROR 로그로 한 번 알린다. 해당 실패부터 next\_retry\_at을 긴 간격으로 잡아 재시도를 계속한다. 여러 인스턴스로 늘리면 FOR UPDATE SKIP LOCKED를 쓰고, 이때 깨지는 순서는 수신 측 버전 비교가 막는다. 운영 알림은 발행 시점에 재배정 후보를 조회해 담으므로 후보는 참고용이고, 운영자가 배정할 때 다시 확인한다.
10. **격리 수준**: 쓰기 경로는 PostgreSQL READ COMMITTED로 실행한다.
11. **외부 상태**: 예약 API는 CONFIRMED와 CANCELLED만 노출한다. CANCELLED\_BEFORE\_CREATE와 오버부킹 표시는 내부에만 둔다.

**금지 사항**

- 쓰기 트랜잭션 안에서 유니크 위반(23505)이나 DataIntegrityViolationException을 잡는 것
- @Transactional 안에서 예외를 삼키는 것
- 예약 행 DELETE
- 발행기의 `id > last_id` 커서
- 발행기가 어댑터를 호출하기 전에 전달 행을 성공으로 기록하는 것
- INSERT IGNORE 등 MySQL 전용 구문
- UPDATE 전에 SELECT한 값으로 스냅샷을 계산하는 것
- 쓰기 경로의 격리 수준을 REPEATABLE READ나 SERIALIZABLE로 올리는 것

**전환 조건**: 네이티브 SQL을 쓸 수 없는 환경이면, DataIntegrityViolationException을 트랜잭션 경계 밖에서 잡아 새 트랜잭션으로 재조회한다. 불변 규칙을 바꾸는 일이므로 작성자 승인이 필요하다.

```sql
-- 1. 진입
INSERT INTO reservation (channel, channel_reservation_id, status, payload_hash, ...)
VALUES (:channel, :extId, 'CONFIRMED', :hash, ...)
ON CONFLICT (channel, channel_reservation_id) DO NOTHING;
-- 0행이면
SELECT * FROM reservation
 WHERE channel = :channel AND channel_reservation_id = :extId
 FOR UPDATE;

-- 4-1. 사전 확보형 1박 차감 (날짜 오름차순으로 반복)
UPDATE room_inventory
   SET sold = sold + 1, version = version + 1
 WHERE room_type_id = :roomTypeId
   AND stay_date = :stayDate
   AND sold < total
RETURNING total - sold AS available, version;
-- 0행이면 거절 사유 판별 (거절 경로에서만 실행)
SELECT EXISTS (
  SELECT 1 FROM room_inventory
   WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
);  -- true: SOLD_OUT, false: INVENTORY_NOT_OPEN

-- 4-2. 통보형 1박 차감 (조건 없음)
UPDATE room_inventory
   SET sold = sold + 1, version = version + 1
 WHERE room_type_id = :roomTypeId
   AND stay_date = :stayDate
RETURNING total - sold AS available, version;
-- 0행: INVENTORY_NOT_OPEN 유형 감지 (그 날짜는 차감하지 않은 것으로 기록)
-- available < 0: 오버부킹 표시 + OVERBOOKING_DETECTED 기록
-- 채널 스냅샷에는 GREATEST(available, 0)
```
