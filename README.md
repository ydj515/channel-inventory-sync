# 멀티 채널 재고 동기화: 막을 수 있는 채널은 막고, 막을 수 없는 채널은 감지한다

작성자: 유동진

## 개요

숙박 운영사가 같은 재고를 판매 방식이 다른 여러 채널에 동시에 팔 때 생기는 오버부킹을 다룹니다. 남은 방 하나를 두 요청이 동시에 잡는 경합은 출발점일 뿐이고, 핵심은 두 종류의 채널을 구분하는 데 있습니다.

- **사전 확보형 채널**(자사 예약, 직접 연동): 판매 전에 재고를 묻습니다. 오버부킹을 막습니다.
- **통보형 채널**(OTA): 확정된 예약을 통보하므로 서비스가 거절할 수 없습니다. 통보를 받는 즉시 초과를 감지하고, 모든 채널에 잔여 0을 발행해 추가 판매 차단을 요청하며, 운영자에게 재배정 후보를 담은 알림을 보냅니다.

목표는 운영자가 체크인 직전에야 오버부킹을 발견하고 예약 목록과 채널 화면을 손으로 대조하는 일을 줄이는 것입니다. 기능 수보다 두 가지에 집중합니다. 재고 정합성을 실제 DB 테스트로 증명하는 것, 그리고 감지 지연과 차단 지연을 부하 상태에서 실측하는 것입니다.

문제 정의, 운영 지표, 도메인 가정, 범위 판단, 한계는 [문제 정의와 설계](docs/design.md)에 있습니다.

## 증명 범위

실제 OTA 연동은 범위 밖이므로, 이 프로젝트가 테스트로 증명하는 범위와 외부 조건에 달린 범위를 나눕니다.

| 항목 | 증명 범위 | 증명 방법 |
| --- | --- | --- |
| 사전 확보형 초과 판매 방지 | 서비스 안에서 완전히 보장 | 실제 PostgreSQL 동시성 테스트 |
| 중복·순서 역전 처리 | 서비스 안에서 완전히 보장 | 같은 키의 동시·역순 요청 테스트 |
| 통보형 초과 감지 | 통보 수신과 같은 트랜잭션에서 감지 이벤트 기록 | 동시 통보 테스트와 Outbox 행 확인 |
| 채널 재고 동기화 | 최신 버전 스냅샷이 모든 채널에 전달됨 | 장애를 주입한 fake 수신기의 최종 상태 |
| 실제 OTA 판매 차단 | 증명하지 않음. 채널의 반영 정책과 지연에 달림 | 운영 지표의 차단 지연으로 관측 |
| 운영자 확인 업무 감소 | 개선 가설. 실운영 효과는 측정하지 않음 | 운영 화면 시연, 알림 페이로드 필드 |
| 부하 상태의 정합성과 지연 | 측정한 부하 조건 안에서만 확인 | k6 부하 테스트 후 DB 대조 쿼리, 감지·차단 지연 실측 |

## 핵심 검증 시나리오

아래 시나리오가 이 프로젝트의 완료 기준입니다. "실행 용이성" 외에는 모두 실제 DB(Testcontainers)에서 도는 자동화된 테스트로 재현되며, 멱등성·입력 경계 등 나머지 시나리오는 [검증 시나리오](docs/scenarios.md)에 있습니다.

| 시나리오 | 검증 방법 | 통과 조건 |
| --- | --- | --- |
| 사전 확보형 오버부킹 0건 | 재고 10실에 사전 확보형 동시 요청 100건 | 확정 정확히 10건, 거절 90건 모두 SOLD\_OUT, 시스템 오류 0건 |
| 통보형 초과 감지와 알림 | 잔여 2실에 통보형 동시 통보 5건 | 5건 모두 수신 확인, 감지 이벤트 정확히 3건, 각 이벤트에 예약·채널·감지 날짜 포함, 채널 스냅샷 잔여 0 |
| 재배정 후보 제안 | 초과 날짜에 상위 객실 타입의 잔여가 있는 경우와 없는 경우 | 있으면 전 숙박일에 잔여가 있는 타입만 등급 순으로, 없으면 "후보 없음" 표시. 후보는 알림을 발행할 때 조회해 담음 |
| 유형 혼합 | 통보형으로 초과 판매된 뒤 같은 날짜에 사전 확보형 요청 | SOLD\_OUT으로 거절, 재고 변화 없음 |
| 거절 시 롤백 | 재고 부족으로 거절된 사전 확보형 요청 뒤 테이블 확인 | 예약 행, 재고 변화, Outbox 이벤트가 모두 없음 |
| 동시 중복 멱등성 | 재고가 충분한 상태에서 같은 키로 동시에 5건 전송 | 5xx 0건, 재고 차감 1회, 모두 같은 응답 |
| 생성·취소 동시 도착 | 같은 키의 생성과 취소를 동시에 전송 | 처리 순서와 관계없이 최종 상태는 취소, 재고는 원래 값 |
| 동기화 무유실 | 발행 실패, 역순 전달, 한 채널만 실패, 늦은 커밋, 발행 도중 중단을 주입 | 모든 채널에 최신 버전의 재고가 남음 |
| 실행 용이성 | 새로 clone한 환경에서 실행 | `docker compose up` 한 번과 테스트 명령 한 번으로 재현 |

