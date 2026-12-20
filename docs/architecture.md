# Spelunk 아키텍처

| 구성 | 책임 | 구현 단계 |
| --- | --- | --- |
| 정적 분석 코어 | JavaParser, JDK XML 파서, PHP Tokenizer로 언어별 진입점, 호출과 근거를 추출합니다. 테이블 분석은 MyBatis SQL에 적용합니다. | M1 · W3 · W4 |
| 로컬 저장 | 분석 그래프와 호출 이력을 SQLite에 저장합니다. | M2 |
| 실행 애플리케이션 | Spring Boot에서 웹과 운영 CLI·MCP 모드의 실행 수명주기와 설정을 관리합니다. | M2 · W1 |
| 규칙 검증 | JUnit에서 수집한 관찰값과 규칙 기대값을 비교해 판정과 근거를 기록합니다. | M4 |
| 실행 관찰 비교 | 스캔·진입점에 저장한 관찰값을 정적 호출 쌍 및 MyBatis 쓰기 근거와 비교합니다. | [이슈 #24](https://github.com/STW5/Spelunk/issues/24) |
| 웹 조회 | Spring MVC가 프로젝트 목록과 선택한 프로젝트의 HTTP 조회 API를 제공합니다. | W1 · W2 |
| MCP 전송 | 공식 Java MCP SDK로 stdio 도구를 제공합니다. 표준 출력은 프로토콜에 사용합니다. | M2 |
| 규칙 추출 | 운영 CLI가 선택한 진입점의 메서드와 SQL을 Claude Code CLI, Antigravity CLI 또는 OpenAI 호환 모델 API에 전달합니다. 응답의 근거 범위를 검사하고 규칙을 현재 스캔과 연결해 저장합니다. | M3 · W3 |

코어는 Java 17에서 실행되는 프레임워크 독립 코드로 구성합니다. 같은 분석 결과를 웹, CLI, MCP에서 사용할 수 있게 하고, 파서와 조회 로직은 애플리케이션 실행 없이 JUnit에서 검증합니다.

모델 호출은 `analyze`에서 실행합니다. Java 메서드 근거와 구조 비교용 그래프를 동일한 파싱 결과에서 얻습니다. SQL 근거는 분석기가 재구성한 SQL과 매퍼 선언 위치를 담습니다. 웹, CLI, MCP의 규칙 조회는 SQLite를 읽습니다. 재스캔과 동시에 들어온 추출 응답은 스캔 ID를 검사해 이전 분석 자료가 새 결과에 섞이지 않게 합니다. 근거 위치를 확인한 규칙을 `extracted`로 기록합니다. `verify-rules`는 테스트 관찰과 기대값을 비교하고 현재 추출에 판정을 붙입니다. 웹은 규칙별 기대값과 관찰값을 표시합니다. [검증 방식의 결정](adr/0003-characterization-evidence.md) · [진입점과 모델 API의 결정](adr/0005-method-entries-and-model-api.md)

## 코드 경계

| 패키지 | 책임 | 의존 방향 |
| --- | --- | --- |
| `spelunk` | Spring Boot 진입점과 공용 JSON 설정 | 루트에서 하위 패키지의 Spring 컴포넌트 탐색 |
| `spelunk.web` | Spring MVC HTTP 조회, 저장소 설정과 오류 응답 | `application` |
| `spelunk.cli` | 인자 파싱, 명령 실행, CLI 출력 | `application`, 서버 시작 시 `mcp` |
| `spelunk.mcp` | stdio 요청과 응답, MCP SDK 전송 | `application` |
| `spelunk.application` | 스캔·조회·규칙 추출·사용량 처리, `RuleModel` 계약 | `analysis`, `storage` |
| `spelunk.analysis` | Java·MyBatis 및 PHP 분석, 공통 그래프 조회와 근거 수집 | JDK, JavaParser, PHP 선택 기능 |
| `spelunk.storage` | 그래프·규칙·사용량의 SQLite 저장 | `analysis`의 결과 모델 |
| `spelunk.llm` | Claude Code·Antigravity CLI 프로세스(공통 `CliProcess`) 또는 OpenAI 호환 API 호출, 구조화된 응답 수신 | `application`의 `RuleModel` |

패키지 경계는 [ADR 0001](adr/0001-package-boundaries.md), 웹 우선 방향과 노출 범위는 [ADR 0002](adr/0002-web-first.md)에 기록합니다. 프로젝트 ID와 분석 DB의 연결은 [ADR 0004](adr/0004-project-stores.md)에 기록합니다. 웹의 실행과 운영은 [배포 문서](deployment.md)를 따릅니다.

## 공개 검증 데이터

공개 데모는 MyBatis JPetStore 6.4.0으로 고정합니다. URL과 SQL 연결은 직접 작성한 기준과 비교합니다. 규칙 추출, 특성화 테스트, 동치성 검증의 단계는 [PRD](../prd.md)를 따릅니다.

PHP 진입점에서는 번들 도구가 소스 바이트를 PHP 토큰으로 해석하고 파일·줄과 선언 범위를 돌려줍니다. Java와 PHP가 공통 호출 그래프와 증거 검증을 사용합니다. [ADR 0006](adr/0006-php-source-analysis.md) · [분석 품질 검증](analysis-quality.md)
