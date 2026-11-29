# ADR 0002 — 팀 브라우저를 기본 사용 경로로 선택

## 배경

초기 PRD는 Spring Boot와 Java MCP SDK로 분석 결과를 Claude Code에 제공하도록 설계했습니다. 실제 진입점도 웹 서버 없이 CLI와 stdio MCP를 실행하도록 고정했습니다. 팀원이 서버에 접속해 조회하고 포트폴리오에서 브라우저로 동작을 시연하려면 팀 서버에 HTTP와 웹 화면이 필요합니다. [이전 PRD](https://github.com/STW5/Spelunk/blob/03b052b8c671268abef4475aa0219f8a4a40a166/prd.md#L79) · [이전 실행 코드](https://github.com/STW5/Spelunk/blob/03b052b8c671268abef4475aa0219f8a4a40a166/src/main/java/spelunk/SpelunkApplication.java#L24) · [이슈 #12](https://github.com/STW5/Spelunk/issues/12)

## 결정

Spring Boot 실행 JAR에 Spring MVC 웹 모드를 추가합니다. 브라우저는 같은 서버의 HTTP 조회 API를 호출하고, 웹·CLI·MCP는 동일한 애플리케이션 서비스와 SQLite 분석 결과를 사용합니다. 브라우저 화면과 HTTP API는 함께 배포합니다. CLI와 MCP는 각각 운영과 AI 도구 연동에서 사용합니다. [코드 경계](../architecture.md#코드-경계) · [Spring Boot 정적 리소스 문서](https://docs.spring.io/spring-boot/reference/web/servlet.html#web.servlet.spring-mvc.static-content)

첫 버전의 웹 조회에는 서버가 설정한 분석 DB 한 개를 사용합니다. 소스 선택, 스캔과 Claude 호출은 운영 CLI에서 실행합니다. HTTP는 분석 근거를 조회하며 서버 파일 경로와 데이터베이스 경로를 요청 파라미터로 받지 않습니다. 팀 배포는 기존 프록시의 TLS와 조직 인증을 사용합니다. [배포 방식](../deployment.md)

## 대안과 절충점

| 대안 | 평가 |
| --- | --- |
| CLI와 MCP 중심 유지 | 개발 환경에서 조회하기 간단하지만, 팀원이 브라우저로 사용하는 접점과 직접 시연 화면을 제공하려면 다른 경로가 필요합니다. |
| Spring MVC와 화면을 같은 JAR에서 제공 | 설정과 배포 단위를 하나로 유지하고 기존 서비스에 HTTP 진입점만 추가합니다. 화면과 API의 배포 주기가 같습니다. |
| 별도 프런트엔드와 백엔드 배포 | UI와 API를 독립적으로 배포할 수 있습니다. 이 MVP에는 별도 빌드·호스팅과 연결 설정 비용이 추가됩니다. |

서버에 등록한 단일 스냅샷으로 조회 범위를 제한했으므로 팀 공용 웹 조회를 먼저 검증할 수 있습니다. 여러 저장소, 브라우저에서 스캔 요청, 조직별 권한이 필요해지면 작업 실행 권한과 스냅샷 관리 방식을 별도 결정으로 다룹니다.

## 검증

- 실제 Spring Boot 실행 JAR의 HTTP 통합 테스트 8개를 포함해 Java 17 테스트 81개를 실행했습니다. HTTP에서 지정한 분석 DB를 임의로 바꿀 수 없고, DB가 없을 때 조회가 파일을 생성하지 않음을 확인했습니다. 서버 환경의 Spring 웹 유형 설정이 명령과 충돌하는 경우에도 두 실행 모드를 구분하는 테스트와 기존 CLI·MCP stdio 테스트가 통과했습니다.
- 공개 JPetStore 6.4.0의 기존 SQLite로 Chromium에서 API 25개, 주문 API의 호출 흐름·SQL과 저장된 규칙 18건, 테이블 및 변경 영향 조회를 확인했습니다. 모바일 390px에서 SQL 식별자가 페이지 폭을 넘지 않고 키보드로 조회 탭으로 이동하는 것도 확인했습니다. 웹 조회 전후 SQLite 파일은 동일했습니다.
- 서버 실행 방식과 프록시의 접속 제한을 [배포 문서](../deployment.md)에 기록했습니다. 검증 환경은 로컬 HTTP 서버와 공개 샘플이며, 실제 팀 서버의 인증·TLS 설정은 배포 환경에서 확인합니다.
