#!/usr/bin/env bash
# 真 JAR 端到端测试。依赖：Bash、curl、Python 3（仅测试）、JDK 17+。
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
installer="$repo/scripts/install-agent.sh"
jar=${AGENT_TEST_JAR:-$repo/agent/target/file-manager-agent-2.0-beta-build162.jar}
java=${AGENT_TEST_JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/}java}
python=${AGENT_TEST_PYTHON:-python3}
version=2.0-beta-build162
expected_db_hash=B3D28EE78240ABF961F6FA9B1593420006FC78514EFB8FA88971780E8DA12E4B
stage=0
fail() { printf 'FAIL [%s/6] %s\n' "$stage" "$*" >&2; exit 1; }
pass() { printf 'PASS [%s/6] %s\n' "$stage" "$*"; }

stage=1
[[ -f $installer ]] || fail '安装脚本不存在'
bash -n "$installer"
bash -n "${BASH_SOURCE[0]}"
"$python" -c 'import sys
for path in sys.argv[1:]:
    with open(path, "rb") as file:
        data = file.read()
    assert not data.startswith(b"\xef\xbb\xbf") and b"\r" not in data and data.endswith(b"\n"), path
    data.decode("utf-8", errors="strict")' "$installer" "${BASH_SOURCE[0]}"
pass 'bash -n；两个脚本均为 UTF-8 无 BOM、纯 LF'

