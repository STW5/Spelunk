# Spelunk 작업 흐름

## 이슈, 브랜치, PR

- 이슈와 PR 제목은 [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/)의 `type(scope): 목적` 형식을 씁니다. 유형은 `feat`, `fix`, `docs`, `test`, `refactor`, `build`, `ci`, `chore`, `perf`, `style` 중에서 고릅니다. 범위는 변경한 기능에 따라 `analyzer`, `mcp`, `storage`, `workflow`처럼 정합니다.
- 이슈에는 [PRD](prd.md) 기능이나 마일스톤, 작업 범위, 완료 기준, 검증 방법, 선행 이슈를 적습니다.
- 브랜치 이름은 `issue/<번호>-<짧은 영문 이름>` 형식을 씁니다. 예시는 `issue/1-static-analysis`입니다. 병렬 작업은 각 브랜치의 worktree에서 진행합니다.
- 확인 가능한 변경이 생기면 Draft PR을 올립니다. PR 본문에 `Closes #<번호>`, 필요한 선행 PR, 실행한 검증과 남은 항목을 적습니다.
- 리뷰어는 완료 기준, 근거 위치, 회귀 가능성과 검증을 확인합니다. 조치가 필요한 리뷰를 반영하고 테스트를 다시 실행한 뒤 병합합니다.

## 커밋

커밋 제목에도 `type(scope): 목적`을 씁니다. 본문에는 변경 이유와 선택한 접근을 적고 Lore 트레일러로 이슈와 검증을 연결합니다.

```text
fix(analyzer): 분석 루트의 소스만 근거로 사용

파일 탐색과 타입 해석에 같은 소스 범위를 적용해 분석 결과의 재현성을 높인다.

Refs: #1
Confidence: high
Scope-risk: narrow
Tested: 분석 루트 경계 회귀 테스트와 JPetStore 검증
```

`Constraint`, `Rejected`, `Directive`, `Not-tested` 트레일러는 이후 작업에 필요한 결정이나 검증 공백이 있을 때 추가합니다.

로컬 커밋에서 제목 형식을 확인하려면 `git config --local core.hooksPath .githooks`로 저장소 훅을 활성화합니다. GitHub의 `PR conventions` 검사는 PR 제목, 브랜치와 이슈 연결, 문서 영향 기록을 확인합니다.

## 문서 갱신

실행법과 설정은 README, 요구사항과 마일스톤은 PRD, 현재 구조는 [아키텍처 문서](docs/architecture.md), 협업 규칙은 이 파일에 반영합니다. PR의 `## 문서 영향`에 `갱신: README.md, docs/architecture.md` 또는 `없음: 내부 구현 변경으로 사용법에 영향이 없음`처럼 적습니다.

패키지 경계, 외부 연동, 데이터 형식처럼 후속 작업에 영향을 주는 설계 결정은 [별도 ADR](docs/adr/)에 기록합니다. 번호가 붙은 새 Markdown 파일에 당시 제약, 선택의 근거, 검토한 대안과 절충점, 검증 결과를 적고 관련 이슈와 PR에서 링크합니다.

## Claude Code 세션 설정

### 설정 범위

