---
paths:
  - "src/main/java/**/*.java"
  - "src/test/java/**/*.java"
  - "build.gradle"
---

# Java 계층과 코드

새 코드의 위치와 의존 방향은 [아키텍처 문서의 변경 기준](../../docs/architecture.md#변경-기준)을 따릅니다. 이 문서는 Java 파일을 편집할 때 확인할 항목만 담습니다.

## 코드 작성

- Java 17 API와 문법으로 작성합니다. `build.gradle`의 `options.release = 17`이 JDK 21에서 빌드해도 17 API로 컴파일합니다.
- 4칸 들여쓰기, 역할이 드러나는 이름, 편집하는 파일의 기존 구성과 주석 스타일을 따릅니다.
- Spring 컴포넌트는 `SpelunkService`, `DashboardController`처럼 생성자 주입을 씁니다. `SpelunkService`는 `RuleModel`을 `@Lazy`로 받아 모델을 쓰지 않는 명령에서 공급자 생성을 미룹니다.
- `spelunk.analysis`는 프레임워크에 의존하지 않게 유지하고 파서·스냅샷 타입은 패키지 내부에 둡니다. 파서와 조회를 애플리케이션 실행 없이 JUnit에서 검증하기 위해서입니다.
- 기능은 기존 클래스의 책임 안에서 작은 메서드나 record로 추가합니다. 다른 패키지에서 호출해야 할 때 `public`으로 엽니다.
- 식별자는 기존 형식을 재사용합니다. Java 메서드 ID는 `pkg.Type#name(T1,T2)`, PHP 심볼은 `php:` 접두사, 등록 진입점은 `entry:<별칭>`이며 `Analysis.ENTRY_PREFIX`, `Analysis.isPhpSymbol`, `Analysis.canonicalSymbolId`로 다룹니다.
- `SpelunkService`의 결과 맵은 `LinkedHashMap`으로 키와 항목 순서를 고정합니다. CLI 출력, MCP 도구 결과, HTTP 응답은 각자의 기존 키와 정렬을 유지하고, 바꿀 때는 해당 통합 테스트를 함께 고칩니다.

## 오류와 출력

- 입력, 저장소, 외부 프로세스의 실패는 `IOException`으로 올리고 메시지에 실패 종류와 다음 조치를 영어로 적습니다. 예시는 `no entry point matched; run routes to list available selectors`입니다.
- 오류 메시지와 로그에 프롬프트, 소스 본문, 모델 원시 출력, 자격 증명을 넣지 않습니다.
- 표준 출력은 CLI 결과와 MCP JSON-RPC 프레임 전용입니다. 로그는 `logback-spring.xml` 설정대로 표준 오류로 보냅니다.

## 검증

- 대상 테스트는 `./gradlew test --tests '<클래스>'`, 마무리는 `./gradlew test bootJar`로 실행합니다. 통합 테스트는 `bootJar`가 만든 실제 JAR을 실행합니다.
- 로컬에서 건너뛴 테스트(JPetStore 경로 미설정, PHP CLI 없음)는 결과 보고에 따로 적습니다. CI는 두 조건을 설정해 실행합니다.
- 패키지 import를 바꿨다면 `./gradlew compileJava` 후 [ADR 0001](../../docs/adr/0001-package-boundaries.md#검증)의 `jdeps` 명령으로 방향을 확인합니다.
