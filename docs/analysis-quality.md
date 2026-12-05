# 분석 품질 검증

## 현재 회귀 검증

- 공개 JPetStore는 기록된 HTTP 경로와 SQL 연결, 주문 동작을 기준으로 Java 결과를 확인합니다.
- 합성 Java TCP 흐름은 수신기에서 메시지 처리기까지 연결과 실제 응답을 확인합니다.
- [PHP 체크아웃 예제](../examples/php-legacy/checkout.php)는 스크립트, 포함 파일, 견적 함수 및 계산 함수 연결을 확인합니다. PHP CLI에서 수량 `7`, `0`, `-2`를 실행해 각각 `105`, `-1`, `-1`을 확인합니다.
- PHP 테스트는 스캔에 의한 코드 미실행, 네임스페이스·별칭 연결, 모호한 이름과 동적 호출의 진단, 구문 오류, 함수 범위 밖 인용 오류를 확인합니다. 모델 연동 테스트는 규칙 외형과 근거 저장을 확인합니다.
- 공개 Composer Semver 3.4.4에서 `Comparator::greaterThan`이 `Comparator::compare`를 호출하는 위치를 확인했습니다. `Semver::satisfies`의 객체 호출은 진단으로 남았습니다. PHP 8.4에서 버전 대소·동일 비교와 범위 밖 버전 입력의 결과 `true`, `false`, `false`를 독립 실행했습니다. 이 실행은 대표 동작 확인이며 라이브러리 전체의 일치율을 측정한 값은 아닙니다. [Composer Semver 3.4.4](https://github.com/composer/semver/tree/198166618906cb2de69b95d7d47e5fa8aa1b2b95)
- 로컬 객체 추적을 적용한 뒤 같은 Composer Semver 소스와 진입점에서 `Comparator::compare`의 `Constraint::matchSpecific` 호출을 `Comparator.php:111`로 연결했습니다. 정적 프로퍼티에 캐시된 파서를 사용하는 `Semver::satisfies`는 계속 진단으로 표시합니다. PHP 8.4에서 기존 입력 세 건의 응답이 유지됐고, Gradle 테스트 104개와 Chromium에서 새 호출과 진단 표시를 확인했습니다. [Comparator 소스](https://github.com/composer/semver/blob/198166618906cb2de69b95d7d47e5fa8aa1b2b95/src/Comparator.php#L107) · [캐시를 사용하는 Semver 소스](https://github.com/composer/semver/blob/198166618906cb2de69b95d7d47e5fa8aa1b2b95/src/Semver.php#L32)

## 팀 파일럿에서 측정할 항목

1. 대표 업무 흐름을 선정하고 사용한 소스 리비전, PHP 또는 Java 런타임 버전, 입력값, 응답, 부작용을 기록합니다. 파일이나 DB에 대한 변경은 테스트 환경에서 확인합니다.
2. 그 흐름의 실제 호출 관계를 테스트 관찰이나 런타임 추적으로 수집합니다. 한 번 실행된 경로와 실행 조건을 기록하고, 실행하지 않은 분기도 구분합니다.
3. 분석기가 연결한 호출 중 실제로 맞는 비율과, 관찰한 호출 중 분석에서 확인된 비율을 각각 집계합니다. 연결이 누락된 호출은 런타임 후보 결정, 구문 미지원, 외부 라이브러리 등으로 원인을 기록합니다.
4. 주요 규칙의 근거를 리뷰하고, 같은 리비전과 런타임의 실제 응답으로 판정을 비교합니다. 근거 인용 검사, 모델 규칙 일치율, 호출 그래프 정확도는 각각 기록합니다.

현재 결과는 공개·합성 예제의 재현을 확인한 것입니다. 회사 프로젝트 정확도와 모델별 규칙 품질은 파일럿에서 측정합니다.
