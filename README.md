# Spelunk

팀 서버에 배포하는 레거시 Java 분석 웹 앱입니다. Spring MVC와 MyBatis 기반 Java 웹앱의 API 호출 흐름과 테이블 접근을 소스에서 추출하고 브라우저에서 조회합니다. 분석 결과에는 파일 경로와 라인 번호, 해결하지 못한 호출이나 동적 SQL의 진단이 포함됩니다.

분석 대상은 선택한 루트의 소스입니다. 심볼릭 링크, 숨김 폴더, 빌드 결과 및 `src/test`는 제외합니다. 분석이 지원하는 SQL 범위를 벗어난 경우 진단을 남깁니다.

## 브라우저에서 시작

JDK 17 이상이 필요합니다. Spring Boot 4.2.0 애플리케이션은 Gradle Wrapper로 빌드합니다.

```sh
./gradlew test bootJar
./gradlew demoScan
```

`demoScan`은 공개 MyBatis JPetStore 6.4.0을 받아 분석 결과를 `build/spelunk.db`에 저장합니다. 웹 서버를 시작하고 브라우저에서 [로컬 대시보드](http://127.0.0.1:8080)를 엽니다.

```sh
java -jar build/libs/spelunk.jar web --spelunk.web.database=build/spelunk.db
```

API를 선택하면 호출 흐름, 연결된 SQL, 읽고 쓰는 테이블과 저장된 규칙의 파일·줄 근거를 볼 수 있습니다. 테이블 이름, Java 메서드 또는 MyBatis SQL ID를 검색해 영향 범위를 확인할 수 있습니다. 팀 서버에 여러 프로젝트의 분석 DB를 등록하면 브라우저에서 프로젝트를 전환할 수 있습니다. [웹 배포와 프로젝트 등록](docs/deployment.md#여러-프로젝트-등록)

## 운영 CLI

다른 Java 저장소를 분석할 때는 `scan <소스 루트> --db <SQLite 파일>`을 사용합니다.

```sh
java -jar build/libs/spelunk.jar flow 'POST /order/new' --tree --db build/spelunk.db
java -jar build/libs/spelunk.jar table ORDERSTATUS --db build/spelunk.db
java -jar build/libs/spelunk.jar impact 'org.mybatis.jpetstore.mapper.OrderMapper.insertOrder' --db build/spelunk.db
```

## 비즈니스 규칙 추출

Claude Code CLI를 설치하고 로그인한 환경에서 공개 데모를 스캔한 뒤, HTTP 메서드와 경로로 API 하나를 지정합니다.

```sh
java -jar build/libs/spelunk.jar extract-rules 'POST /order/new' --db build/spelunk.db
java -jar build/libs/spelunk.jar rules 'POST /order/new' --db build/spelunk.db
```

`extract-rules`는 해당 API에서 정적으로 도달할 수 있는 Java 메서드와 MyBatis SQL을 Claude에 전송합니다. 회사 코드 등 공개되지 않은 소스는 외부 LLM 전송이 승인된 범위에서만 사용합니다. 입력, 출력, 분기, 상태 전이, 예외에 대해 제출한 근거 범위 안의 파일·줄 번호를 확인한 뒤 결과를 SQLite에 저장합니다. Java 근거는 `source`로 표시하고, 재구성된 SQL 근거는 `rendered_sql`로 표시해 매퍼 선언 위치를 가리킵니다.

새 규칙은 `extracted`로 저장됩니다. [규칙 검증 안내](docs/verification.md)의 주문 API 예제로 테스트의 기대값과 실제 관찰값을 비교하고 웹에서 판정을 확인할 수 있습니다. 웹, `rules`, MCP 조회는 저장소에서만 읽습니다. `not_extracted`는 매칭된 API에 저장된 추출 결과가 없음을 뜻하며, 재스캔하면 해당 DB의 기존 규칙이 초기화됩니다.

## MCP로 조회

```sh
claude mcp add --transport stdio spelunk -- java -jar "$PWD/build/libs/spelunk.jar" mcp --db "$PWD/build/spelunk.db"
```

| MCP 도구 | 용도 |
| --- | --- |
| `get_api_flow` | URL의 호출과 SQL, 파일·라인 근거 조회 |
| `find_table_usage` | 테이블을 읽거나 쓰는 API 조회 |
| `impact_of_change` | 메서드나 SQL ID를 사용하는 API 조회 |
| `get_business_rules` | 저장된 규칙, 추출 상태와 파일·줄 근거 조회 |

MCP는 도구 구현에 전달된 호출과 결과 수를 로컬 SQLite에 집계합니다. 호출 전에 SDK가 거부한 입력은 집계 대상에서 제외합니다. 호출자에는 `SPELUNK_USER` 환경변수 또는 실행 계정 이름이 표시되며, MCP 클라이언트 이름과 버전은 클라이언트가 제공하는 값입니다. `java -jar build/libs/spelunk.jar usage --db build/spelunk.db`에서 확인할 수 있습니다.

## 공개 소스 기준 검증

공개 JPetStore 6.4.0을 수동으로 기록한 URL·HTTP 메서드 매핑 및 API→SQL 연결과 비교합니다.

```sh
./gradlew fetchJpetstore
SPELUNK_JPETSTORE="$PWD/demo/jpetstore-6.4.0" ./gradlew test
```

비교에는 컨트롤러 메서드에서 정적으로 도달할 수 있는 SQL을 포함합니다. 리다이렉트, 뷰 렌더링, Spring 전역 어드바이스, 런타임 실행 횟수는 측정 범위 밖입니다. 기준 데이터는 [JPetStore 검증 자료](src/test/resources/jpetstore-6.4.0-routes-and-sql.tsv)에 있습니다.

[PRD](prd.md) · [기여 절차](CONTRIBUTING.md)
