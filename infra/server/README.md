# 제공 EC2 실행 기반

대상은 `sample-f03f5d49@example.invalid`, Ubuntu 24.04 amd64다. PEM은 서버·저장소에 복사하지 않고 접속하는 PC에서만 사용한다.

`bootstrap.sh`는 신규 서버에 Docker 공식 APT 저장소의 서명키를 확인하고 Engine·CLI·containerd·Buildx·Compose 플러그인을 설치한다. 기존 Docker·daemon 설정·배포 경로가 있으면 중단한다. 공식 저장소·서명키만 이미 존재할 경우 예상 내용과 정확히 일치할 때만 이어갈 수 있다. 반복 실행용 업그레이드 스크립트가 아니며, 사용 전 실제 서버와 기존 기록을 확인한다. 전체 OS 업그레이드·충돌 패키지 자동 제거는 하지 않는다.

Docker 명령은 `sudo docker`로 실행한다. ubuntu를 docker 그룹에 추가하거나 Docker API를 TCP로 열지 않는다. 신규 daemon 설정은 local 로그 드라이버, 파일당 10MB·최대 3개, live-restore를 사용한다. 서비스별 로그 설정이 있으면 그 설정이 우선한다.

## 배포 경로

| 경로 | 용도 |
|---|---|
| /opt/sai42/releases | 버전별 배포 파일 |
| /opt/sai42/shared/config | 비밀값 없는 공유 설정 |
| /opt/sai42/shared/certs | 서버·RDS 접속용 인증서 |
| /opt/sai42/shared/secrets | 운영 비밀값, ubuntu만 접근하는 0700 디렉터리 |
| /opt/sai42/state | 배포 상태 기록 |

위 디렉터리만 신규 생성하며 /home·/opt 등 기존 상위 경로 권한은 바꾸지 않는다. secrets 외 신규 경로는 ubuntu 소유 0750이다. 비밀값 파일은 이후 생성 시 0600으로 관리하며 저장소·이미지·빌드 로그에 포함하지 않는다.

## 네트워크

| 네트워크 | 성격 | 배치 방향 |
|---|---|---|
| sai42-internal | internal bridge, 직접 외부 egress 없음 | Redis 등 내부 서비스와 BE·AI 간 통신 |
| sai42-edge | 외부 egress 가능한 bridge | 프록시 및 외부 API가 필요한 BE·AI |

외부 호출이 필요한 앱은 적절한 두 네트워크에 연결한다. 실제 Compose에서는 외부 네트워크로 명시해 사용한다. 두 네트워크의 기본 published-port 바인딩 주소는 127.0.0.1이며, 이 옵션은 컨테이너의 outbound 연결을 막는 설정이 아니다. Nginx의 공개 포트·UFW 80/443·TLS 구성은 후속 배포 단계에서 명시적으로 정한다. DB·Redis는 호스트 포트를 공개하지 않는 방향이다.

UFW 활성·SSH 22 허용을 유지한다. Docker는 자체 네트워크/패킷 필터 규칙을 생성하므로 UFW 상태만으로 컨테이너 포트 차단을 보장하지 않는다. 포트 바인딩과 실제 외부 접근을 함께 확인한다.

## 확인 명령

```sh
sudo docker version
sudo docker compose version
systemctl is-active docker containerd ssh
sudo ufw status verbose
sudo docker network inspect sai42-internal sai42-edge
sudo docker ps
```

앱·CI Runner·Nginx·Redis·운영 DB는 이 bootstrap에 포함되지 않는다. RDS·S3·GPU는 지급 후 접속 권한과 네트워크를 확인해 연결한다.

## 2026-10-26 적용 결과

제공 EC2에 Docker Engine/CLI 29.9.2, Compose 5.6.1, Buildx 0.38.1, containerd 2.4.2를 설치했다. Docker·containerd는 active/enabled 상태다. 실제 OS 재부팅은 하지 않았으며 자동 시작 설정을 확인했다.

포트 미공개 임시 BusyBox 컨테이너로 실행, 내부 네트워크의 서비스 이름 DNS/HTTP 통신, 다른 네트워크에서의 접근 차단을 확인했다. 서비스·로그·경로·네트워크·SSH·UFW 관련 최종 확인 24개를 통과했고 테스트 컨테이너는 정리했다. BusyBox 이미지는 캐시에 남아 있다.

UFW 활성·인바운드 SSH 22 허용을 유지했고 공개 TCP 리스너는 22번뿐이었다. Docker 설치에 따른 bridge·NAT·forwarding 규칙은 생성됐다. 공개 앱·TLS·RDS 연동 성공을 뜻하지 않는다.

참고: [Docker Ubuntu 설치](https://docs.docker.com/engine/install/ubuntu/), [Docker bridge 네트워크](https://docs.docker.com/engine/network/drivers/bridge/).
