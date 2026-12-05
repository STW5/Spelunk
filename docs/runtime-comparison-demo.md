# PHP 실행 비교 예제

체크아웃을 실제로 실행한 결과를 정적 호출 트리와 비교합니다. PHP 8.1 이상과 Tokenizer, PDO SQLite가 필요합니다. 아래 명령은 저장소 루트에서 실행합니다.

```sh
./gradlew bootJar
jar=build/libs/spelunk.jar
db=build/runtime-demo.db

java -jar "$jar" scan examples/runtime-comparison/src \
  --entry 'checkout=php:checkout\run' --db "$db"
scan_id=$(java -jar "$jar" routes --db "$db" | jq -er '.meta.scan_id')
php examples/runtime-comparison/observe.php "$scan_id" > build/runtime-observations.json
java -jar "$jar" record-run entry:checkout build/runtime-observations.json --db "$db"
java -jar "$jar" web --spelunk.web.database="$db"
```

브라우저에서 [체크아웃 실행 비교](http://localhost:8080/#project=default&route=entry%3Acheckout&tab=run)를 엽니다. 케이스마다 메모리 SQLite DB를 새로 만들고 주문 테이블의 행 수를 실행 전후에 읽습니다. 호출 기록은 진입점 아래의 예제 함수가 실제로 실행될 때 수집합니다.

| 케이스 | 실행에서 본 호출 | 관찰 응답 | DB 변경 |
| --- | --- | --- | --- |
| `accepted-order` | 직접 호출 `quote`, 변수에 저장한 함수의 호출 `writeOrder` | 상태 `201`, 합계 `30` | `orders`에 1행 삽입 |
| `invalid-quantity` | 직접 호출 `reject` | 상태 `422`, 수량 오류 | 0건 |

정적 트리에는 직접 호출인 `quote`와 `reject`가 나타납니다. `writeOrder`는 실행에서만 관찰되고, 승인 케이스에서 `reject`는 정적 트리에만 남습니다. 관찰 파일의 `response`는 실제 함수 반환값을, `sourceRevision`은 실행한 소스의 SHA-256을 기록합니다. 이 PHP 예제의 DB 변경은 실측값으로 표시합니다. 테이블별 정적 쓰기 근거는 MyBatis 분석이 있는 진입점에서 확인합니다.
