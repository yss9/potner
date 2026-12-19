# 명령 회신과 센서 저장 실험

공개본 0353761에서 이어지는 2026년 11월과 12월의 Codex 후속 작업이다. 앱의 시간축과 서버의 명령 결과 잠금은 이 브랜치의 앱·서버 코드에 적용했다. 발행 대기열과 커밋 묶음은 실험 폴더에서만 실행된다. 실장치 동작과 운영 MQTT 전달은 측정하지 않았다.

## 같은 회신이 동시에 도착하면

11월에는 트랜잭션이 같은 명령을 동시에 읽는 상황을 만들었다. 명령 행을 잠근 뒤 처리 상태를 확인하자 완료 이벤트와 모의 송풍 요청이 각각 2회에서 1회로 줄었다. 별도로 [동시 출발 24쌍](november/command-results.csv)에서 첫 4쌍을 빼고 각 40건을 집계했다. 수정 전에는 40건이 모두 반영됐고, 수정 후에는 20건을 반영하고 20건을 중복으로 판정했다. 경로가 달라져 지연 차이를 순수한 속도 개선으로 해석하기 어렵다.

[12월 발행 실험](dispatch/comparison.csv)은 SQLite와 브로커 대역을 이용했다. 명령 10건 중 5건을 저장 직후 발행 전에 중단했다. 직접 발행은 5건, 대기 행을 기록하는 방식은 재시작 후 총 10건의 회신을 반영했다. 수락 여부가 불명이고 회신도 없으면 재발행을 보류했다. 정상 명령 1,000건과 작업자 16명 조건에서는 대기 행 방식의 경과 시간 중앙값이 2.211초에서 3.827초로 늘었다. 조건별 5회다.

## 저장 속도와 확인 지연

11월 초기 4종 센서 묶음 1만 건을 [H2](november/h2.csv)와 [MySQL](november/mysql.csv)에서 비교했다. 쓰기 호출은 4만 회에서 1만 회로 줄었고 저장된 4만 행의 해시는 같았다. MySQL 8.0.36의 단일 연결 3회 중앙값은 11.456초에서 13.743초로 늘었다. 별도 구간 측정에서 커밋 대기가 늘었다. [건별 커밋](november/sensor-commit1.csv), [20건 단위](november/sensor-commit20.csv), [flush 설정 변경](november/sensor-flush2.csv)은 롤백 범위나 내구성이 달라 따로 비교한다. 0회차는 예열이다.

12월에는 4종 묶음 1,000건을 한 연결로 보냈다. 네 행을 한 번에 INSERT하고 매번 커밋한 B1과 20건마다 커밋한 B2x20을 비교했다. 전체 시간 중앙값은 2.130초에서 0.759초로 줄었지만 메시지별 확인 지연 p95의 중앙값은 5.522ms에서 40.483ms로 늘었다. 실시간 수집은 건별 커밋을 유지했다.

- [센서 요약](sensors/primary-summary.csv)의 B0은 개별 INSERT, B3는 인덱스 추가 조건이다. 단건 입력과 4종 입력은 구분한다. 재개 시 다른 서버에서 실행한 회차는 [대조표](sensors/sensitivity.csv)의 same_server로 구분한다.
- [센서 원장](sensors/measurements.csv)과 [명령 원장](dispatch/measurements.csv)은 회차별 지표다. 예열과 미실행을 포함하며 단위는 unit 열에 있다. 검산 시 실제 관측값과 요약표에 지정된 실행 묶음만 사용한다.
- 앱 차트는 10시간 중 피크가 1·5·9시간에 있는 입력을 폭 100px에 표시했다. [수정 전](november/chart-before.csv)에는 모두 50px 부근에 찍혔다. [경과 시간 적용 후](november/chart-after.csv)에는 각각 10·50·90px에서 오차가 0.1px 미만이었다.

## 실행

저장소 루트에서 Python 3.13으로 실행한다. 출력 디렉터리는 매번 새 이름을 쓴다.

~~~sh
python benchmarks/verify.py
python benchmarks/dispatch/regression.py
python benchmarks/dispatch/final_experiment.py --output benchmarks/dispatch/raw/run01 --repeats 5
~~~

Windows에서 JDK 21과 MySQL Server 8.0.36을 사용했다. 기본 설치 위치가 다르면 PORTFOLIO_MYSQL_BIN으로 bin 폴더를 지정한다. 런처는 루프백의 새 포트와 임시 데이터 디렉터리를 쓴다. 센서 실험은 로컬 Maven 캐시에 Connector/J 9.7.0이 필요하다. Spring 검증은 서버 런타임 의존성 JAR와 컴파일 의존성 JAR를 모은 디렉터리를 POTNER_LIB로 지정한다. 세 JVM이 차례로 명령 생성, 복구, 결과 대조를 수행한다. 생성된 로그에는 로컬 경로가 들어가므로 raw 폴더는 Git에서 제외했다.

~~~sh
python benchmarks/sensors/run.py pilot pilot01
python benchmarks/sensors/run.py main main01 --cases scale1000
python benchmarks/spring/run.py --output qa01 --run
~~~
