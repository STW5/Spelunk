---
paths:
  - "src/main/java/spelunk/analysis/**/*"
  - "src/main/resources/spelunk/analysis/**/*"
  - "src/test/java/spelunk/analysis/**/*"
  - "src/test/resources/**/*"
  - "examples/**/*"
---

# Java·PHP 정적 분석과 근거

분석 결과는 규칙 추출, 웹 조회, 실행 관찰 비교가 모두 인용하는 근거입니다. 결정은 [ADR 0005](../../docs/adr/0005-method-entries-and-model-api.md), [ADR 0006](../../docs/adr/0006-php-source-analysis.md), 품질 기준은 [분석 품질 검증](../../docs/analysis-quality.md)에 있습니다.

## 입력과 출력

- 분석 루트 아래 `SourceFiles.find`가 찾은 파일만 읽습니다. 심볼릭 링크와 루트 밖으로 해석되는 파일은 근거로 쓰지 않습니다.
- 결과는 `Analysis.Report`의 경로, 호출, SQL, 진단입니다. 위치는 분석 루트 기준 상대 파일과 1부터 세는 줄입니다.
- 파일은 상대 경로 순, 그 안에서는 소스 순서로 내보냅니다. `RuleSource.collectForScan`이 다시 스캔한 결과가 저장된 보고서와 같을 때만 근거를 만들고 근거 키 `E1`, `E2`와 `sourceDigest`도 이 순서에 따르므로, 순서가 흔들리면 추출이 실패합니다.
- `RuleSource.TextKind`의 의미를 유지합니다. `source`는 선언 범위의 원문 줄이고, `rendered_sql`은 동적 분기를 합친 MyBatis SQL과 문 태그의 줄입니다. `BusinessRules`가 이 범위로 모델 인용을 검사합니다.

## 모호함과 진단

- 구현 후보는 `JavaFlow` 문서의 Dispatch 규칙(`@Qualifier`, `@Primary`, Spring 필드명 대체 등)으로 정해질 때만 하나로 연결합니다. 그 밖에는 모든 후보 간선과 `AMBIGUOUS_DISPATCH` 같은 진단을 남깁니다. 새 추론 규칙은 소스에서 확인되는 근거를 갖고 해당 문서와 테스트에 함께 추가합니다.
- 진단 문자열은 `java-flow: CODE file:line detail`처럼 코드, 상대 위치, ID로 구성합니다. 웹은 MyBatis XML 파서 오류만 걸러내므로 다른 진단에 호스트 경로나 파서 원문을 넣으면 브라우저에 노출됩니다.

## PHP

- 번들 `php-scan.php`가 `PhpToken`으로 소스 텍스트를 토큰화합니다. 대상 프로젝트의 스크립트는 실행하거나 include하지 않습니다.
- PHP 스캔은 PHP 진입점을 등록했을 때만 PHP 8.1 이상 CLI로 실행합니다. 파일 512KiB, 전체 32MiB, 5,000개 파일, 120초 제한을 유지합니다.
- 동적 호출, 런타임 include 경로, `eval`, 대체 제어 구문은 불확실한 호출로 진단합니다. 로컬 객체 연결은 ADR 0006의 조건에 맞을 때만 확정합니다.

## 지원 범위

문서, 진단, 모델 프롬프트에 현재 범위만 적습니다.

- Java는 Spring MVC 경로와 운영자가 등록한 메서드 진입점을 분석합니다. TCP 같은 자체 디스패치는 등록한 처리 메서드부터 추적합니다.
- PHP는 등록한 스크립트, 함수, 메서드를 시작점으로 분석합니다.
- 테이블 영향도는 MyBatis XML 매퍼에 적용합니다. 직접 JDBC, 동적 SQL의 실제 실행 결과, PHP ORM·PDO, 프레임워크 라우팅은 실행 관찰로 확인할 영역입니다.

## 테스트

- 회귀는 실패를 재현하는 최소 합성 픽스처로 먼저 고정합니다. 테스트 안의 `@TempDir` 소스나 `examples/`의 공개 예제를 씁니다.
- `src/test/resources/jpetstore-6.4.0-routes-and-sql.tsv`는 직접 작성한 기준입니다. 분석기 출력을 복사하지 않고 공개 소스에서 확인한 값으로 고칩니다.
- Java 분석을 바꿨다면 `./gradlew fetchJpetstore` 후 `SPELUNK_JPETSTORE="$PWD/demo/jpetstore-6.4.0" ./gradlew test --tests 'spelunk.analysis.*'`를 실행합니다.
- PHP 테스트는 Tokenizer가 있는 PHP 8.1 이상 CLI가 필요합니다. 기본 `php`가 아니면 `SPELUNK_PHP_EXECUTABLE`을 지정합니다. PHP가 없으면 `PhpAnalysisTest`가 건너뛰므로 보고에 적습니다. `SPELUNK_REQUIRE_PHP_TESTS=true`이면 PHP가 없을 때 실패하며, `.github/workflows/java-build.yml`이 이 값과 `SPELUNK_JPETSTORE`를 설정해 CI에서 두 검증의 누락을 막습니다.