## 실행 방법

### 앱과 운영 화면 (Docker와 bash, curl 필요)

```bash
docker compose up -d --wait
```

```bash
demo/notify-overbooking.sh
```

- 첫 명령은 PostgreSQL과 앱을 띄웁니다. 앱 이미지는 `Dockerfile`이 컨테이너 안에서 빌드하므로 JDK가 없어도 됩니다. 앱은 DB가 healthy가 된 뒤 시작하고, `--wait`는 앱의 healthcheck(지표 조회 API가 200)까지 기다립니다. 이미지 이름이 고정이라, 코드를 바꾼 뒤에는 `docker compose up -d --build --wait`로 다시 빌드합니다.
- 두 번째 명령은 "통보형 초과 감지와 알림" 상황을 만듭니다. compose DB를 시연 시작 상태로 초기화하고(예약, 재고, Outbox 행을 모두 지움), 잔여 2실인 내일 날짜에 통보형 통보 5건을 동시에 보냅니다.
- 그 뒤 http://localhost:8080/ops 에서 알림 3건, 재고 격자, 감지·차단 지연을 봅니다. 알림 목록은 5초마다 새로 고칩니다.
- `docker compose down`으로 내립니다. 데이터는 볼륨에 남습니다.

### 시나리오 콘솔 (mise와 Docker 필요)

```bash
mise run dev
```

- http://localhost:8080/demo 에서 버튼을 누르면 콘솔이 채널 역할로 예약 API에 실제 요청을 보내고, 옆에 띄운 운영 화면이 결과를 보여 줍니다. 버튼은 사전 확보형 폭주, 통보형 초과, 유형 혼합, 초과 예약 취소, 중복 재전송과 취소 선도착, 채널 장애 켜고 끄기입니다.
- 시작할 때 일회용 PostgreSQL에 지점, 객실 타입 4개, 채널 4개, 오늘부터 14일치 재고를 넣습니다. 행을 지우지 않으므로 새 상황이 필요한 버튼은 아직 쓰지 않은 날짜를 하나씩 씁니다. 날짜를 다 쓰면 앱을 다시 시작합니다.
- 콘솔은 `reservation.demo.enabled`(환경 변수 `RESERVATION_DEMO_ENABLED`)를 켠 앱에만 있습니다. 기본값은 꺼짐이고, `mise run dev`가 켭니다.

### 테스트 (mise와 Docker 필요)

