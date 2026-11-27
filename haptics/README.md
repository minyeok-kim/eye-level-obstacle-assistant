# 진동 제어와 BLE 송신

실사용 경로는 **랩실 서버 → 아이폰 앱 → 조끼 ESP32 → 진동 모듈**이다. 서버가 아이폰 앱에 판단 결과를 보내면, 아이폰 앱이 BLE로 ESP32에 진동 명령을 직접 전달한다. ESP32는 Qwiic I²C 분배 보드를 통해 해당 진동 모듈을 제어한다.

이 폴더에는 조끼에 업로드할 ESP32 코드와 노트북에서 조끼를 테스트하는 Python 코드가 들어 있다.

## ESP32에 올리기

1. Arduino IDE에서 ESP32 보드 패키지 4.0.0을 사용하고 `SparkFun ESP32 Thing Plus C`를 선택한다.
2. 라이브러리 매니저에서 `SparkFun Qwiic Haptic Driver DA7280 Library` 1.1.4를 설치한다.
3. `haptic_controller/haptic_controller.ino`를 열고 USB로 연결한 ESP32에 업로드한다.
4. ESP32의 Qwiic 단자를 분배 보드의 `Main` 단자 하나에 연결한다. 진동 모듈 6개는 분배 보드의 0~5번에 각각 연결한다. 현재 스케치는 부팅할 때 6채널 모두를 초기화한다. 시리얼에 `CH… failed`가 나오면 해당 채널의 케이블과 모듈을 확인한 뒤 ESP32를 재시작한다.

| 방향 | 일반 | 긴급 | 보행 정지 |
| --- | --- | --- | --- |
| 왼쪽 | `LN` · 4번 | `LU` · 4·5번 | `LS` · 4·5번 + 정면 정지 리듬 |
| 정면 | `CN` · 2번 | `CU` · 2·3번 | `CS` · 정면 정지 리듬 |
| 오른쪽 | `RN` · 0번 | `RU` · 0·1번 | `RS` · 0·1번 + 정면 정지 리듬 |

일반 경고는 해당 모터가 0.3초 울리고 0.3초 쉬기를 반복한다. 긴급 경고는 두 모터가 연속으로 울린다. 보행 정지 시에는 정면 2·3번이 동시에 100ms 울리고 80ms 쉰 뒤 다시 100ms 울린다. 이 두 박자가 600ms마다 반복된다. 정지 중 방향만 바뀌면 정면 리듬은 이어진다.

`OFF`, BLE 연결 해제, 명령 유효 시간 만료 시 모든 모터가 멈춘다. USB로 단독 테스트할 때는 BLE를 끊고 115200 baud 시리얼 모니터에 `l/L`(왼쪽), `c/C`(정면), `r/R`(오른쪽)을 보낸다. 소문자는 일반, 대문자는 긴급이다. `1/2/3`은 왼쪽·정면·오른쪽 보행 정지 신호이고, `x`는 해제다.

## 실사용에서 아이폰 앱이 보내는 명령

아이폰 앱은 영상 스트림이 시작되면 `Capstone-Haptic`에 연결하고 `READY`를 확인한다. 서버가 선택한 대상의 전방 깊이(`decision.target.distance_m`)와 기존 경고 방향·단계(`decision.command`)를 읽어 ESP32에 BLE로 직접 보낸다. 대상이 긴급이고 전방 깊이가 1.2m 이하이면 방향에 따라 `LS`·`CS`·`RS`로 보낸다.

`LS 42 750`은 왼쪽 장애물에 대한 보행 정지, 이번 BLE 연결의 42번 명령, 보드가 받은 뒤 750ms 동안 유효하다는 뜻이다. ESP32는 1~750ms의 유효 시간을 받는다. 앱은 서버 결과가 도착한 시각부터 유효 시간을 계산하고, BLE 송신 대기 시간을 빼고 보낸다. 진동을 해제하는 명령은 `OFF 43`처럼 순서 번호만 붙인다. 같은 경고가 이어지면 새 명령이 만료 전에 도착해야 한다. 앱의 정지 명령을 쓰려면 위 ESP32 펌웨어도 함께 올린다.

## 노트북에서 조끼만 무선 테스트

업로드 후에는 ESP32를 배터리로 켜고, 노트북에서 Bluetooth를 켠다. Python 3.13 환경의 저장소 루트에서 실행한다.

```powershell
python -m pip install -r haptics/requirements.txt
python haptics/ble_sender.py CN --seconds 2.5
python haptics/ble_sender.py CU --seconds 2
```

송신기는 `Capstone-Haptic`을 검색해 연결하고 보드 상태 `READY`를 확인한다. 테스트 중 약 100ms마다 명령을 갱신하고 종료 시 `OFF`를 보낸다.

## 노트북으로 서버 판단을 받아 조끼 테스트

서버 판단으로 조끼를 시험할 때는 `live_bridge.py`로 TCP 결과를 받아 ESP32에 BLE 명령을 보낼 수 있다. 서버에서 접근할 수 있는 **노트북 IP**로 수신기를 실행한다. 같은 컴퓨터에서 두 프로세스를 실행할 때는 기본 주소 `127.0.0.1`을 쓴다.

```powershell
python -m haptics.live_bridge --host 192.168.0.20 --port 8765
```

`192.168.0.20`은 예시다. 실제 노트북 IP로 바꾸고, 팀 서버의 비동기 프레임 처리 루프에서 다음과 같이 연결한다. 서버의 `DecisionPublisher`는 Python 표준 라이브러리만 사용한다. `publisher`는 스트림 시작 시 한 번 만들고, 프레임마다 새 판단을 한 곳에서 순서대로 보낸다. 스트림 종료 시에는 `await publisher.close()`를 호출한다.

```python
from haptics.live_bridge import DecisionPublisher

publisher = DecisionPublisher("<노트북_IP>", 8765)

# 기존 프레임 처리 함수 안
result = engine.update(frame, image_size=(width, height))
await publisher.publish(result)
```

두 컴퓨터의 시각을 동기화하면 브리지가 전송 중 경과한 시간을 빼고 남은 유효 시간만 전달한다. 수명이 지난 경고는 `OFF`로 변환한다. 수신기는 프로젝트 내부 네트워크에서 실행한다.

판단과 BLE를 한 Python 프로세스에서 구동한다면 `haptics.ble_sender.connect_haptics()`로 연결을 열어 두고, 프레임마다 `await sender.send_decision(result["command"])`를 호출해 TCP 구간을 생략할 수 있다. 송신기는 `direction`과 `level`을 읽고, 실제 모터 채널은 ESP32에서 정한다.

