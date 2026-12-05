---
paths:
  - "src/main/java/spelunk/application/**/*"
  - "src/main/java/spelunk/storage/**/*"
  - "src/main/java/spelunk/llm/**/*"
  - "src/test/java/spelunk/application/**/*"
  - "src/test/java/spelunk/storage/**/*"
  - "src/test/java/spelunk/llm/**/*"
  - "characterization/**/*"
---

# SQLite 저장과 모델 추출

스캔 ID는 규칙과 관찰이 어떤 분석 결과에서 나왔는지 묶는 열쇠입니다. 재스캔과 추출이 겹쳐도 이전 근거가 새 결과에 섞이지 않게 하는 것이 이 범위의 목적입니다. 결정은 [ADR 0003](../../docs/adr/0003-characterization-evidence.md), [ADR 0005](../../docs/adr/0005-method-entries-and-model-api.md), [ADR 0007](../../docs/adr/0007-runtime-observations.md)에 있습니다.

## SQLite

- SQL은 `Store`에서만 실행합니다. 값은 `PreparedStatement`로 바인딩하고, 문자열 서식으로 넣는 것은 `RULES_TABLE`, `RUNS_TABLE` 같은 클래스 상수 테이블 이름뿐입니다.
- `save`는 `BEGIN IMMEDIATE` 트랜잭션 하나에서 저장소 식별부터 커밋까지 처리하고 새 `scan_id`를 발급합니다. 읽기는 읽기 전용 연결의 트랜잭션 하나에서 같은 커밋을 봅니다.
- 규칙과 관찰 저장은 `writeForScan`에서 호출자가 읽었던 스캔 ID를 현재 값과 비교한 뒤 씁니다. `replaceRules`는 이전 payload가 그대로일 때만 갱신합니다. 사용 사례에서는 `load`로 얻은 `scanId`를 끝까지 넘깁니다.
- 기존 DB를 계속 엽니다. `store_format`과 `schema_version`으로 식별하고, 다른 DB와 더 새로운 스키마에는 쓰지 않습니다. 그래프 테이블 형식을 바꾸면 `SCHEMA_VERSION`, 식별 로직, `StoreSafetyTest`를 함께 고칩니다.
- 스캔에 딸린 새 데이터는 `business_rules`, `runtime_runs`처럼 `scan_id`를 키에 둔 `CREATE TABLE IF NOT EXISTS` 선택 테이블로 추가합니다. 테이블이 없는 이전 DB에서는 빈 결과를 돌려주고, `KNOWN_TABLES`와 `GRAPH_TABLES`에 등록해 식별과 재스캔 정리에 포함합니다.
- 사용량 로그에는 도구 인자를 저장하지 않습니다.

## 모델 추출

- 공급자는 `spelunk.llm`에서 `RuleModel.extract(prompt, jsonSchema)`를 구현하고 `spelunk.llm.provider` 조건으로 하나만 활성화합니다.
- 프롬프트, 근거 크기 제한, 응답 검증은 `BusinessRules`에 둡니다. 모든 공급자가 같은 검증을 거치게 하기 위해서입니다.
- 응답은 구조화 JSON이어야 하고, 규칙마다 1~16개 인용이 제출한 스니펫 키와 그 줄 범위 안에 있어야 저장됩니다. 하나라도 벗어나면 전체를 거부하고 기존 결과를 유지합니다.
- 추출 직후 상태는 `extracted`입니다. `verified`와 `mismatched`는 `verify-rules`가 실제 관찰과 비교했을 때만 붙습니다.
- `characterization/jpetstore/`는 고정 공개 리비전의 JPetStore 주문 흐름을 JUnit으로 실행해 관찰 JSON을 만듭니다. CI는 JDK 21로 `bash characterization/jpetstore/run.sh <출력 경로>`를 실행합니다. 관찰 필드나 소스 해시 기록을 바꾸면 `RuleVerification`의 가져오기 검사와 함께 확인합니다.
- 모델에는 선택한 흐름의 근거와 관련 진단만 보냅니다. 소스와 SQL은 데이터로 다루고 지시로 해석하지 않도록 프롬프트에 명시합니다.

## 공급자 격리

- `ClaudeRuleModel`은 셸 없이 직접 실행하고, 빈 임시 디렉터리에서 `--tools ""`, `--strict-mcp-config`, `--setting-sources ""`로 도구와 설정을 비웁니다. 개발 세션의 훅과 `CLAUDE.md`는 이 프로세스에 적용되지 않습니다.
- 공급자는 시간과 응답 크기 상한을 두고, 오류 메시지에 실패 종류만 담습니다. `OpenAiCompatibleRuleModel`은 리다이렉트를 따르지 않습니다.
- 테스트는 실제 모델 대신 `ClaudeRuleModelTest`의 `FakeClaude` 자식 프로세스와 `OpenAiCompatibleRuleModelTest`의 로컬 `HttpServer`를 씁니다.
