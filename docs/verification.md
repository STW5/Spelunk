# 규칙 동작 검증

추출 규칙의 기대값을 테스트에서 관찰한 값과 비교합니다. 웹의 비즈니스 규칙 탭에서 규칙 번호, 검증 상태, 테스트 케이스, 기대값과 관찰값을 볼 수 있습니다.

## 다른 프로젝트에서 실행

프로젝트 소스를 스캔할 때 해당 프로젝트의 DB를 `--db`로 지정합니다. 추출에서 사용한 소스와 동일한 리비전에서 프로젝트의 로컬 JUnit이나 통합 테스트를 실행하고 관찰값을 JSON으로 내보냅니다. 소스 해시는 해당 추출에 속한 값을 기록합니다.

```json
{
  "suite": "billing:ledger-test",
  "sourceDigest": "<동일한 소스로 추출했을 때의 sourceDigest>",
  "cases": [
    {"id": "active-invoice", "observed": {"httpStatus": 200, "visible": true}}
  ]
}
```

현재 추출의 `sourceDigest`와 `extractedAt`, 같은 `suite`, 규칙 번호와 테스트 케이스의 매핑을 작성합니다. 아래 JPetStore 예시와 같은 형식을 사용해 `verify-rules <API> <매핑> <관찰> --db <프로젝트 DB>`로 저장합니다. 팀 서버에 DB를 등록한 뒤 해당 프로젝트에서 판정을 조회합니다. [프로젝트 등록](deployment.md#여러-프로젝트-등록)

## 공개 예제 JPetStore에서 실행

Spelunk는 JDK 17 이상을 사용합니다. 공개 JPetStore 6.4.0의 upstream 빌드 조건에 따라 특성화 실행에는 JDK 21과 Git이 필요합니다. Maven Wrapper가 테스트 의존성을 내려받습니다. 검증에는 원본 코드와 테스트용 HSQLDB만 사용합니다.

```sh
./gradlew test bootJar demoScan
java -jar build/libs/spelunk.jar extract-rules 'POST /order/new' --db build/spelunk.db
java -jar build/libs/spelunk.jar rules 'POST /order/new' --db build/spelunk.db > build/order-rules.json
JAVA_HOME=/path/to/jdk-21 bash characterization/jpetstore/run.sh build/order-observations.json
```

`extract-rules`는 Claude Code 로그인이 필요합니다. 같은 API의 추출 결과가 이미 있다면 `rules`부터 실행합니다. JUnit 실행은 모델을 호출하지 않습니다.

## 규칙과 테스트 케이스 연결

`order-rules.json`에서 검증할 규칙의 `ruleNumber`와 그 추출의 `sourceDigest`, `extractedAt`을 확인합니다. `order-observations.json`의 테스트 케이스 목록에서 해당 동작을 실제로 관찰한 케이스를 고릅니다. 비교할 기대값은 추출된 규칙에서 먼저 정합니다.

`build/order-mapping.json`에는 아래 정보를 저장합니다. 예시는 세션 주문이 없는 확인 요청에 대응하는 규칙입니다. 규칙 번호, 추출 정보, 기대 필드는 실제 추출과 관찰 파일을 기준으로 채웁니다.

```json
{
  "sourceDigest": "<order-rules.json의 sourceDigest>",
  "extractedAt": "<order-rules.json의 extractedAt>",
  "suite": "jpetstore-6.4.0:SpelunkOrderCharacterizationTest",
  "checks": [
    {
      "ruleNumber": 6,
      "caseId": "confirm-without-session",
      "expected": {
        "view": "common/Error",
        "message": "An error occurred processing your order (order was null).",
        "ordersDelta": 0
      }
    }
  ]
}
```

```sh
java -jar build/libs/spelunk.jar verify-rules 'POST /order/new' \
  build/order-mapping.json build/order-observations.json --db build/spelunk.db
java -jar build/libs/spelunk.jar web --spelunk.web.database=build/spelunk.db
```

추출 단계에서 유형, 근거 개수(1~16), 인용 범위, 필드 값이 맞지 않는 규칙은 저장하지 않습니다. 제외한 규칙은 `rules`, 웹 API, MCP `get_business_rules` 응답의 `extractions[].rejectedRules`에 응답 내 번호(`responseIndex`)와 사유(`reason`)로 남습니다. 저장된 규칙 번호는 제외 후 다시 매기므로 매핑에는 저장된 `ruleNumber`를 사용합니다. 제외 기록은 모델 오해석 사례로 [분석 품질](analysis-quality.md) 측정에 활용합니다.

같은 규칙의 모든 매핑이 일치하면 `verified`, 값이 다른 매핑이 하나라도 있으면 `mismatched`로 기록합니다. 매핑하지 않은 규칙은 `extracted`를 유지합니다. 관찰 파일에 기대 필드가 빠졌거나 추출 버전 또는 관찰의 소스 해시가 다르면 가져오기를 거부합니다. 성공한 가져오기는 해당 추출의 이전 매핑 결과를 교체하며 제외 기록은 유지합니다. 재스캔과 재추출은 이전 판정을 초기화합니다.

이 상태는 기록된 조건과 필드의 일치 여부입니다. 화면 렌더링과 모든 입력 조합은 이 테스트의 범위 밖입니다. 기대값의 의미와 관찰 파일의 출처는 운영자가 검토합니다. [판정 방식의 근거](adr/0003-characterization-evidence.md)

## 실행 관찰 가져오기

실행 비교에는 테스트 환경에서 실제로 관찰한 호출, 응답, DB 변경을 기록합니다. `routes --db <프로젝트 DB>`의 `meta.scan_id`와 해당 진입점의 `handler`를 사용합니다. `sourceRevision`에는 실행한 리비전 또는 소스 해시를 기록합니다.

```json
{
  "scanId": "<routes의 meta.scan_id>",
  "handler": "php:checkout\\run",
  "suite": "checkout-runtime-demo",
  "sourceRevision": "<실행한 소스의 리비전 또는 해시>",
  "cases": [
    {
      "id": "accepted-order",
      "calls": [{"caller": "php:checkout\\run", "callee": "php:checkout\\writeorder"}],
      "response": {"status": 201, "total": 30},
      "databaseChanges": [{"table": "orders", "operation": "insert", "rows": 1}]
    }
  ]
}
```

호출자로부터 피호출자로 이어지는 한 번의 관찰마다 `calls`에 넣습니다. 심볼 ID는 대시보드에 표시되는 형식과 맞춥니다. PHP 함수·메서드의 대소문자와 앞의 역슬래시는 스캔과 같은 방식으로 정규화하고, PHP 파일 경로의 대소문자는 유지합니다. 응답은 JSON 객체로 기록합니다. DB 변경의 작업은 `insert`, `update`, `delete` 중 하나입니다. 해당 케이스에서 기록한 호출이나 DB 변경이 없으면 빈 배열을 사용합니다. 파일 한 개에 최대 1 MiB와 케이스 20개를 허용합니다.

```sh
java -jar build/libs/spelunk.jar record-run entry:checkout build/runtime-observations.json --db build/runtime-demo.db
java -jar build/libs/spelunk.jar runs entry:checkout --db build/runtime-demo.db
```

현재 스캔과 핸들러가 같은 가져오기만 허용합니다. 성공한 가져오기는 그 진입점의 이전 실행 비교를 교체합니다. 재스캔하면 이전 기록이 초기화됩니다. 실행 비교 탭은 같은 DB를 볼 수 있는 사용자에게 관찰 응답과 DB 변경을 보여줍니다. 공유 가능한 값만 기록합니다.

- **양쪽에서 확인**은 같은 호출자·피호출자 쌍을 양쪽에서 찾았음을 뜻합니다. 정적 위치와 실행 관찰 횟수를 함께 표시합니다.
- **실행에서만 관찰**은 정적 호출 그래프에서 같은 쌍을 찾지 못했음을 뜻합니다.
- **정적 분석에서만 발견**은 기록한 케이스에서 관찰되지 않았음을 뜻합니다. 다른 입력에서 실행되는 분기일 수 있습니다.
- **DB 변경 비교**는 MyBatis 쓰기 근거의 테이블명과 태그의 연산을 비교합니다. 테이블명은 영향도 조회와 같은 대소문자·인용부호·스키마 기준을 씁니다. 후보 테이블이 여러 개이거나 연산이 다르면 테이블 근거가 있고 추가 확인이 필요하다고 표시합니다. 행 수는 관찰값만 표시합니다. PHP나 SQL 근거가 없는 진입점에는 관찰 변경과 정적 비교 범위를 안내합니다.

비교는 입력으로 제공된 호출 관계의 존재를 확인합니다. 실행 순서나 전체 실행 경로의 동치 여부를 판정하려면 별도의 검증이 필요합니다. 규칙의 기대값 비교는 기존 `verify-rules`에서 실행합니다. [재현 예제](runtime-comparison-demo.md) · [설계 결정](adr/0007-runtime-observations.md)
