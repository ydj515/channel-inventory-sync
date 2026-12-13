# Repository Guidelines

에이전트가 작업을 시작할 때 먼저 읽는 문서입니다. 설계, 구현 규칙, 작업 절차의 본문은 아래 정본 문서에 있습니다. 이 파일의 요약이 정본과 다르면 정본을 따르고 불일치를 보고합니다. 실행 판단, 명령, 언어는 이 파일이 직접 정합니다.

## 정본 문서

| 문서 | 내용 |
| --- | --- |
| `README.md` | 개요, 증명 범위, 핵심 검증 시나리오, 실행 방법 |
| `docs/design.md` | 문제 정의, 도메인 가정, 범위 판단, 한계 |
| `docs/implementation-rules.md` | 불변 규칙 11개와 금지 사항 |
| `docs/adr/` | 규칙별 결정 근거(맥락, 검토한 대안, 지키는 장치) |
| `docs/scenarios.md` | 전체 검증 시나리오 |
| `docs/api-contract.md` | API와 내부 이벤트 계약 |
| `docs/load-test.md` | 부하 테스트 실측과 재측정 방법 |
| `tasks/README.md` | 작업 순서, 진행 절차, 의도된 실패 커밋 규칙 |
| `AI_USAGE.md`, `docs/ai-usage/` | AI 활용 기록과 작업 기록 양식 |

## 규칙 계층

- **불변 규칙**: `docs/implementation-rules.md`. 바꾸거나 우회하려면 작성자의 명시적 승인이 필요합니다. 구현이 규칙을 지킬 수 없거나 DB가 전제와 다르게 동작하면 멈추고 보고합니다. 승인된 변경은 그 문서와 `AI_USAGE.md`에 기록합니다.
- **위임 규칙**: 패키지 구조, 네이밍, 테스트 픽스처는 아래 공유 가이드를 따르되 에이전트가 판단합니다.

## 실행 판단

작업을 어떻게 실행할지는 에이전트가 작업마다 스스로 정합니다. 묻지 않고 정하되, 정한 것과 이유를 한 줄로 밝히고 진행합니다.

| 판단 항목 | 기본 동작 |
| --- | --- |
| subagent와 worktree | 작업마다 메인이 판단합니다 |
| 동시 subagent 수 | 숫자를 정해 두지 않고 호스트 기본 한도를 씁니다 |
| 모델과 effort | 설정된 기본값을 유지합니다. 작성자가 지정한 경우에만 바꿉니다 |
| 직접 수행할 때의 모델 | 현재 세션의 모델을 그대로 씁니다 |
| 작업 공간 통합 | 격리된 곳에서 쓴 결과는 작업 브랜치에 통합한 뒤에 완료로 기록합니다 |

- 복잡도, 영향 범위, 독립적으로 나눌 수 있는 작업 수, 같은 파일을 건드릴 가능성, 검증 필요성을 봅니다. 파일 개수만으로 정하지 않습니다.
- 범위가 작거나 서로 얽힌 수정은 직접 하고, 넓은 조사나 서로 독립인 구현은 위임할 수 있습니다. worktree는 쓰는 쪽이 동시에 둘 이상이거나 대안을 실험할 때만 씁니다.
- 다음 경우에는 멈추고 묻습니다. 기준 커밋이나 커밋하지 않은 변경의 포함 여부가 분명하지 않을 때, 기본값이 아닌 모델이나 effort가 필요할 때, 작성자의 변경을 버려야 할 때입니다. worktree와 브랜치 삭제는 요청이 있을 때만 합니다.

## 프로젝트 구조

