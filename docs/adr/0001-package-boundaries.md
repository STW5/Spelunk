# ADR 0001 — 실행 진입점과 분석 코어의 패키지 경계

## 배경

Spelunk는 Spring Boot에서 CLI와 MCP stdio를 실행합니다. 두 진입점은 스캔과 조회를 `SpelunkService`에 맡겼지만, CLI 사용량 요약과 MCP 사용량 기록은 `Store`를 직접 호출했습니다. 클래스가 한 패키지에 있어 분석 코어의 내부 타입과 응답 직렬화 규칙도 같은 경계 안에 있었습니다. [변경 전 CLI](https://github.com/STW5/Spelunk/blob/03b052b8c671268abef4475aa0219f8a4a40a166/src/main/java/spelunk/Cli.java#L131) · [변경 전 MCP 사용량 기록](https://github.com/STW5/Spelunk/blob/03b052b8c671268abef4475aa0219f8a4a40a166/src/main/java/spelunk/McpStdioServer.java#L166) · [변경 전 분석 근거의 직렬화 설정](https://github.com/STW5/Spelunk/blob/03b052b8c671268abef4475aa0219f8a4a40a166/src/main/java/spelunk/RuleSource.java#L54)

M4에서는 추출한 규칙을 애플리케이션 동작과 비교합니다. 그 작업 전에 사용 사례가 어디에서 시작되고 어떤 코드가 저장소, 모델, 프레임워크에 의존할 수 있는지 분명히 합니다. 기존 실행 JAR과 로컬 데이터베이스도 계속 사용할 수 있어야 합니다. [PRD](../../prd.md) · [이슈 #10](https://github.com/STW5/Spelunk/issues/10)

## 결정

단일 Gradle 프로젝트에서 `cli`, `mcp`, `application`, `analysis`, `storage`, `llm`으로 책임을 나눕니다. CLI와 MCP는 사용량 처리까지 애플리케이션 서비스를 경유합니다. MCP 클라이언트 식별과 사용량 기록 실패 처리 방식은 stdio 진입점에 둡니다.

분석 패키지는 JDK와 JavaParser를 사용합니다. 애플리케이션은 공개된 분석 결과와 근거 수집 API를 사용합니다. 근거의 JSON 직렬화는 애플리케이션에서 담당하고, 파서와 스냅샷 타입은 분석 패키지 내부에 둡니다. Claude 연동은 애플리케이션의 `RuleModel`을 구현하며, SQLite 저장소는 분석 결과 모델을 사용합니다. [현재 의존 방향](../architecture.md#코드-경계)

## 검토한 대안과 절충점

| 대안 | 근거 |
| --- | --- |
| 단일 패키지 유지 | 이동 범위가 가장 작고 패키지 전용 가시성을 유지합니다. 진입점의 저장소 직접 접근처럼 사용 사례의 경계를 우회하는 호출도 한 패키지 안에서 허용됩니다. |
| 하나의 Gradle 프로젝트 안에서 패키지 분리 | 현재 배포 단위와 통합 테스트를 사용하면서 의존 방향을 코드에 드러냅니다. 패키지 간 호출에 필요한 일부 메서드는 공개해야 합니다. |
| Gradle 멀티모듈로 분리 | 빌드 단계에서 의존을 더 강하게 제한할 수 있습니다. 현재 배포 단위는 하나이므로 모듈별 설정과 테스트 연결을 추가하는 비용이 생깁니다. |

애플리케이션은 스캔 ID와 SQLite 트랜잭션을 다루는 기존 `Store`를 사용합니다. 이 경계는 현재 저장 구현과 결합됩니다. 두 번째 저장소 구현이 필요해질 때 사용 사례에 맞는 인터페이스를 검토합니다.

## 검증

- Java 17에서 공개 MyBatis JPetStore 6.4.0을 사용해 변경 전과 후에 `./gradlew --no-daemon --console=plain test bootJar`를 실행했습니다. 양쪽 모두 테스트 73개가 통과했습니다. 실행 JAR의 `Start-Class`도 `spelunk.SpelunkApplication`으로 동일했습니다.
- 기존 스캔과 규칙 18건을 담은 SQLite 파일의 복사본을 각각 변경 전후 실행 JAR에서 열었습니다. CLI 실행 8개의 표준 출력, MCP 도구 4개의 목록·입력 스키마·호출 결과, 호출 후 사용량 요약, SQLite 테이블과 인덱스 정의가 일치했습니다.
- 주문 API를 로컬 모의 Claude 실행 파일로 추출해 CLI 인자, 입력 프롬프트 9,914바이트, 저장된 `sourceDigest`가 같음을 확인했습니다. 실제 모델 응답은 이 비교의 검증 범위에서 제외했습니다.
- 아래 명령으로 컴파일 결과를 검사하고 소스의 import도 확인했습니다. CLI와 MCP에서 `storage`로 향하는 의존이 없고, `analysis`에는 JDK와 JavaParser 의존만 있습니다.

```sh
jdeps -verbose:package -filter:none --ignore-missing-deps build/classes/java/main
```
