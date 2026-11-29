# Spelunk

Spring MVC와 MyBatis 기반 Java 웹앱의 API 호출 흐름과 테이블 접근을 소스에서 추출합니다. 분석 결과에는 파일 경로와 라인 번호, 해결하지 못한 호출이나 동적 SQL의 진단이 포함됩니다.

분석 대상은 선택한 루트의 소스입니다. 심볼릭 링크, 숨김 폴더, 빌드 결과 및 `src/test`는 제외합니다. 분석이 지원하는 SQL 범위를 벗어난 경우 진단을 남깁니다.

## 빌드와 테스트

JDK 17 이상과 Gradle 8.14 이상이 필요합니다.

```sh
gradle test
```

공개 JPetStore 6.4.0을 수동으로 기록한 URL·HTTP 메서드 매핑 및 API→SQL 연결과 비교하려면 다음 명령을 실행합니다.

```sh
git clone --depth 1 --branch jpetstore-6.4.0 https://github.com/mybatis/jpetstore-6.git demo/jpetstore-6.4.0
SPELUNK_JPETSTORE="$PWD/demo/jpetstore-6.4.0" gradle test
```

비교에는 컨트롤러 메서드에서 정적으로 도달할 수 있는 SQL을 포함합니다. 리다이렉트, 뷰 렌더링, Spring 전역 어드바이스, 런타임 실행 횟수는 측정 범위 밖입니다. 기준 데이터는 [JPetStore 검증 자료](src/test/resources/jpetstore-6.4.0-routes-and-sql.tsv)에 있습니다.

[PRD](prd.md) · [기여 절차](CONTRIBUTING.md)
