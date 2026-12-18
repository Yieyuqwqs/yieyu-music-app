#!/bin/bash
# 夜雨 Rust 面板版部署：主服务 admin+密钥分发 + 控制代理 18084。
set -e
PIN="f399104f364373ac3f9b9f84282961a0e7d472dd"
SHA_MAIN="889caa422cf39ef8e2e9789223616a2ebbdbfcb07403897b5d21ca20e325b547"
SHA_CTL="7fd6bb81e929332b0b87bd683ec808ef7fc40bdf22091ebba7a24772e174ba7d"
mkdir -p /opt/yieyu-music-rust-api
fetch() {
  for host in gh-proxy.com ghfast.top; do
    if curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"; then return 0; fi
  done
  curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"
}
fetch yieyu-music-rust-api.b64 /tmp/yieyu.b64
base64 -d /tmp/yieyu.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA_MAIN  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
fetch yieyu-control.b64 /tmp/yieyu-ctl.b64
base64 -d /tmp/yieyu-ctl.b64 > /opt/yieyu-music-rust-api/ctl.tmp
echo "$SHA_CTL  /opt/yieyu-music-rust-api/ctl.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/ctl.tmp /opt/yieyu-music-rust-api/yieyu-control
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-control
grep -q KEYS_FILE /etc/yieyu-music-rust-api.env || echo 'KEYS_FILE=/opt/yieyu-music-rust-api/keys.json' >> /etc/yieyu-music-rust-api.env
printf '[Unit]\nDescription=Yieyu Rust Control Agent\nAfter=network.target\n[Service]\nEnvironmentFile=/etc/yieyu-music-rust-api.env\nExecStart=/opt/yieyu-music-rust-api/yieyu-control\nRestart=always\nRestartSec=2\n[Install]\nWantedBy=multi-user.target\n' > /etc/systemd/system/yieyu-control.service
systemctl daemon-reload
systemctl enable yieyu-control >/dev/null 2>&1 || true
systemctl restart yieyu-music-rust-api
systemctl restart yieyu-control
sleep 1
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep PUBLIC_TOKEN /etc/yieyu-music-rust-api.env | cut -d= -f2)
curl -s http://127.0.0.1:18083/yieyu/v1/admin/status -H "x-yieyu-key: $TOKEN"; echo
curl -s http://127.0.0.1:18084/yieyu/v1/control/status -H "x-yieyu-key: $TOKEN"; echo
echo "安全组记得放行 TCP 18084 面板才能控制启停"
echo MAX_PANEL_DEPLOY_OK