- `src/main/kotlin/com/channelsync/reservation/`: 애플리케이션 코드
- `src/test/kotlin/com/channelsync/reservation/`: 테스트. 통합 테스트는 Testcontainers PostgreSQL을 씁니다.
- `config/detekt/`: 정적 분석 설정
- `compose.yaml`, `Dockerfile`, `demo/`: PostgreSQL과 앱 실행, 운영 화면 시연 스크립트
- `load-test/`: k6 시나리오, 실행 스크립트(`run.sh`), 대조 쿼리(`verify/`), 원자료(`results/`)
- `tasks/`: 작업 단위 정의
- `.claude/agents/`: 리뷰어. `concurrency-reviewer`는 구현 규칙 준수, `spec-reviewer`는 API 계약과 시나리오 assertion을 구현 후 작업마다 봅니다. `doc-drift-reviewer`는 변경 범위의 코드와 문서가 어긋난 곳을 양방향으로 봅니다.
- `.claude/skills/`: `task-cycle`은 작업 하나를 `tasks/README.md`의 진행 절차대로 진행하는 진입점입니다. 위임과 worktree는 작업마다 스스로 판단하고, 작성자가 주체인 단계 앞에서 멈춥니다. `drift-review`는 PR을 열거나 main에 push하기 직전에 코드와 문서의 어긋남을 리뷰받고 고치는 진입점입니다. PR의 작업량과 시점은 에이전트가 정하고, 그 직전에 한 번 부릅니다.
- `.githooks/`: git 훅. `post-commit`은 `Resolves-Expected-Failure:` 트레일러가 붙은 커밋에서 Codex 리뷰를 백그라운드로 시작합니다. 결과를 읽어 반영하고 재리뷰하는 일은 AI가 이어서 합니다(`tasks/README.md` 4단계의 Codex 반영 루프). 훅은 `node`와 설치된 Codex 플러그인이 있어야 리뷰를 시작하고, 없으면 건너뜁니다.
- `.github/workflows/ci.yml`: main과 PR에서 `mise run ci`를 실행합니다.

## 명령

명령을 실행하기 전에 용도를 밝히고, 아래에 없는 명령은 만들지 않습니다.

- `mise run lint`: ktlint, detekt
- `mise run test`: 전체 테스트 (Docker 필요)
- `mise run verify`: lint, 테스트, Konsist, Kover(라인 80%, 분기 70%). 작업 완료의 기준입니다. `mise run ci`는 이 명령의 별칭입니다.
- `mise run format`: ktlint 자동 정렬
- `mise run dev`, `mise run db:up`, `mise run db:down`: 로컬 실행
- `mise run load:app`, `mise run load <L1|L1B|L2|L3>`: 부하 테스트. `db:up`의 PostgreSQL에 앱을 붙여 띄우고, 시나리오마다 초기화, k6 실행, 대조 쿼리를 돌립니다(작업 07).
- `git config core.hooksPath .githooks`: `.githooks/`의 훅을 연결합니다. 클론마다 한 번 실행합니다.

## 언어

- 한국어: 커밋, PR, README와 `docs/`, `tasks/`
- 영어: 식별자, 코드 주석, 로그, 예외 메시지
- 원문 유지: `Expected-Failure:` 같은 트레일러 키, 명령과 파일명
- 테스트 이름에는 `docs/scenarios.md`의 시나리오 이름을 그대로 넣습니다.

## 상황별 가이드

경로는 `.dev-standards/standards/` 기준이며, 해당하는 것만 읽습니다.

| 상황 | 가이드 |
| --- | --- |
| 코드 수정 전 | `base.md` |
| 브랜치 시작, 병렬 작업 | `workflows/branch.md`, `workflows/worktree.md` |
| 커밋, PR 작성 | `workflows/commit.md`, `workflows/pr.md` |
| Kotlin 코드 | `languages/kotlin.md` |
| Spring 코드 | `frameworks/spring.md`. 쓰기 경로는 JPA 예시 대신 `JdbcClient`를 씁니다(구현 규칙 8). |
| 운영 화면 | `frameworks/thymeleaf.md` |
| 패키지 경계 | `architectures/layered-clean.md` |
| 빌드, 런타임 설정 | `build-tools/gradle.md`, `runtime/mise.md` |
| 분석 도구 설정 | `tools/languages/kotlin/` |