- [mise](https://mise.jdx.dev/) 2026.9.18 이상: JDK(Temurin 21.0.13.1)와 부하 테스트용 k6 2.4.0을 `mise.toml`과 `mise.lock`에 고정된 버전으로 설치합니다. Gradle은 wrapper를 씁니다.
- Docker: 통합 테스트와 로컬 실행이 Testcontainers로 PostgreSQL을 띄웁니다.

### 명령

```bash
mise install
```

```bash
mise run verify
```

```bash
mise run dev
```

| 명령 | 하는 일 |
| --- | --- |
| `mise run verify` | 전체 품질 게이트. ktlint, detekt, 통합 테스트, Konsist, Kover(라인 80%, 분기 70%). CI도 같은 명령을 실행합니다. |
| `mise run test` | 테스트만 실행 |
| `mise run lint`, `mise run format` | ktlint와 detekt 검사, ktlint 자동 정렬 |
| `mise run dev` | 일회용 PostgreSQL 컨테이너와 함께 앱을 `localhost:8080`에서 실행하고 시나리오 콘솔(`/demo`)을 켬. 시작할 때 시연 데이터를 넣고, 종료하면 데이터가 사라집니다. |
| `mise run db:up`, `mise run db:down` | `compose.yaml`의 PostgreSQL만 띄움. 내릴 때는 앱 서비스도 함께 내림. 데이터는 볼륨에 남습니다. |
| `mise run load:app`, `mise run load <L1\|L1B\|L2\|L3>` | 부하 테스트. 절차와 주의 사항은 [부하 테스트 실측](docs/load-test.md#다시-측정하기)에 있습니다. |

mise 없이 실행하려면 JDK 21을 설치한 뒤 `./gradlew check`로 같은 검사를 돌릴 수 있습니다.

## API

| 엔드포인트 | 용도 |
| --- | --- |
| `POST /api/v1/channels/{channelCode}/reservations` | 예약 생성 |
| `POST /api/v1/channels/{channelCode}/reservations/{channelReservationId}/cancel` | 예약 취소 |
| `GET /api/v1/inventory?roomTypeCode=&from=&to=` | 재고 조회 (최대 31일) |
| `GET /api/v1/ops/metrics` | 감지 지연, 차단 지연 지표 |
| `GET /ops` | 운영 화면 (읽기 전용) |
| `GET /demo` | 시나리오 콘솔. `reservation.demo.enabled`를 켠 앱에만 있음 |

재고 기반 거절도 200으로 반환하고 결과는 본문의 `result`와 `reason`으로 구분합니다. 409는 확정된 키에 다른 페이로드가 온 경우에만 씁니다. 응답 형식, 오류 코드, 내부 이벤트는 [API 계약](docs/api-contract.md)에 있습니다.

## 기술 스택

| 영역 | 선택 | 이유 |
| --- | --- | --- |
| 언어와 런타임 | Kotlin 2.3, JDK 21 (Temurin) | 작성자가 지정했고, 기존에 쓰던 개발 표준 가이드(`.dev-standards/`)를 그대로 적용할 수 있는 조합입니다. JDK는 패치가 이어지는 Temurin 배포판을 씁니다. ([의사결정 기록](docs/ai-usage/design-conversation-log.md#4-구현-준비)) |
| 프레임워크 | Spring Boot 4.1. 쓰기 경로는 `JdbcClient` | Spring Boot 3.5는 무료 지원이 끝나 4.1을 골랐습니다. 쓰기 경로는 JPA와 같은 트랜잭션에 섞으면 1차 캐시와 DB 상태가 어긋나므로 `JdbcClient`로 통일했습니다. ([구현 규칙](docs/implementation-rules.md) 8) |
| 저장소 | PostgreSQL 17 (READ COMMITTED), Flyway | 조건부 UPDATE가 잠금 대기 뒤 최신 커밋 행으로 조건을 다시 평가하고 gap lock이 없습니다. ([도메인 가정](docs/design.md#도메인-가정)) Flyway는 스키마를 마이그레이션 파일로 고정하는 데 씁니다. |
| 운영 화면 | Thymeleaf, htmx, Pico.css (같은 앱에서 서버 렌더링) | 화면 하나를 위해 별도 프론트엔드 앱을 두면 서비스, 빌드, 프록시 설정이 늘어납니다. ([범위 판단](docs/design.md#범위-판단)) |
| 테스트 | JUnit 6 (Jupiter), Testcontainers, k6 (부하) | 락과 롤백 동작은 실제 PostgreSQL에서 돌려야 확인됩니다. 통합 테스트는 수십~수백 건 규모라 지속 부하는 k6로 따로 잽니다. ([범위 판단](docs/design.md#범위-판단)) |
| 품질 게이트 | ktlint, detekt, Konsist, Kover, GitHub Actions | `mise run verify` 하나로 로컬과 CI가 같은 검사를 돌립니다. ([의사결정 기록](docs/ai-usage/design-conversation-log.md#4-구현-준비)) |

## 문서

| 문서 | 내용 |
| --- | --- |
| [제출 요약](docs/summary.md) | 문제, 만든 것, 검증과 실측 결과, AI 활용을 한 장으로 줄인 문서 |
| [문제 정의와 설계](docs/design.md) | 운영 시나리오, 근본 원인, 운영 지표, 도메인 가정, 범위 판단, 한계와 확장 경로 |
| [구현 규칙](docs/implementation-rules.md) | 진입 패턴, 락 순서, 거절 롤백 등 불변 규칙 11개와 금지 사항 |
| [결정 기록 (ADR)](docs/adr/README.md) | 규칙별 맥락, 검토한 대안, 지키는 테스트와 측정, 전환 조건 |
| [검증 시나리오](docs/scenarios.md) | 통합 테스트 하나에 대응하는 전체 시나리오 |
| [API 계약](docs/api-contract.md) | 상태 코드, 응답 본문, 오류 코드, 내부 이벤트 |
| [부하 테스트 실측](docs/load-test.md) | L1~L3 부하에서의 정합성 판정, 차단 지연과 응답 시간, 측정 환경과 한계 |
| [작업 단위](tasks/README.md) | 작업 순서, 진행 상황, 테스트 우선 커밋 규칙 |
| [AI 활용과 검토 과정](AI_USAGE.md) | AI에 맡긴 것과 작성자가 결정한 것, AI 오류, 의사결정 기록 |