[[ -s $jar ]] || fail '找不到真实 build162 JAR；可设 AGENT_TEST_JAR'
command -v curl >/dev/null || fail '测试需要 curl'
"$java" -version
hash_file() { "$python" -c 'import hashlib,sys
h = hashlib.sha256()
for chunk in iter(lambda: sys.stdin.buffer.read(1048576), b""): h.update(chunk)
print(h.hexdigest())' < "$1"; }
check_db() {
    local db="$repo/data/file-manager.db" digest size
    digest=$(hash_file "$db")
    size=$(wc -c < "$db")
    [[ ${digest^^} == "$expected_db_hash" && $size -eq 184320 ]] || fail '数据库大小或 SHA-256 不符'
}
check_db

work=$(mktemp -d "${TMPDIR:-/tmp}/fm-agent-test.XXXXXXXX")
work=$(cd -- "$work" && pwd -P)
install="$work/agent offline"
storage="$work/storage #离线"
download="$work/agent download"
download_storage="$work/storage download"
wrong="$work/agent wrong checksum"
control="$work/agent control tls"
server_pid=
cleanup() {
    local status=$? name pid
    trap - EXIT
    for name in "$install" "$download" "$wrong" "$control"; do
        if [[ -f $name/data/agent.pid ]]; then
            pid=$(<"$name/data/agent.pid")
            if ! bash "$installer" --uninstall --no-systemd --install-dir "$name" >&2; then
                status=1
                if [[ $pid =~ ^[1-9][0-9]*$ ]]; then kill "$pid" 2>/dev/null || true; fi
            fi
        fi
    done
    if [[ -n $server_pid ]]; then
        kill "$server_pid" 2>/dev/null || true
        wait "$server_pid" 2>/dev/null || true
    fi
    # 仅删除本次 mktemp 创建并验证过的测试目录。
    if [[ -d $work && ${work##*/} == fm-agent-test.* ]]; then rm -rf -- "$work" || status=1; fi
    check_db
    if (( status == 0 )); then printf '清理完成；数据库 %s 字节，SHA-256 %s\n' 184320 "$expected_db_hash"; fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

random_port() {
    "$python" -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])' | tr -d '\r'
}
invoke() { bash "$installer" --no-systemd --json-result "$@"; }
result() {
    # 使用真正的 JSON 解析器，校验最后一行、全部字段及其类型。
    "$python" -c 'import json,os,re,sys
path, action, port, install, root, version = sys.argv[1:]
line = open(path, encoding="utf-8").read().splitlines()[-1]
prefix = "FM_AGENT_INSTALL_RESULT="
assert line.startswith(prefix), "stdout 最后一行缺少结果前缀"
data = json.loads(line[len(prefix):])
assert set(data) == {"ok","action","mode","endpoint","adminToken","dataToken","tlsEnabled","certSha256","version","installDir","rootDir","serviceName"}
assert data["ok"] is True and data["tlsEnabled"] is False
assert all(isinstance(value, str) for key,value in data.items() if key not in {"ok", "tlsEnabled"})
assert (data["action"],data["mode"],data["endpoint"],data["serviceName"],data["certSha256"]) == (action,"data","http://127.0.0.1:"+port,"file-manager-agent", "")
for key, expected in (("installDir", install), ("rootDir", root)):
    assert os.path.normcase(os.path.normpath(data[key])) == os.path.normcase(os.path.normpath(expected)), key
if action != "uninstall":
    assert data["version"] == version
    for key in ("adminToken", "dataToken"):
        assert re.fullmatch(r"[!-~]{32,4096}",data[key]), key
    assert data["adminToken"] != data["dataToken"]
    sys.stdout.write(data["dataToken"])' "$@" "$version"
}
health() {
    local port=$1 token=$2 status
    status=$(curl --noproxy '*' -sS --max-time 3 -o "$work/health.json" -w '%{http_code}' \
        -H "Authorization: Bearer $token" "http://127.0.0.1:$port/agent/data/v1/health")
    [[ $status == 200 ]] || fail "数据面认证健康检查返回 HTTP $status"
    "$python" -c 'import json,sys; assert json.load(sys.stdin)["healthy"] is True' < "$work/health.json"
}
reject() {
    local expected=$1
    shift
    if invoke "$@" > "$work/rejected.out" 2>&1; then fail "未拒绝：$expected"; fi
    grep -Fq -- "$expected" "$work/rejected.out" || fail "缺少预期中文错误：$expected"
    if grep -Fq FM_AGENT_INSTALL_RESULT= "$work/rejected.out"; then fail '失败时输出了成功结果'; fi
}

stage=2
port=$(random_port)
mkdir -p -- "$storage"
printf '业务数据不得删除\n' > "$storage/业务.txt"
cp -- "$storage/业务.txt" "$work/business.saved"
invoke --jar "$jar" --install-dir "$install" --root-dir "$storage" --java-bin "$java" \
    --bind 127.0.0.1 --port "$port" > "$work/offline.out"
token=$(result "$work/offline.out" install "$port" "$install" "$storage")
[[ -s $install/config/agent.yml && -s $install/data/agent.pid ]] || fail '未生成配置或 PID 文件'
[[ $token == "$(<"$install/data/agent-data.token")" ]] || fail '返回的数据令牌与文件不同'
if [[ $OSTYPE != msys* && $OSTYPE != cygwin* ]]; then
    "$python" -c 'import os,stat,sys
for path in sys.argv[1:]:
    assert stat.S_IMODE(os.stat(path).st_mode) == (0o700 if os.path.isdir(path) else 0o600), path' \
        "$install/config" "$install/data" "$install/config/agent.yml" "$install/data/agent.token" "$install/data/agent-data.token"
fi
health "$port" "$token"
pass '离线 data 安装；生成配置、PID 和合法 JSON，Bearer 健康检查 HTTP 200'

stage=3
# 使用真实 HTTP 服务与操作系统分配的端口，不模拟下载。
"$python" -u -c 'from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import shutil,sys
jar=Path(sys.argv[1]); size=jar.stat().st_size
class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/agent.jar":
            return self.send_error(404)
        self.send_response(200); self.send_header("Content-Length", str(size)); self.end_headers()
        with jar.open("rb") as stream:
            shutil.copyfileobj(stream, self.wfile)
with HTTPServer(("127.0.0.1",0),Handler) as server:
    print(server.server_port, flush=True); server.serve_forever()' "$jar" > "$work/http.port" 2> "$work/http.log" &
server_pid=$!
for (( i=0; i<50; i++ )); do
    [[ ! -s $work/http.port ]] || break
    sleep 0.1
done
read -r http_port < "$work/http.port" || fail '临时 HTTP 服务未启动'
http_port=${http_port%$'\r'}
url="http://127.0.0.1:$http_port/agent.jar"
sha=$(hash_file "$jar")
printf -v bad_sha '%064d' 0
port2=$(random_port)
mkdir -- "$work/download-tmp"
TMPDIR="$work/download-tmp" reject 'SHA-256 校验失败' --url "$url" --sha256 "$bad_sha" --install-dir "$wrong" \
    --root-dir "$work/wrong-storage" --java-bin "$java" --bind 127.0.0.1 --port "$port2"
[[ ! -e $wrong && ! -e $work/wrong-storage && -z $(ls -A -- "$work/download-tmp") ]] || fail '校验失败留下安装或下载文件'
# 两种预置 Token 包含 JSON 特殊字符，也不能被 YAML 占位符或 Shell 展开。
admin_preset='admin-012345678901234567890123456789-"\${LITERAL}'
data_preset='data-012345678901234567890123456789-"\${LITERAL}'
invoke --url "$url" --sha256 "$sha" --install-dir "$download" --root-dir "$download_storage" \
    --java-bin "$java" --bind 127.0.0.1 --port "$port2" --token "$admin_preset" --data-token "$data_preset" > "$work/download.out"
token2=$(result "$work/download.out" install "$port2" "$download" "$download_storage")
[[ $token2 == "$data_preset" && $(<"$download/data/agent.token") == "$admin_preset" ]] || fail '未保留预置令牌'
health "$port2" "$token2"
pass '真实 HTTP 下载；错误 SHA-256 拒绝且清理，正确 SHA-256 安装并通过认证'

stage=4
cp -- "$install/config/agent.yml" "$work/agent.yml.saved"
cp -- "$install/data/agent.token" "$work/admin.saved"
cp -- "$install/data/agent-data.token" "$work/token.saved"
old_pid=$(<"$install/data/agent.pid")
invoke --upgrade --jar "$jar" --install-dir "$install" > "$work/upgrade.out"
new_token=$(result "$work/upgrade.out" upgrade "$port" "$install" "$storage")
[[ $(<"$install/data/agent.pid") != "$old_pid" && $new_token == "$token" ]] || fail '升级没有重启或令牌变更'
cmp -- "$work/agent.yml.saved" "$install/config/agent.yml"
cmp -- "$work/admin.saved" "$install/data/agent.token"
cmp -- "$work/token.saved" "$install/data/agent-data.token"
cmp -- "$jar" "$install/file-manager-agent.jar.bak"
health "$port" "$new_token"
printf 'not a JAR\n' > "$work/bad.jar"
reject '已恢复旧 JAR 并启动旧版本' --upgrade --jar "$work/bad.jar" --install-dir "$install"
cmp -- "$jar" "$install/file-manager-agent.jar"
cmp -- "$work/agent.yml.saved" "$install/config/agent.yml"
cmp -- "$work/admin.saved" "$install/data/agent.token"
cmp -- "$work/token.saved" "$install/data/agent-data.token"
health "$port" "$token"
pass '原地升级；备份、重启、保留配置和令牌，坏 JAR 升级失败后恢复旧版本'

stage=5
for spec in offline download; do
    if [[ $spec == offline ]]; then target=$install; root=$storage; stopped_port=$port
    else target=$download; root=$download_storage; stopped_port=$port2; fi
    stopped_pid=$(<"$target/data/agent.pid")
    args=(); [[ $spec != download ]] || args+=(--purge)
    invoke --uninstall --install-dir "$target" "${args[@]}" > "$work/uninstall.out"
    result "$work/uninstall.out" uninstall "$stopped_port" "$target" "$root"
    [[ ! -e $target/file-manager-agent.jar && ! -e $target/file-manager-agent.jar.bak && ! -e $target/data/agent.pid ]] || fail '卸载后仍有 JAR 或 PID 文件'
    if kill -0 "$stopped_pid" 2>/dev/null || curl --noproxy '*' -sS --max-time 2 "http://127.0.0.1:$stopped_port/" >/dev/null 2>&1; then
        fail '卸载后进程或 HTTP 监听仍存在'
    fi
done
cmp -- "$work/business.saved" "$storage/业务.txt"
cmp -- "$work/agent.yml.saved" "$install/config/agent.yml"
cmp -- "$work/admin.saved" "$install/data/agent.token"
[[ ! -e $download/config && ! -e $download/data && -d $download_storage ]] || fail '--purge 删除范围错误'
pass '停止进程并卸载 JAR；默认保留配置/业务文件，--purge 只清除 config/data'

stage=6
reject '非法 --mode' --mode bad
reject '不得重叠' --install-dir "$work/overlap/agent" --root-dir "$work/overlap" --java-bin "$java" --jar "$jar"
reject '必须为绝对路径' --install-dir "$work/relative" --root-dir relative --java-bin "$java" --jar "$jar"
reject 'Java 17' --install-dir "$work/no-java" --root-dir "$work/no-java-root" --java-bin "$work/not-found/java" --jar "$jar"
pass '非法模式、重叠/相对数据路径、找不到 Java 17 均非零退出并提示中文错误'

# 补充验证：TLS 指纹必须来自实际握手；control 不暴露数据面，purge 不触及共享文件。
keytool="$(dirname -- "$(command -v "$java")")/keytool"
store="$work/test key.p12"
store_password='agent-TLS # "\ascii'
"$keytool" -genkeypair -alias loopback -keyalg RSA -keysize 2048 -validity 1 -dname CN=localhost \
    -storetype PKCS12 -keystore "$store" -storepass "$store_password" -keypass "$store_password" > "$work/keytool.log" 2>&1 || fail '无法生成临时 TLS 测试证书'
control_port=$(random_port)
mkdir -p -- "$control/data" "$control/config"
printf 'shared server configuration\n' > "$control/config/application.yml.saved"
printf 'shared server credential\n' > "$control/data/local-control.token"
invoke --jar "$jar" --mode control --install-dir "$control" --java-bin "$java" --port "$control_port" \
    --tls --keystore "$store" --keystore-password "$store_password" --keystore-type PKCS12 --key-alias loopback \
    --control-token-file data/local-control.token > "$work/control.out"
"$python" -c 'import hashlib,json,socket,ssl,sys
path, port = sys.argv[1:]; port = int(port)
line = open(path, encoding="utf-8").read().splitlines()[-1]
assert line.startswith("FM_AGENT_INSTALL_RESULT=")
result = json.loads(line.split("=",1)[1])
assert result["ok"] is True and result["mode"] == "control" and result["tlsEnabled"] is True
assert result["endpoint"] == f"https://127.0.0.1:{port}" and result["dataToken"] == result["rootDir"] == ""
with ssl._create_unverified_context().wrap_socket(socket.create_connection(("127.0.0.1", port), timeout=3), server_hostname="localhost") as connection:
    fingerprint = hashlib.sha256(connection.getpeercert(binary_form=True)).hexdigest()
assert result["certSha256"].replace(":", "").lower() == fingerprint' "$work/control.out" "$control_port"
control_token=$(<"$control/data/agent.token")
curl --noproxy '*' -kfSs --max-time 3 -H "Authorization: Bearer $control_token" "https://127.0.0.1:$control_port/agent/api/info" > "$work/control.json"
"$python" -c 'import json,sys; d=json.load(sys.stdin); assert d["tlsEnabled"] and not d["mainServerOnline"]' < "$work/control.json"
control_code=$(curl --noproxy '*' -ksS --max-time 3 -o /dev/null -w '%{http_code}' "https://127.0.0.1:$control_port/agent/data/v1/health")
[[ $control_code == 404 ]] || fail 'control 错误开放数据面'
invoke --uninstall --purge --install-dir "$control" > "$work/control-uninstall.out"
[[ $(<"$control/config/application.yml.saved") == 'shared server configuration' && $(<"$control/data/local-control.token") == 'shared server credential' ]] || fail 'control purge 删除或改写主服务文件'
printf 'PASS [补充] control + HTTPS；实际握手指纹匹配，数据面关闭，主服务文件保留\n'
