# API 계약

> 상태: 작성자 승인. README "API" 섹션이 이 문서를 요약합니다.

[문제 정의와 설계](design.md)의 "도메인 가정"과 "범위 판단"의 예약 수신 API를 HTTP 계약으로 옮긴 문서입니다. 둘이 다르면 설계 문서가 우선합니다.

설계 문서에 없던 다음 3가지는 이 문서에서 정했습니다.

- 재고 기반 거절(`SOLD_OUT`, `INVENTORY_NOT_OPEN`)은 4xx가 아니라 200으로 반환합니다.
- `OVERBOOKING_DETECTED` 알림은 연박이어도 예약 1건당 1개입니다.
- 취소는 `DELETE`가 아니라 `POST .../cancel`입니다.

## 공통

- 형식은 JSON(`application/json`)이고, 날짜는 숙소 현지 기준 `YYYY-MM-DD`입니다.
- 채널 인증은 게이트웨이 책임으로 가정하므로 이 API에는 인증 헤더가 없습니다.
- 값이 없는 필드는 응답에서 뺍니다(`null`을 보내지 않음).
- 응답 본문에는 요청 시각처럼 호출마다 달라지는 값을 넣지 않습니다. 같은 키의 재전송이 같은 응답을 받아야 하기 때문입니다.

### HTTP 상태 코드

| 코드 | 의미 | 예약 행·재고 변화 |
| --- | --- | --- |
| 200 | 처리 결과 반환. 확정, 거절, 취소 모두 200이며 결과는 본문의 `result`로 구분 | 결과에 따름 |
| 400 | 요청 자체가 잘못됨 (입력 경계, 필수 필드 누락, 없는 객실 타입) | 없음 |
| 404 | 등록되지 않은 채널 코드 | 없음 |
| 409 | 확정된 키로 다른 페이로드 전송 | 없음 |
| 5xx | 서버 오류. 정상 경로에서는 나오지 않아야 함 (핵심 시나리오의 "5xx 0건") | 롤백 |

재고 기반 거절(`SOLD_OUT`, `INVENTORY_NOT_OPEN`)을 4xx가 아니라 200으로 두는 이유는 다음과 같습니다.

- 거절은 요청 오류가 아니라 "그 시점 재고에 대한 정상 답"입니다.
- 4xx/5xx를 재시도 신호로 쓰는 채널 클라이언트가 거절을 오류로 오인하지 않습니다.
- 409를 "페이로드 불일치" 하나에만 쓰면, 채널이 상태 코드만 보고 연동 버그를 구분할 수 있습니다.

### 오류 응답 (400, 404, 409)

