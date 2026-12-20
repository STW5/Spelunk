# Spelunk

팀 서버에 배포하는 레거시 코드 분석 웹 앱입니다. Spring MVC 경로, 등록한 Java 메서드나 PHP 심볼에서 호출 흐름을 추출합니다. 결과를 브라우저에서 파일·줄 근거와 함께 조회합니다. 테이블 영향도는 MyBatis SQL 기준입니다.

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

기능을 선택하면 **개요**에서 입력·분기·결과의 규칙 근거와 진입점의 직접 호출을 확인할 수 있습니다. **호출 흐름**에서 전체 트리와 연결된 SQL을 펼칩니다. **검토**에서는 규칙의 검증 판정, 확정하지 못한 호출, 실행에서만 관찰된 호출을 함께 확인합니다. 실행 순서와 응답은 등록한 케이스의 **실행 비교**에 표시됩니다. 테이블 이름, Java 메서드 또는 MyBatis SQL ID를 검색해 영향 범위를 확인할 수 있습니다. 팀 서버에 여러 프로젝트의 분석 DB를 등록하면 브라우저에서 프로젝트를 전환할 수 있습니다. [웹 배포와 프로젝트 등록](docs/deployment.md#여러-프로젝트-등록)

## 운영 CLI

다른 Java 저장소를 분석할 때는 `scan <소스 루트> --db <SQLite 파일>`을 사용합니다.

```sh
java -jar build/libs/spelunk.jar flow 'POST /order/new' --tree --db build/spelunk.db
java -jar build/libs/spelunk.jar table ORDERSTATUS --db build/spelunk.db
java -jar build/libs/spelunk.jar impact 'org.mybatis.jpetstore.mapper.OrderMapper.insertOrder' --db build/spelunk.db
```

### TCP 또는 자체 진입점 등록

`scan`에 `--entry '별칭=패키지.클래스#메서드(인자타입)'`를 추가합니다. 여러 진입점은 이 옵션을 반복합니다. 아래 예제의 수신 메서드는 소켓에서 명령 코드와 수량을 읽고, 처리기로 전달한 뒤 응답을 씁니다.

```sh
java -jar build/libs/spelunk.jar scan examples/tcp-legacy --db build/tcp.db \
  --entry 'tcp-quote=example.legacy.LegacyListener#readRequest(java.net.Socket)'
java -jar build/libs/spelunk.jar flow entry:tcp-quote --tree --db build/tcp.db
java -jar build/libs/spelunk.jar web --spelunk.web.database=build/tcp.db
```

프로토콜별 분기에서 시작하고 싶다면 디스패처나 처리 메서드를 각각 등록합니다. 그래프는 소스에서 확인 가능한 Java 호출을 연결합니다. 리플렉션, 외부 설정 또는 런타임 상태로만 결정되는 실제 호출은 별도 관찰이 필요합니다. [진입점 설계 근거](docs/adr/0005-method-entries-and-model-api.md)

### PHP 진입점 등록

PHP 8.1 이상과 Tokenizer 확장이 필요한 선택 기능입니다. 스크립트는 `php:file:상대경로`, 함수는 `php:네임스페이스\함수`, 메서드는 `php:네임스페이스\클래스::메서드`로 등록합니다.

```sh
java -jar build/libs/spelunk.jar scan examples/php-legacy --db build/php.db \
  --entry 'checkout=php:file:checkout.php' --entry 'quote=php:Legacy\quote'
java -jar build/libs/spelunk.jar flow entry:checkout --tree --db build/php.db
java -jar build/libs/spelunk.jar web --spelunk.web.database=build/php.db
```

정적으로 연결된 호출은 파일·줄을 제공하며 동적 호출은 진단에서 확인합니다. 분석 대상은 UTF-8로 저장된 `.php`와 `.inc` 파일입니다. 라이브러리 `vendor` 및 `tests` 디렉터리는 제외합니다. 실제 동작과의 비교 방법은 [분석 품질 검증](docs/analysis-quality.md)을 따릅니다.

함수 또는 메서드 앞부분에서 `$service = new Service();`처럼 생성하고 이후 직접 호출에만 사용하는 객체는 해당 클래스의 공개 메서드까지 추적합니다. 조건부 대입, 참조 전달, 캐시나 프로퍼티로부터 얻는 객체는 진단에서 확인합니다. 기존 PHP 분석 DB의 호출 흐름을 갱신하려면 같은 진입점으로 다시 스캔합니다.

## AI 기반 규칙 분석

`analyze`는 선택한 흐름의 Java 또는 PHP 소스와 분석 진단을 설정된 모델에 전달합니다. Java 흐름에 연결된 MyBatis SQL도 함께 보냅니다. 기본 모델 연결은 Claude Code CLI입니다. [모델 API 설정](docs/deployment.md#모델-api-설정)

```sh
SPELUNK_LLM_PROVIDER=openai-compatible \
  java -jar build/libs/spelunk.jar analyze entry:tcp-quote --db build/tcp.db
java -jar build/libs/spelunk.jar rules entry:tcp-quote --db build/tcp.db
```

토큰당 과금 없이 실행하려면 Antigravity CLI를 설치(`brew install --cask antigravity-cli`)하고 `agy login`으로 개인 Google 계정에 로그인합니다. Google AI 플랜 쿼터를 사용하며, 남은 쿼터는 `agy usage`로 확인합니다.

```sh
SPELUNK_LLM_PROVIDER=antigravity \
  java -jar build/libs/spelunk.jar analyze 'POST /order/new' --db build/spelunk.db
```

`analyze`에 `'POST /order/new'` 같은 HTTP 선택자도 사용할 수 있습니다. 기존 `extract-rules` 명령은 같은 동작을 합니다. 모델에서 받은 입력, 출력, 분기, 상태 전이, 예외는 제출한 근거 안의 파일·줄인지 검사한 뒤 SQLite에 저장합니다. 유형, 근거 개수, 인용 범위가 맞지 않는 규칙은 그 규칙만 제외하고 응답 내 번호와 사유를 `rejectedRules`에 남깁니다. 응답 구조가 잘못됐거나 모든 규칙이 제외되면 저장하지 않고 기존 결과를 유지합니다. Java 근거는 `source`로 표시하고, 재구성된 SQL 근거는 `rendered_sql`로 표시해 매퍼 선언 위치를 가리킵니다.

새 규칙은 `extracted`로 저장됩니다. 테스트 기대값과 실제 관찰값을 비교한 뒤에 검증 판정이 붙습니다. 웹, `rules`, MCP 조회는 저장소를 읽습니다. `not_extracted`는 해당 진입점에 저장된 추출 결과가 없음을 뜻하며, 재스캔하면 해당 DB의 기존 규칙이 초기화됩니다. [규칙 검증 안내](docs/verification.md)

## 실행 관찰 비교

테스트 환경에서 실행한 케이스별 호출과 응답·DB 변경을 JSON으로 가져오면 웹의 **실행 비교** 탭에 표시됩니다. 같은 호출이 정적 분석과 실행 기록 양쪽에 있는지 확인하고, 한쪽에만 나타난 호출도 확인할 수 있습니다.

```sh
java -jar build/libs/spelunk.jar record-run entry:checkout build/runtime-observations.json --db build/runtime-demo.db
java -jar build/libs/spelunk.jar runs entry:checkout --db build/runtime-demo.db
```

입력 형식과 판정의 의미는 [실행 관찰 가져오기](docs/verification.md#실행-관찰-가져오기), 실제 SQLite 예제는 [PHP 실행 비교 예제](docs/runtime-comparison-demo.md)에 있습니다.

## MCP로 조회

```sh
claude mcp add --transport stdio spelunk -- java -jar "$PWD/build/libs/spelunk.jar" mcp --db "$PWD/build/spelunk.db"
```

| MCP 도구 | 용도 |
| --- | --- |
| `get_api_flow` | HTTP 또는 `entry:<별칭>`으로 호출과 SQL, 파일·줄 근거 조회 |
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
