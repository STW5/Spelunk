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

## Java와 Spring Boot

- Gradle에서 Java 17을 최소 실행 버전으로 유지합니다.
- Spring Boot로 웹·CLI·MCP의 설정, 컴포넌트 연결, 실행 수명주기를 관리합니다. 웹 입력과 HTTP 응답은 Spring MVC 경계에서 다룹니다. MCP stdio는 공식 Java MCP SDK를 사용하고 표준 출력에는 프로토콜 메시지를 보냅니다.
- Java 호출 분석, MyBatis 분석, 조회 모델은 순수 Java로 구성합니다. 정적 분석은 JUnit 테스트와 공개 데모 데이터로 검증하고, 저장소와 MCP는 애플리케이션 통합 테스트에서 확인합니다.

공개 JPetStore 소스 또는 합성 픽스처를 이슈, PR, 테스트 로그에 사용합니다. 사내 코드와 스키마, 계정 정보는 사내 승인 절차에 따릅니다.