- 저장소 설정은 루트 `CLAUDE.md`, `.claude/settings.json`, `.claude/hooks/`, `.claude/rules/`입니다. 이 파일들은 커밋합니다.
- `CLAUDE.md`는 `@AGENTS.md`를 공통 작업 지침으로 불러오고 Claude 전용 명령만 짧게 덧붙입니다.
- `AGENTS.md`와 [아키텍처 문서의 변경 기준](docs/architecture.md#변경-기준)은 다른 도구와 사람도 읽는 공통 기준입니다. `.claude/rules/`는 Claude가 해당 경로를 편집할 때 확인할 항목만 담고 공통 기준은 링크로 참조합니다.
- 개인 설정은 `CLAUDE.local.md`와 `.claude/settings.local.json`에 둡니다. 두 파일은 Git에서 제외합니다.
- 홈의 `~/.claude` 설정은 저장소 작업에서 바꾸지 않습니다.

| 규칙 파일 | 로드 범위 |
| --- | --- |
| `java-code.md` | `src/main/java/**/*.java`, `src/test/java/**/*.java`, `build.gradle` |
| `static-analysis.md` | `spelunk/analysis` 소스·테스트, `src/main/resources/spelunk/analysis/`의 PHP 작업기, `src/test/resources/`, `examples/` |
| `storage-and-models.md` | `spelunk/application`, `spelunk/storage`, `spelunk/llm` 소스·테스트, `characterization/` |
| `web.md` | `spelunk/web` 소스·테스트, `src/main/resources/static/`, `application.properties` |

### 요구 사항

- 저장소 훅은 `PATH`의 Python 3(`python3`)로 실행합니다. 표준 라이브러리만 씁니다.
- `.env` 편집 차단 훅은 `onFailure: "block"`을 씁니다. 이 설정은 Claude Code v2.1.295 이상에서 동작합니다.

### 세션 시작

worktree 루트에서 아래 명령을 실행합니다. Herdr 패널도 작업 디렉터리를 worktree 루트로 맞추고 같은 명령을 씁니다.

```bash
claude --model claude-opus-5-5 --effort medium --setting-sources project,local
```

`--setting-sources project,local`은 사용자 설정을 빼고 저장소 설정과 개인 로컬 설정만 읽습니다. 관리형 정책 설정은 항상 적용됩니다.

### 로드 확인

- `/hooks`에서 `.claude/settings.json`의 PreToolUse 훅과 PostToolUse 훅을 확인합니다.
- `/context all`의 Memory files에서 `CLAUDE.md`와 `AGENTS.md`를 확인합니다.
- `.claude/rules/`의 파일은 `paths`가 있어 세션 시작 때 로드되지 않습니다. 범위에 맞는 소스를 Read로 연 뒤 Claude에게 자동 로드된 규칙 파일 이름과 항목을 물어 확인합니다.
- `/memory`는 지침 파일을 열람하고 편집할 때 씁니다.

### 훅과 권한 규칙

- PreToolUse 훅은 Edit, Write, MultiEdit, NotebookEdit가 `.env` 또는 `.env.*`를 쓰려 하면 exit 2로 막습니다. 어느 깊이의 경로든, 심볼릭 링크 대상이든 같습니다.
- 공유용 `.env.example`은 편집할 수 있습니다.
- 차단 메시지에는 파일 내용이나 값을 넣지 않습니다.
- PreToolUse 훅의 `onFailure: "block"`은 Python이 없거나 훅이 오류를 내거나 시간을 넘기면 편집을 막습니다.
- PostToolUse 훅은 같은 편집 도구가 끝날 때마다 실행합니다. 스크립트가 이 프로젝트의 `.claude/settings.json`과 `.claude/settings.local.json`만 골라 JSON 문법을 확인합니다.
- JSON이 잘못되면 편집은 이미 적용된 상태입니다. 훅은 exit 2로 위치와 수정 안내를 돌려줍니다. Gradle이나 코드는 실행하지 않습니다.
- `permissions.deny`의 `Edit(/**/.env)`는 Claude Code 내장 권한 검사로 일반 `.env` 편집을 막습니다. 내장 검사가 인식하는 셸 편집과 리디렉션도 포함됩니다.
- 셸 명령이 다른 프로그램을 거쳐 파일을 간접적으로 열면 훅과 권한 규칙이 잡지 못합니다.
- 훅 명령은 따옴표로 감싼 `$CLAUDE_PROJECT_DIR`로 프로젝트 루트에 고정합니다. 제한 시간은 5초입니다.

### 애플리케이션 실행기와의 구분

Spelunk 애플리케이션의 `ClaudeRuleModel`은 개발 세션과 별개입니다. 이 실행기는 빈 임시 디렉터리에서 사용자·프로젝트·로컬 설정 없이 `claude`를 실행합니다. 그래서 개발용 훅과 `CLAUDE.md`를 읽지 않습니다.

### 공식 문서

- [Hooks](https://code.claude.com/docs/en/hooks)
- [Permissions](https://code.claude.com/docs/en/permissions)
- [Settings](https://code.claude.com/docs/en/settings)
- [Memory](https://code.claude.com/docs/en/memory)

## Java와 Spring Boot

- Gradle에서 Java 17을 최소 실행 버전으로 유지합니다.
- Spring Boot로 웹·CLI·MCP의 설정, 컴포넌트 연결, 실행 수명주기를 관리합니다. 웹 입력과 HTTP 응답은 Spring MVC 경계에서 다룹니다. MCP stdio는 공식 Java MCP SDK를 사용하고 표준 출력에는 프로토콜 메시지를 보냅니다.
- Java 호출 분석, MyBatis 분석, 조회 모델은 순수 Java로 구성합니다. 정적 분석은 JUnit 테스트와 공개 데모 데이터로 검증하고, 저장소와 MCP는 애플리케이션 통합 테스트에서 확인합니다.

공개 JPetStore 소스 또는 합성 픽스처를 이슈, PR, 테스트 로그에 사용합니다. 사내 코드와 스키마, 계정 정보는 사내 승인 절차에 따릅니다.