RFC 9457 Problem Details 형식에 `code` 필드를 더합니다.

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "checkOut must be after checkIn",
  "code": "INVALID_STAY_RANGE"
}
```

| `code` | 상태 | 조건 |
| --- | --- | --- |
| `VALIDATION_FAILED` | 400 | 필수 필드 누락, 형식 오류, `channelReservationId`가 100자를 넘거나 허용하지 않는 문자를 포함, 경로에 `;`(경로 파라미터)가 있음(채널 코드 세그먼트 포함) |
| `INVALID_STAY_RANGE` | 400 | `checkIn >= checkOut` (0박 이하) |
| `STAY_TOO_LONG` | 400 | 숙박일 수가 `reservation.max-nights`(기본 30)를 넘음 |
| `UNKNOWN_ROOM_TYPE` | 400 | 등록되지 않은 `roomTypeCode` |
| `UNKNOWN_CHANNEL` | 404 | 등록되지 않은 `channelCode` |
| `PAYLOAD_MISMATCH` | 409 | 확정된 키에 `roomTypeCode`, `checkIn`, `checkOut` 중 하나가 다른 생성 요청 |

입력 검증은 진입 패턴보다 먼저 수행하므로 400과 404는 키 행을 만들지 않습니다. 조건이 여럿 어긋나면 본문 형식, 경로의 `;`, 필드 누락, 예약번호, 기간(`INVALID_STAY_RANGE`, `STAY_TOO_LONG`), 채널(404), 객실 타입 순으로 처음 걸린 하나만 돌려줍니다. 취소는 경로의 `;`, 예약번호, 채널 순입니다.

## 예약 생성

```http
POST /api/v1/channels/{channelCode}/reservations
```

```json
{
  "channelReservationId": "OTA_A-20261225-0001",
  "roomTypeCode": "GN-DLX-DBL",
  "checkIn": "2026-12-25",
  "checkOut": "2026-12-27"
}
```

- 멱등키는 (`channelCode`, `channelReservationId`)입니다.
- `channelReservationId`는 영문자(`A-Z`, `a-z`), 숫자, `-`, `_`로만 이루어진 1자 이상 100자 이하의 문자열입니다. 벗어나면 400 `VALIDATION_FAILED`이고, 취소의 경로 변수에도 같은 제한을 둡니다. 길이는 저장 컬럼 `VARCHAR(100)`에서 왔고, 검증하지 않으면 DB 오류로 5xx가 됩니다. 문자는 취소의 경로 변수로 그대로 보낼 수 있는 것으로 제한합니다. `/`는 경로를 나누고 인코딩한 `%2F`는 서버가 거절하며, `.`과 `..`는 경로 정규화로 바뀌므로, 이런 예약번호를 받으면 확정은 되지만 취소할 수 없게 됩니다. 다른 문자를 쓰는 채널은 채널 쪽 연동에서 변환해 보냅니다. 허용 문자가 모두 1바이트라 길이를 어떤 단위로 세도 같습니다.
- 페이로드 해시는 `roomTypeCode`, `checkIn`, `checkOut`을 정규화한 문자열의 SHA-256입니다. 409 판정에만 씁니다.
- 채널 유형(사전 확보형, 통보형)은 요청이 아니라 채널 설정에서 읽습니다.

### 응답 본문

| 필드 | 값 | 포함 조건 |
| --- | --- | --- |
| `channelCode`, `channelReservationId` | 요청 키 | 항상 |
| `result` | `CONFIRMED` 또는 `REJECTED` | 항상 |
| `reason` | `SOLD_OUT`, `INVENTORY_NOT_OPEN`, `ALREADY_CANCELLED` | `REJECTED`일 때 |
| `failedStayDate` | 처음 실패한 숙박일 | `SOLD_OUT`, `INVENTORY_NOT_OPEN`일 때 |
| `status` | `CONFIRMED` 또는 `CANCELLED` | 예약이 저장되어 있을 때 |
| `roomTypeCode`, `checkIn`, `checkOut` | 저장된 예약 값 | 저장된 행에 객실 정보가 있을 때 |

`status`는 외부 상태 두 가지만 씁니다. `CANCELLED_BEFORE_CREATE`는 `CANCELLED`로 바꿔 내보내고, 오버부킹 표시는 노출하지 않습니다 (불변 규칙 11).

### 결과 매트릭스

| 상황 | 사전 확보형 | 통보형 |
| --- | --- | --- |
| 새 키, 전 숙박일 재고 있음 | `CONFIRMED` | `CONFIRMED` |
| 새 키, 어느 날짜든 매진 | `REJECTED` / `SOLD_OUT`, 키 행 롤백 | `CONFIRMED`, 내부에서 오버부킹 감지 |
| 새 키, 재고 행 없는 날짜 포함 | `REJECTED` / `INVENTORY_NOT_OPEN`, 키 행 롤백 | `CONFIRMED`, 내부에서 `INVENTORY_NOT_OPEN` 감지 |
| 기존 `CONFIRMED`, 같은 해시 | 저장된 확정 응답 | 저장된 확정 응답 |
| 기존 `CONFIRMED`, 다른 해시 | 409 `PAYLOAD_MISMATCH` | 409 `PAYLOAD_MISMATCH` |
| 기존 `CANCELLED` 또는 `CANCELLED_BEFORE_CREATE` | `REJECTED` / `ALREADY_CANCELLED` (해시 비교 안 함) | 같음 |

통보형 응답은 오버부킹 여부와 관계없이 `CONFIRMED`입니다. 설계 문서의 "통보형 신규 예약은 재고 부족이나 미개방 날짜가 있어도 접수"를 이 값으로 표현합니다. 단, 이미 취소된 키는 상태 기반 판단이므로 두 유형 모두 `ALREADY_CANCELLED`입니다.

### 예시

확정:

```json
{
  "channelCode": "DIRECT",
  "channelReservationId": "D-0001",
  "result": "CONFIRMED",
  "status": "CONFIRMED",
  "roomTypeCode": "GN-DLX-DBL",
  "checkIn": "2026-12-25",
  "checkOut": "2026-12-27"
}
```

재고 기반 거절 (예약이 저장되지 않으므로 `status`가 없음):

```json
{
  "channelCode": "DIRECT",
  "channelReservationId": "D-0002",
  "result": "REJECTED",
  "reason": "SOLD_OUT",
  "failedStayDate": "2026-12-26"
}
```

취소 선도착 뒤 늦은 생성 (선도착 행에는 객실 정보가 없음):

```json
{
  "channelCode": "DIRECT",
  "channelReservationId": "D-0003",
  "result": "REJECTED",
  "reason": "ALREADY_CANCELLED",
  "status": "CANCELLED"
}
```

## 예약 취소

```http
POST /api/v1/channels/{channelCode}/reservations/{channelReservationId}/cancel
```

요청 본문은 없습니다. `DELETE`를 쓰지 않는 이유는 두 가지입니다. 예약 행을 지우지 않고(불변 규칙 6), 생성보다 먼저 도착한 취소처럼 아직 없는 예약에도 기록을 남겨야 하기 때문입니다.

| 상황 | 동작 | 응답 |
| --- | --- | --- |
| 새 키 (취소 선도착) | `CANCELLED_BEFORE_CREATE` 행 기록, 재고 변화 없음 | 200, `status: CANCELLED` |
| 기존 `CONFIRMED` | `CANCELLED`로 전이, 재고 복구, Outbox 기록 | 200, `status: CANCELLED` |
| 기존 취소 상태 | 변화 없음 | 200, 기존 취소 응답 |

응답 본문은 `channelCode`, `channelReservationId`, `status`와 저장된 객실 정보입니다. 객실 정보는 선도착 행이면 빠집니다. 같은 키의 취소는 몇 번을 보내도 같은 본문을 받습니다.

```json
{
  "channelCode": "OTA_A",
  "channelReservationId": "OTA_A-20261225-0001",
  "status": "CANCELLED",
  "roomTypeCode": "GN-DLX-DBL",
  "checkIn": "2026-12-25",
  "checkOut": "2026-12-27"
}
```

## 내부 이벤트 계약

채널과 운영자에게 나가는 메시지는 Outbox를 거쳐 포트로 전달됩니다. 실제 OTA 연동은 범위 밖이므로, 테스트는 이 포트의 fake 구현으로 내용을 검증합니다.

### 채널 재고 스냅샷 (`ChannelInventoryPort`)

재고 행이 바뀔 때마다 등록된 모든 채널(요청을 보낸 채널 포함)마다 하나씩 기록합니다.

| 필드 | 값 |
| --- | --- |
| `channelCode` | 대상 채널 |
| `roomTypeCode`, `stayDate` | 재고 단위 |
| `available` | `UPDATE ... RETURNING`이 돌려준 `total - sold`를 0 아래로 내려가지 않게 자른 값 |
| `version` | 같은 `RETURNING`의 재고 행 버전 |

같은 버전의 중복 수신이 있을 수 있으며, 수신 측은 자기가 가진 버전 이하의 스냅샷을 무시합니다.

### 전달 보장과 재시도

- 최소 1회 전달입니다. 어댑터가 성공을 돌려준 뒤에만 성공으로 기록하므로, 호출과 기록 사이에 멈추면 같은 행을 다시 보냅니다.
- 같은 (대상 채널, 객실 타입, 숙박일)에 더 높은 버전의 스냅샷이 있으면 낡은 행은 `SUPERSEDED`로 끝내고 보내지 않습니다.
- 실패한 행은 첫 재시도까지 1초를 기다리고 실패마다 두 배로 늘려 최대 1분까지 기다립니다. 10회 실패한 뒤에는 10분 간격으로 계속 재시도하고, 10회째 실패에서 ERROR 로그를 남깁니다. 알림 행도 같은 정책을 따릅니다.
- 기본값은 `application.yml`의 `reservation.outbox.publisher.*`에서 바꿀 수 있습니다(폴링 주기 1초, 배치 100행). 결정 근거는 [ADR 0006](adr/0006-outbox-publisher.md)에 있습니다.

### 오버부킹 알림 (`OpsAlertPort`)

Outbox 이벤트 유형은 `OVERBOOKING_DETECTED`이고, 통보형 예약 1건당 1개를 기록합니다. 연박 중 여러 날짜가 초과되어도 예약 하나에 알림 하나입니다. 운영자가 처리하는 단위가 예약이기 때문입니다.

| 필드 | 값 | 채우는 시점 |
| --- | --- | --- |
| `channelCode`, `channelReservationId` | 감지된 예약 | 기록 시 |
| `roomTypeCode`, `checkIn`, `checkOut` | 예약 객실과 기간 | 기록 시 |
| `dates[]` | 감지된 날짜별 `stayDate`, `kind`(`OVERSOLD` 또는 `INVENTORY_NOT_OPEN`), `oversoldBy`(`OVERSOLD` 항목에만 있음, `sold - total`). 숙박일 오름차순 | 기록 시 |
| `detectedAt` | 감지 시각 (지표용) | 기록 시 |
| `candidates[]` | 재배정 후보의 `roomTypeCode`, `grade`, `minAvailable`(전 숙박일 중 최소 잔여). 등급 오름차순, 같은 등급은 객실 타입 코드 순. 없으면 빈 배열이고 화면에 "후보 없음"으로 표시 | 발행 시 조회 (구현 규칙 9) |

후보는 같은 지점의 상위 등급 중 전 숙박일에 잔여가 있는 타입만 고르며, 재고를 점유하지 않습니다.

## 조회 API

두 API 모두 읽기만 하며 재고, 예약, Outbox를 바꾸지 않습니다(설계 문서의 범위 판단, "운영 화면"). 운영 화면도 같은 조회 서비스를 씁니다.

| 엔드포인트 | 용도 |
| --- | --- |
| `GET /api/v1/inventory?roomTypeCode=&from=&to=` | 재고 현황 (설계 문서의 범위 판단, "관리자 화면") |
| `GET /api/v1/ops/metrics` | 감지 지연, 차단 지연 지표 |

### 재고 조회

`from`, `to`(양 끝 포함)는 필수이고 `roomTypeCode`는 선택입니다. `roomTypeCode=`처럼 값이 비어 있으면 없는 것과 같이 전체 객실 타입을 돌려줍니다. 기간 안에서 개방된 날짜(재고 행이 있는 날짜)만 돌려주며, 객실 타입 등급, 객실 타입 코드, 날짜 순으로 정렬합니다. 개방된 날짜가 없으면 `items`는 빈 배열입니다.

```json
{
  "from": "2028-01-10",
  "to": "2028-01-11",
  "items": [
    {
      "roomTypeCode": "GN-DLX-DBL",
      "roomTypeName": "Deluxe Double",
      "grade": 2,
      "stayDate": "2028-01-10",
      "total": 2,
      "sold": 3,
      "available": 0,
      "oversoldBy": 1,
      "version": 3
    }
  ]
}
```

- `available`은 `max(total - sold, 0)`, `oversoldBy`는 `max(sold - total, 0)`입니다. 채널에 보내는 스냅샷의 `available`과 같은 값이고, 초과된 날짜는 얼마나 넘었는지 따로 보입니다.

| `code` | 상태 | 조건 |
| --- | --- | --- |
| `VALIDATION_FAILED` | 400 | `from` 또는 `to`가 없거나 `YYYY-MM-DD` 형식이 아님 |
| `INVALID_DATE_RANGE` | 400 | `from > to`, 또는 양 끝 포함 31일을 넘는 기간 |
| `UNKNOWN_ROOM_TYPE` | 400 | 등록되지 않은 `roomTypeCode` |

조건이 여럿 겹치면 위 표의 순서대로 먼저 걸린 `code` 하나를 돌려줍니다(날짜 형식, 기간, 객실 타입).

### 지표 조회

설계 문서 "운영 지표"의 감지 지연과 차단 지연을 부하 테스트([부하 테스트](load-test.md))와 같은 정의로 계산합니다.

| 지표 | 표본 | 끝나는 시각 |
| --- | --- | --- |
| `detectionDelay` | 오버부킹 표시가 된 예약 1건 | 수신 시각(`received_at`)부터 감지 시각(`detected_at`)까지 |
| `blockingDelay` | 감지된 예약 1건 x 초과(`OVERSOLD`) 날짜 1일 | 감지 시각부터, 모든 채널에 그 날짜의 잔여 0 스냅샷(초과가 생긴 버전 이상)이 처음 전달된 시각 중 가장 늦은 시각까지 |

```json
{
  "detectionDelay": { "samples": 3, "pending": 0, "p50Ms": 30.0, "p95Ms": 57.0, "maxMs": 60.0 },
  "blockingDelay": { "samples": 3, "pending": 3 }
}
```

- `samples`는 표본 수, `pending`은 아직 끝나지 않은 표본 수입니다. 한 채널이라도 차단 스냅샷을 받지 못했으면 그 표본은 `pending`입니다. 감지 지연은 감지와 함께 끝나므로 `pending`이 항상 0입니다.
- `p50Ms`, `p95Ms`, `maxMs`는 끝난 표본의 밀리초이고 소수 첫째 자리로 반올림합니다. 백분위는 PostgreSQL `percentile_cont`(선형 보간)입니다. 끝난 표본이 없으면 세 필드를 뺍니다.
- `INVENTORY_NOT_OPEN` 날짜는 막을 재고 행이 없으므로 차단 지연 표본이 아닙니다.
- 한계: 초과 뒤 다른 예약이 취소되어 잔여가 생기면, 그 사이의 잔여 0 스냅샷이 대체(`SUPERSEDED`)되어 채널이 잔여 0을 한 번도 받지 못할 수 있습니다. 이때 초과는 취소로 풀렸지만 그 표본은 `pending`으로 남고, 지연 백분위에서 빠집니다. 화면의 채널 차단 상태도 "대기"로 보입니다. 해소된 표본을 따로 세는 일은 하지 않습니다.
- 한계: 감지 지연의 두 끝은 서로 다른 시계입니다. 수신 시각은 요청이 앱에 들어온 순간의 앱 시계이고, 감지 시각은 DB의 `clock_timestamp()`입니다. 앱과 DB의 시계가 다르면 그 차이가 지연에 그대로 섞이고, 차이가 음수여도 보정하지 않습니다. 차단 지연은 감지 시각과 전달 시각이 모두 DB 시계라 해당하지 않습니다.

### 운영 화면의 알림

`GET /ops`(`GET /`도 같은 화면)는 위 두 API와 같은 조회 서비스로 그리는 읽기 전용 화면입니다. 5초마다 알림 목록만 `GET /ops/alerts` 조각으로 다시 그립니다. 알림 목록은 최신 감지 순 50건이고, 취소된 초과 예약도 상태를 취소로 표시해 남깁니다. 재배정 후보는 발행된 알림의 `candidates[]`가 아니라 화면을 조회한 시점의 재고로 다시 계산합니다. 후보는 재고를 점유하지 않는 제안이므로 운영자가 판단하는 시점의 값을 보여 줍니다(구현 규칙 9).

## 시나리오 콘솔

`reservation.demo.enabled`(환경 변수 `RESERVATION_DEMO_ENABLED`, 기본 꺼짐)를 켠 앱에만 있는 시연용 경로입니다. 꺼진 앱에서는 아래 경로가 모두 404입니다. 콘솔은 채널 역할을 맡아 이 문서의 예약 생성·취소 API로 HTTP 요청을 보내므로, 결과는 위 계약을 그대로 따릅니다. 검증 시나리오는 [시나리오 콘솔](scenarios.md#시나리오-콘솔-작업-08)에 있습니다.

| 엔드포인트 | 용도 |
| --- | --- |
| `GET /demo` | 콘솔 화면. 시나리오 버튼, 요청 흐름 그림, 채널 장애 스위치, 운영 화면(`/ops`)을 함께 보여 줌 |
| `POST /demo/scenarios/{scenario}` | 시나리오 실행. 결과를 화면 조각(HTML)으로 돌려줌. 실행했을 때만 조각에 요청 기록 표와 흐름 그림이 다시 보여 줄 실행 결과 JSON이 들어 있고, 실행하지 않았으면 안내만 있음 |
| `POST /demo/channels/{channelCode}/fault?enabled=` | 채널 장애 켜기·끄기. 스위치 조각(HTML)을 돌려줌 |
| `GET /demo/outbox` | Outbox 전달 현황 조각(HTML). 화면이 2초마다, 그리고 실행이나 스위치 뒤에 다시 읽음 |
| `POST /demo/api/scenarios/{scenario}` | 시나리오 실행. 결과를 JSON으로 돌려줌 |
| `POST /demo/api/channels/{channelCode}/fault?enabled=` | 채널 장애 켜기·끄기. `{"channelCode": "OTA_B", "failing": true}` |
| `GET /demo/api/outbox` | Outbox 전달 현황(JSON). 아래 "Outbox 전달 현황" 참고 |
| `POST /demo/api/seed` | 시연 데이터 넣기. 앱 시작 때도 한 번 실행함. `{"from": "...", "to": "..."}` |

- `{scenario}`는 `pre-reserve-burst`, `notify-oversell`, `mixed-types`, `cancel-overbooked`, `duplicate-and-early-cancel`입니다. 그 밖의 값과 시드에 없는 채널 코드는 404입니다. 장애 스위치에 `enabled`가 없거나 `true`, `false`가 아니면 400(Spring 기본 오류 응답)입니다.
- 시드는 지점 `GN`, 객실 타입 4개, 채널 4개, 숙소 현지 날짜 기준 오늘부터 14일치 재고를 `demo/reset.sql`과 같은 값으로 넣습니다. 이미 있는 행은 건드리지 않습니다(`ON CONFLICT DO NOTHING`). 어떤 경로도 행을 지우지 않습니다(구현 규칙 6).
- "쓰지 않은 날짜"는 실행할 때의 숙소 현지 오늘부터 14일 중 `GN-DLX-DBL`(2실) 재고 행의 버전이 0인 가장 이른 날짜입니다. 범위를 실행할 때마다 다시 계산하므로, 앱이 자정을 넘기면 지난 날짜는 빠지고 새로 범위에 들어온 날짜는 재고 행이 없어 쓰지 않습니다. 그 날짜는 앱을 다시 시작하거나 `POST /demo/api/seed`로 재고를 넣은 뒤에 씁니다. 사전 확보형 폭주, 통보형 초과, 중복 재전송과 취소 선도착이 이 날짜를 씁니다. 쓸 날짜가 없으면 요청을 보내지 않고 앱을 다시 시작하라고 안내합니다. 시드는 없는 행만 넣으므로, 데이터를 볼륨에 남기는 `docker compose`로 띄웠다면 `docker compose down -v`로 데이터를 지운 뒤 다시 시작하라고 함께 안내합니다(`mise run dev`는 종료할 때 데이터를 버리므로 다시 시작만 하면 됩니다). 유형 혼합은 가장 최근에 감지된 예약의 아직 초과된 날짜를, 초과 예약 취소는 가장 최근에 감지된 `GN-DLX-DBL`의 확정 초과 예약을 씁니다. 예약번호는 실행마다 새로 만듭니다(`DEMO-...`).
- 시나리오는 한 번에 하나만 실행합니다. 실행 중에 온 요청과 쓸 날짜나 예약이 없는 요청은 아무것도 보내지 않고 `executed: false`와 안내 `message`를 돌려줍니다.
- 장애를 켠 채널로 가는 스냅샷은 어댑터가 예외를 던지고, 발행기는 실패로 기록해 재시도합니다(구현 규칙 9). 장애 상태는 앱 메모리에만 있고 재시작하면 꺼집니다.

실행 결과(JSON):

```json
{
  "scenario": "notify-oversell",
  "executed": true,
  "stayDate": "2026-12-13",
  "message": "2026-12-13: CONFIRMED 5건",
  "requests": [
    {
      "action": "CREATE",
      "channelCode": "OTA_B",
      "channelReservationId": "DEMO-MJ4K2Q1A-1-01",
      "httpStatus": 200,
      "response": { "channelCode": "OTA_B", "channelReservationId": "DEMO-MJ4K2Q1A-1-01", "result": "CONFIRMED", "...": "..." },
      "path": "OVERSOLD",
      "inventoryVersion": 3,
      "startedMs": 0.4,
      "finishedMs": 31.2
    }
  ],
  "concurrent": true,
  "before": { "total": 2, "sold": 0, "version": 0 },
  "after": { "total": 2, "sold": 5, "version": 5 },
  "failingChannels": []
}
```

- `stayDate`, `before`, `after`는 아무것도 보내지 않았으면(`executed: false`) 뺍니다. 이때 `requests`는 빈 목록, `concurrent`는 `false`, `failingChannels`는 빈 목록입니다. `requests[].response`는 예약 API가 돌려준 본문 그대로입니다. 본문이 JSON 객체가 아니면 `{"rawBody": "<본문 문자열>"}`로 감쌉니다.
- `before`, `after`는 실행 전후 `stayDate`의 `GN-DLX-DBL` 재고 행입니다. 그 날짜에 재고 행이 없으면 뺍니다. `concurrent`는 요청을 한꺼번에 풀어 보냈는지, `failingChannels`는 실행이 끝난 시점에 장애를 켜 둔 채널입니다.
- `startedMs`, `finishedMs`는 요청을 풀어 보낸 시각부터 잰 각 요청의 시작과 끝(밀리초, 소수 첫째 자리)입니다. 콘솔 안에서 잰 값이라 네트워크 왕복이 들어 있습니다.
- `path`는 콘솔이 응답과 실행 뒤 DB를 대조해 정한 내부 경로이고, 흐름 그림이 이 값으로 요청을 움직입니다. `inventoryVersion`은 차감한 요청(`DEDUCTED`, `OVERSOLD`)이 재고 행을 바꿔 만든 버전으로, 같은 행의 잠금을 잡은 순서입니다. 예약의 숙박일 행에 기록된 값을 읽으므로 그 밖의 경로에는 없습니다. 취소의 복구는 버전을 따로 기록하지 않아 `RESTORED`에도 없습니다.
- 취소 경로(`RESTORED`, `REPLAYED`)는 요청이 아니라 실행 전체의 재고 버전 변화로 정합니다. 그래서 한 실행에 확정 예약 취소를 하나만 두고, 차감과 섞지 않습니다. 지금 시나리오가 모두 그렇습니다. "초과 예약 취소"는 `GN-DLX-DBL` 예약만 고릅니다.

| `path` | 뜻 | 정하는 근거 |
| --- | --- | --- |
| `DEDUCTED` | 확정, 1실 차감 | `CONFIRMED`이고 예약에 초과 표시가 없음 |
| `OVERSOLD` | 확정, 초과 감지 | `CONFIRMED`이고 예약에 초과 표시가 있음 |
| `REJECTED` | 거절, 키 행까지 롤백 | `REJECTED`(`SOLD_OUT` 등) |
| `REPLAYED` | 키 행의 저장된 응답 반환 | 같은 실행에서 이미 확정된 키, 또는 재고 행이 바뀌지 않은 취소 |
| `ALREADY_CANCELLED` | 거절, 이미 취소된 키 | `reason`이 `ALREADY_CANCELLED` |
| `CANCEL_RECORDED` | 취소 선도착만 기록 | 취소 뒤 예약 상태가 `CANCELLED_BEFORE_CREATE` |
| `RESTORED` | 취소, 1실 복구 | 취소이고 재고 행 버전이 올라감 |
| `REFUSED` | 요청 오류 | HTTP 200이 아님 |

Outbox 전달 현황(JSON):

```json
{
  "stayDate": "2026-12-13",
  "targets": [
    { "target": "OTA_B", "pending": 0, "failed": 1, "delivered": 0, "superseded": 4 },
    { "target": "ALERT", "pending": 0, "failed": 0, "delivered": 3, "superseded": 0 }
  ],
  "rows": [
    {
      "id": 23, "eventType": "INVENTORY_SNAPSHOT", "channelCode": "OTA_B", "version": 5, "available": 0,
      "status": "FAILED", "attemptCount": 1, "nextRetryAt": "2026-12-13T10:30:02.120Z", "createdAt": "2026-12-13T10:30:00.981Z"
    }
  ]
}
```

- 대상 날짜는 `GN-DLX-DBL` 재고 스냅샷 가운데 가장 최근 행(id 기준)의 숙박일입니다. 스냅샷이 하나도 없으면 `stayDate`를 빼고, `targets`는 모두 0, `rows`는 빈 목록입니다.
- `targets`는 `DIRECT`, `PARTNER`, `OTA_A`, `OTA_B`, `ALERT`(운영 알림) 순서로 늘 다섯 개이고, 그 날짜 `GN-DLX-DBL`의 재고 스냅샷과 운영 알림을 모두 상태별로 셉니다. 운영 알림은 그 날짜에 묵는 `GN-DLX-DBL` 예약의 초과 알림입니다. 다른 날짜나 다른 객실 타입의 행은 넣지 않습니다.
- `rows`는 같은 범위의 행을 최신순(id 내림차순)으로 최대 20건 보여 줍니다. `channelCode`, `version`, `available`은 재고 스냅샷에만 있고 알림에는 없습니다. `nextRetryAt`과 `deliveredAt`은 값이 있을 때만 있습니다.
- `attemptCount`는 실패한 전송 횟수입니다. 재시도가 성공해도 늘지 않습니다. `SUPERSEDED`는 같은 채널에 더 새 버전이 있어 보내지 않고 끝낸 행입니다.
- 집계와 행 목록은 잠금 없는 한 문장으로 읽어, 같은 순간의 상태입니다.

예약 API 호출 자체가 실패하면(연결 5초, 응답 30초 제한) 콘솔은 결과를 만들지 않고 500(Spring 기본 오류 응답)으로 끝납니다. 한꺼번에 보낸 요청 중 이미 앱에 도착한 것은 예약 API가 처리한 그대로 남고, 콘솔은 그 결과를 보여 주지 않습니다. 실행 잠금은 풀리므로 다음 버튼은 바로 누를 수 있습니다. 콘솔은 같은 앱에 보내므로 앱이 떠 있는 동안에는 이 경우가 생기지 않는다고 보고 따로 안내하지 않습니다.

## 시나리오별 기대 응답

테스트가 확인할 응답을 [검증 시나리오](scenarios.md) 이름으로 정리했습니다.

| 시나리오 | 기대 응답 |
| --- | --- |
| 사전 확보형 오버부킹 0건 | 200 `CONFIRMED` 10건, 200 `REJECTED`/`SOLD_OUT` 90건, 그 외 0건 |
| 통보형 초과 감지와 알림 | 200 `CONFIRMED` 5건. `OVERBOOKING_DETECTED` 3건, 각 이벤트에 예약·채널·`dates[]` 포함. 초과가 생긴 버전부터의 스냅샷 `available` 0 |
| 재배정 후보 제안 | 후보 조회 결과가 등급 순이거나 빈 목록 |
| 알림의 재배정 후보 | 발행된 알림의 `candidates`가 발행 시점 재고 기준 등급 순이거나 빈 배열 |
| 유형 혼합 | 200 `REJECTED`/`SOLD_OUT` |
| 겹치는 연박 경합 | 취소 200 `status: CANCELLED`, 통보형 생성 200 `CONFIRMED`, 사전 확보형 생성 200 `CONFIRMED` 또는 `REJECTED`/`SOLD_OUT`. 5xx 0건 |
| 거절 시 롤백 | 200 `REJECTED`/`SOLD_OUT`, 키 행·재고 변화·Outbox 없음 |
| 동시 중복 멱등성 | 200 `CONFIRMED` 5건, 본문 모두 같음 |
| 생성·취소 동시 도착 | 생성은 `CONFIRMED` 또는 `ALREADY_CANCELLED`, 취소는 `status: CANCELLED`. 최종 상태 취소, 재고 원래 값 |
| 거절과 취소의 동시 도착 | 생성 200 `REJECTED`/`SOLD_OUT`, 취소 200 `status: CANCELLED`. 재고가 생긴 뒤 같은 키의 생성 200 `REJECTED`/`ALREADY_CANCELLED` |
| 순차 재전송 멱등성 | 200 `CONFIRMED` 5건, 본문 모두 같음 |
| 페이로드 불일치 | 409 `PAYLOAD_MISMATCH` |
| 채널 간 같은 예약번호 | 두 채널의 생성 모두 200 `CONFIRMED`, 한 채널의 취소 200 `status: CANCELLED` |
| 취소 선도착 | 취소 200 `status: CANCELLED`, 뒤늦은 생성 200 `REJECTED`/`ALREADY_CANCELLED` |
| 취소 후 늦은 중복 생성 | 200 `REJECTED`/`ALREADY_CANCELLED` |
| 중복 취소 | 200 `status: CANCELLED` 3건, 본문 모두 같음 |
| 입력 경계 | 400 `INVALID_STAY_RANGE`, `STAY_TOO_LONG` 또는 `VALIDATION_FAILED`(100자를 넘거나 허용하지 않는 문자가 든 채널 예약번호) |
| 미개방 날짜 (사전 확보형) | 200 `REJECTED`/`INVENTORY_NOT_OPEN` |
| 미개방 날짜 (통보형) | 200 `CONFIRMED`, 알림 1건(`kind: INVENTORY_NOT_OPEN`) |
| 연박 감지 알림 1건 | 200 `CONFIRMED`, 알림 1건. `dates[]`는 첫째 날(`kind: OVERSOLD`, `oversoldBy: 1`)과 둘째 날(`kind: INVENTORY_NOT_OPEN`) 두 항목 |
| 초과 상태의 취소 | 200 `status: CANCELLED`, 스냅샷 `available`은 여전히 0 |
| 미개방 날짜가 섞인 연박 취소 | 생성 200 `CONFIRMED`, 알림 1건(둘째 날 `kind: INVENTORY_NOT_OPEN`). 취소 200 `status: CANCELLED` |
| 연박 원자성 | 200 `REJECTED`/`SOLD_OUT`, `failedStayDate`는 둘째 날 |
| 거절의 재평가 | 첫 요청 `SOLD_OUT`, 재고가 생긴 뒤 같은 키 요청 `CONFIRMED` |
