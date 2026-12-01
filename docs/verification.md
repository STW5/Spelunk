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

같은 규칙의 모든 매핑이 일치하면 `verified`, 값이 다른 매핑이 하나라도 있으면 `mismatched`로 기록합니다. 매핑하지 않은 규칙은 `extracted`를 유지합니다. 관찰 파일에 기대 필드가 빠졌거나 추출 버전 또는 관찰의 소스 해시가 다르면 가져오기를 거부합니다. 성공한 가져오기는 해당 추출의 이전 매핑 결과를 교체합니다. 재스캔과 재추출은 이전 판정을 초기화합니다.

이 상태는 기록된 조건과 필드의 일치 여부입니다. 화면 렌더링과 모든 입력 조합은 이 테스트의 범위 밖입니다. 기대값의 의미와 관찰 파일의 출처는 운영자가 검토합니다. [판정 방식의 근거](adr/0003-characterization-evidence.md)
