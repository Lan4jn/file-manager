#!/usr/bin/env bash
set -euo pipefail
umask 077

usage() {
    cat <<'HELP'
独立 File Manager Agent 安装、升级与卸载
用法：install-agent.sh [参数]
  --mode data|control             默认 data；control 仅监听回环并连接同机主服务
  --jar 路径 | --url HTTP(S)地址   优先使用 --jar，其次 --url，否则查找脚本同目录的版本化 JAR
  --sha256 64位十六进制摘要        可校验所选 JAR；通过 HTTP 下载时请从可信渠道取得摘要
  --install-dir 目录              data: /opt/file-manager-agent；control: /opt/file-manager
  --bind IP --port 端口           data: 0.0.0.0；control: 127.0.0.1；默认端口 19091
  --endpoint-host 主机/IP         对外地址；通配监听时自动探测非回环 IP
  --root-dir 绝对路径             data 默认 /srv/file-manager/agent-storage
  --token 令牌 --data-token 令牌   不指定时由 Agent 安全生成；预置令牌为 32–4096 位可见 ASCII
  --control-token-file 路径       control 默认使用安装目录内 data/local-control.token
  --read-only                    data 只读
  --tls --keystore 路径            启用 HTTPS；默认 HTTP，仅限可信内网
  --keystore-password 密码 --keystore-type 类型 --key-alias 别名
  --service-name 名称 --user 用户   默认 file-manager-agent；默认使用当前用户
  --java-bin 路径 --no-systemd     后台模式使用 data/agent.pid；后台模式需以服务用户执行
  --upgrade                      停止旧进程、备份 JAR、保留配置与令牌后重启
  --uninstall [--purge]            卸载；默认保留 config/data 和业务目录，purge 也不删除业务目录
                                 卸载后重装前请备份并移走保留的 agent.yml
  --json-result                  最后一行输出 FM_AGENT_INSTALL_RESULT=；包含敏感令牌，勿记录或公开
  --help, -h                     显示本帮助
示例：
  curl -fsSL https://example.com/install-agent.sh | sudo bash -s -- --url https://example.com/file-manager-agent.jar --sha256 <可信摘要>
  sudo bash install-agent.sh --jar ./file-manager-agent-2.0-beta-build162.jar --mode data
  sudo bash install-agent.sh --upgrade --jar ./file-manager-agent-new.jar --install-dir /opt/file-manager-agent
  sudo bash install-agent.sh --uninstall --install-dir /opt/file-manager-agent
HELP
}

die() { printf '错误：%s\n' "$*" >&2; exit 1; }
note() { printf '%s\n' "$*" >&2; }
mode=data action=install jar_source= url= checksum= install_dir= root_dir= bind= port= endpoint_host=
service_name=file-manager-agent run_user= java_bin= backend=systemd json=false purge=false
admin_token= data_token= control_file= read_only=false tls=false keystore= store_password= store_type=PKCS12 key_alias=
while (( $# )); do
    case "$1" in
        -h|--help) usage; exit 0 ;;
        --no-systemd) backend=pid ;;
        --json-result) json=true ;;
        --read-only) read_only=true ;;
        --tls) tls=true ;;
        --purge) purge=true ;;
        --upgrade|--uninstall)
            [[ $action == install ]] || die '不能同时指定多项运维操作'
            action=${1#--} ;;
        --mode|--jar|--url|--sha256|--install-dir|--root-dir|--bind|--port|--endpoint-host|--service-name|--user|--java-bin|--token|--data-token|--control-token-file|--keystore|--keystore-password|--keystore-type|--key-alias)
            [[ $# -ge 2 && $2 != --* ]] || die "参数 $1 缺少值"
            case "$1" in
                --mode) mode=$2 ;; --jar) jar_source=$2 ;; --url) url=$2 ;; --sha256) checksum=$2 ;;
                --install-dir) install_dir=$2 ;; --root-dir) root_dir=$2 ;; --bind) bind=$2 ;;
                --port) port=$2 ;; --endpoint-host) endpoint_host=$2 ;; --service-name) service_name=$2 ;;
                --user) run_user=$2 ;; --java-bin) java_bin=$2 ;; --token) admin_token=$2 ;;
                --data-token) data_token=$2 ;; --control-token-file) control_file=$2 ;;
                --keystore) keystore=$2 ;; --keystore-password) store_password=$2 ;;
                --keystore-type) store_type=$2 ;; --key-alias) key_alias=$2 ;;
            esac
            shift ;;
        *) die "未知参数：$1（使用 --help 查看帮助）" ;;
    esac
    shift
done
[[ $mode == data || $mode == control ]] || die '非法 --mode：只支持 data 或 control'
[[ $purge == false || $action == uninstall ]] || die '--purge 只能与 --uninstall 一起使用'
[[ -z $checksum || $checksum =~ ^[0-9a-fA-F]{64}$ ]] || die '--sha256 必须为 64 位十六进制摘要'

windows=false
case $OSTYPE in msys*|cygwin*) windows=true ;; esac
native_path() {
    if "$windows"; then cygpath -am -- "$1"; else printf '%s\n' "$1"; fi
}
shell_path() {
    if "$windows"; then cygpath -u -- "$1"; else printf '%s\n' "$1"; fi
}
# 在创建目录前解析既有父目录的符号链接，并归一化尚不存在的路径。
canonical_dir() {
    local rest=$1 result=/ part candidate
    while [[ -n $rest ]]; do
        part=${rest%%/*}
        if [[ $rest == */* ]]; then rest=${rest#*/}; else rest=; fi
        case $part in
            ''|.) continue ;;
            ..) result=${result%/*}; result=${result:-/}; continue ;;
        esac
        candidate=${result%/}/$part
        if [[ -e $candidate || -L $candidate ]]; then
            result=$(cd -P -- "$candidate" && pwd -P) || return 1
        else
            result=$candidate
        fi
    done
    printf '%s\n' "$result"
}
absolute_path() { [[ $1 == /* || ( $windows == true && $1 =~ ^[a-zA-Z]:[/\\] ) ]]; }
plain_path() { [[ ! $1 =~ [[:cntrl:]] ]] || die '路径不得包含控制字符'; }
install_dir=${install_dir:-$([[ $mode == data ]] && printf /opt/file-manager-agent || printf /opt/file-manager)}
plain_path "$install_dir"
install_dir=$(shell_path "$install_dir")
[[ $install_dir == /* ]] || install_dir=$PWD/$install_dir
install_dir=$(canonical_dir "$install_dir") || die '无法解析 --install-dir'
[[ $install_dir != / && ! ( $windows == true && $install_dir =~ ^/[a-zA-Z]$ ) ]] || die '禁止把文件系统根目录作为安装目录'
plain_path "$install_dir"
install_native=$(native_path "$install_dir")
config_dir=$install_dir/config
state_dir=$install_dir/data
config=$config_dir/agent.yml
admin_file=$state_dir/agent.token
data_file=$state_dir/agent-data.token
pid_file=$state_dir/agent.pid
log_file=$state_dir/agent.log
jar=$install_dir/file-manager-agent.jar
backup=$jar.bak
state=$install_dir/.fm-agent-install

if [[ $OSTYPE == linux* && $EUID == 0 ]]; then
    ancestor=$install_dir
    while [[ $ancestor != / ]]; do
        if [[ -d $ancestor ]]; then
            owner_mode=$(stat -c '%u %a' -- "$ancestor") || die '无法核验安装目录归属'
            owner=${owner_mode%% *} perms=${owner_mode#* }
            if [[ $owner != 0 ]] || { (( (8#$perms & 0022) != 0 )) && { [[ $ancestor == "$install_dir" ]] || (( (8#$perms & 01000) == 0 )); }; }; then
                die 'root 运维要求安装目录及父目录由 root 控制，且不能被其他用户改写'
            fi
        fi
        parent=${ancestor%/*}
        ancestor=${parent:-/}
    done
fi

json_string() {
    local value=$1 char escaped i
    local LC_ALL=C
    value=${value//\\/\\\\}
    value=${value//\"/\\\"}
    for (( i=1; i<32; i++ )); do
        printf -v escaped '\\u%04x' "$i"
        printf -v char '%b' "${escaped/\\u00/\\x}"
        value=${value//"$char"/"$escaped"}
    done
    printf '"%s"' "$value"
}
yaml_string() {
    local value=$1
    # AgentConfig 还会展开 YAML 中的环境占位符；拒绝可能被二次解释的输入。
    [[ ! $value =~ \$\{[A-Za-z_] ]] || die 'YAML 配置参数不得包含 ${...} 环境占位符'
    value=$(json_string "$value")
    value=${value//$'\xc2\x85'/\\u0085}
    value=${value//$'\xe2\x80\xa8'/\\u2028}
    value=${value//$'\xe2\x80\xa9'/\\u2029}
    printf '%s' "$value"
}
version= cert=
if [[ $action != install ]]; then
    [[ -f $state && ! -L $state ]] || die '找不到本脚本管理的安装；请检查 --install-dir 和 --mode'
    if [[ $OSTYPE == linux* && $EUID == 0 ]]; then
        [[ $(stat -c '%u %a' -- "$state") == '0 600' ]] || die '安装状态文件必须归 root 所有且权限为 600'
    fi
    fields=()
    while IFS= read -r -d '' field; do fields+=("$field"); done < "$state"
    [[ ${#fields[@]} == 14 && ${fields[0]} == fm-agent-v1 && ${fields[1]} == "$install_dir" ]] || die '安装状态文件无效'
    mode=${fields[2]} backend=${fields[3]} service_name=${fields[4]} run_user=${fields[5]}
    bind=${fields[6]} port=${fields[7]} endpoint_host=${fields[8]} root_dir=${fields[9]} tls=${fields[10]}
    old_java_bin=${fields[11]}
    java_bin=${java_bin:-$old_java_bin}
    version=${fields[12]} cert=${fields[13]}
    [[ $mode == data || $mode == control ]] || die '安装状态文件的模式无效'
    [[ $backend == pid || $backend == systemd ]] || die '安装状态文件的服务类型无效'
    [[ $tls == true || $tls == false ]] || die '安装状态文件的 TLS 状态无效'
else
    [[ ! -e $state && ! -L $state && ! -e $jar && ! -L $jar ]] || die '已有 Agent 安装，请使用 --upgrade'
    [[ ! -e $config && ! -L $config ]] || die '已有 config/agent.yml；请先备份并移走，避免覆盖现有配置'
    if [[ $mode == data ]]; then
        bind=${bind:-0.0.0.0}
        root_dir=${root_dir:-/srv/file-manager/agent-storage}
        [[ -z $control_file ]] || die '仅 control 模式支持 --control-token-file'
    else
        bind=${bind:-127.0.0.1}
        [[ -z $root_dir && -z $data_token && $read_only == false ]] || die 'control 模式不支持数据面参数'
    fi
    port=${port:-19091}
    run_user=${run_user:-$(id -un)}
fi

if [[ $mode == data ]]; then
    plain_path "$root_dir"
    absolute_path "$root_dir" || die '--root-dir 必须为绝对路径'
    root_dir=$(canonical_dir "$(shell_path "$root_dir")") || die '无法解析 --root-dir'
    compare_install=$install_dir compare_root=$root_dir
    if "$windows"; then compare_install=${compare_install,,}; compare_root=${compare_root,,}; fi
    case "$compare_install/" in "${compare_root%/}/"*) die '--root-dir 与 --install-dir 不得重叠' ;; esac
    case "$compare_root/" in "${compare_install%/}/"*) die '--root-dir 与 --install-dir 不得重叠' ;; esac
    plain_path "$root_dir"
fi
[[ $service_name =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,79}$ ]] || die '--service-name 只能包含字母、数字、点、下划线和连字符'
[[ $port =~ ^[0-9]{1,5}$ ]] && (( 10#$port > 0 && 10#$port <= 65535 )) || die '--port 必须介于 1 和 65535'
port=$((10#$port))
[[ $bind =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ || ( $bind == *:* && $bind =~ ^[0-9a-fA-F:]+$ ) ]] || die '--bind 必须为 IPv4 或 IPv6 地址'
if [[ $mode == control && $bind != 127.* && $bind != ::1 ]]; then die 'control 模式只允许监听回环地址'; fi
if [[ -z $endpoint_host ]]; then
    case $bind in
        0.0.0.0|::)
            if command -v ip >/dev/null 2>&1; then
                family=-4; [[ $bind != :: ]] || family=-6
                endpoint_host=$(ip "$family" -o addr show scope global 2>/dev/null | awk 'NR == 1 {split($4,a,"/"); print a[1]}' || true)
            fi
            if [[ -z $endpoint_host && $bind == 0.0.0.0 ]]; then
                endpoint_host=$(hostname -I 2>/dev/null | awk '{for(i=1;i<=NF;i++) if ($i ~ /^[0-9]+\./ && $i !~ /^127\./) {print $i; exit}}' || true)
            fi
            endpoint_host=${endpoint_host:-127.0.0.1} ;;
        *) endpoint_host=$bind ;;
    esac
fi
endpoint_host=${endpoint_host#\[}; endpoint_host=${endpoint_host%\]}
[[ $endpoint_host =~ ^[A-Za-z0-9][A-Za-z0-9.-]*$ || ( $endpoint_host == *:* && $endpoint_host =~ ^[0-9a-fA-F:]+$ ) ]] || die '--endpoint-host 必须为主机名或 IP，不包含协议、路径或端口'
url_host() { if [[ $1 == *:* ]]; then printf '[%s]' "$1"; else printf '%s' "$1"; fi; }
scheme=http; if "$tls"; then scheme=https; fi
endpoint=$scheme://$(url_host "$endpoint_host"):$port
probe_host=$bind
case $bind in 0.0.0.0) probe_host=127.0.0.1 ;; ::) probe_host=::1 ;; esac
probe_url=$scheme://$(url_host "$probe_host"):$port/

for path in "$config_dir" "$state_dir" "$config" "$admin_file" "$data_file" "$pid_file" "$log_file" "$jar" "$backup"; do
    [[ ! -L $path ]] || die "拒绝使用符号链接：$path"
done
unit=/etc/systemd/system/$service_name.service
unit_marker="# file-manager-agent installer: $install_dir"
if [[ $backend == systemd ]]; then
    (( EUID == 0 )) || die '管理 systemd 服务需要 root；也可用 --no-systemd 在当前用户下运行'
    command -v systemctl >/dev/null && systemctl show -p Version >/dev/null 2>&1 || die 'systemd 不可用；请使用 --no-systemd'
    [[ ! -L $unit ]] || die '拒绝覆盖或移除符号链接形式的 systemd unit'
    if [[ $action == install ]]; then
        load_state=$(systemctl show -p LoadState --value "$service_name.service" 2>/dev/null || true)
        [[ ! -e $unit && ( -z $load_state || $load_state == not-found ) ]] || die '已有同名 systemd 服务，请指定其他 --service-name'
    else
        IFS= read -r first_line < "$unit" || die '无法读取已有 systemd unit'
        [[ $first_line == "$unit_marker" ]] || die 'systemd unit 不属于该安装目录'
    fi
fi

if [[ $action != uninstall ]]; then
    command -v id >/dev/null && id -u "$run_user" >/dev/null 2>&1 || die '指定的系统用户不存在'
    [[ $backend != pid || $run_user == "$(id -un)" ]] || die '--no-systemd 请直接以 --user 指定的用户运行'
fi
remove_temp() { if [[ -n ${staged:-} ]]; then rm -f -- "$staged"; fi; }
cleanup() {
    local rc=$?
    remove_temp
    if [[ -n ${download_file:-} ]]; then rm -f -- "$download_file"; fi
    if [[ -n ${verified_file:-} ]]; then rm -f -- "$verified_file"; fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# 不仅检查 PID 存活，还检查进程的安装目录标记，避免误停复用该 PID 的进程。
managed_pid() {
    local pid=$1 arg args
    kill -0 "$pid" 2>/dev/null || return 1
    if [[ -r /proc/$pid/cmdline ]]; then
        while IFS= read -r -d '' arg || [[ -n $arg ]]; do
            if "$windows"; then arg=${arg#\"}; arg=${arg%\"}; fi
            [[ $arg != "-Dfm.agent.install.dir=$install_native" ]] || return 0
        done < "/proc/$pid/cmdline"
        return 2
    fi
    args=$(ps -p "$pid" -o args= 2>/dev/null) || return 1
    [[ "$args " == *"-Dfm.agent.install.dir=$install_native "* ]] || return 2
}
stop_agent() {
    if [[ $backend == systemd ]]; then systemctl stop "$service_name.service"; return; fi
    [[ -f $pid_file ]] || return 0
    local pid rc i
    pid=$(<"$pid_file")
    [[ $pid =~ ^[1-9][0-9]*$ ]] || die 'PID 文件无效，未停止任何进程'
    if managed_pid "$pid"; then
        kill -TERM "$pid" 2>/dev/null || true
        for (( i=0; i<50; i++ )); do
            managed_pid "$pid" || break
            sleep 0.1
        done
        if managed_pid "$pid"; then
            kill -KILL "$pid" 2>/dev/null || true
            for (( i=0; i<20; i++ )); do
                managed_pid "$pid" || break
                sleep 0.1
            done
            if managed_pid "$pid"; then die '无法停止 Agent 进程'; fi
        fi
    else
        rc=$?
        if (( rc == 2 )); then note 'PID 已被其他进程占用，未向其发送信号'; fi
    fi
    rm -f -- "$pid_file"
}

emit_result() {
    local result_root=
    if [[ -n $root_dir ]]; then result_root=$(native_path "$root_dir"); fi
    if "$json"; then
        printf 'FM_AGENT_INSTALL_RESULT={"ok":true,"action":%s,"mode":%s,"endpoint":%s,"adminToken":%s,"dataToken":%s,"tlsEnabled":%s,"certSha256":%s,"version":%s,"installDir":%s,"rootDir":%s,"serviceName":%s}\n' \
            "$(json_string "$action")" "$(json_string "$mode")" "$(json_string "$endpoint")" \
            "$(json_string "$admin_token")" "$(json_string "$data_token")" "$tls" "$(json_string "$cert")" \
            "$(json_string "$version")" "$(json_string "$install_native")" "$(json_string "$result_root")" "$(json_string "$service_name")"
    fi
}

if [[ $action == uninstall ]]; then
    stop_agent
    if [[ $backend == systemd ]]; then
        systemctl disable "$service_name.service" >&2
        rm -f -- "$unit"
        systemctl daemon-reload
    fi
    rm -f -- "$jar" "$backup" "$log_file" "$state"
    if "$purge"; then
        # 只删已知的 Agent 文件：非空目录可能还含主服务配置、数据库或用户文件。
        rm -f -- "$config" "$admin_file" "$data_file" "$admin_file.lock" "$data_file.lock"
        rmdir -- "$config_dir" "$state_dir" 2>/dev/null || true
    fi
    note 'Agent 已卸载；业务目录未删除。'
    admin_token= data_token=
    emit_result
    exit 0
fi

java_error() {
    note '错误：需要 Java 17 或更新版本。可通过 --java-bin 指定 Java。'
    note 'Debian/Ubuntu: sudo apt install openjdk-17-jre-headless'
    note 'RHEL/Rocky/CentOS: sudo dnf install java-17-openjdk-headless（旧版可用 yum）'
    note 'Alpine: sudo apk add openjdk17-jre-headless'
    exit 1
}
if [[ -z $java_bin ]]; then
    if [[ -n ${JAVA_HOME:-} && -x $(shell_path "$JAVA_HOME")/bin/java ]]; then
        java_bin=$(shell_path "$JAVA_HOME")/bin/java
    else java_bin=java; fi
fi
java_bin=$(command -v -- "$(shell_path "$java_bin")") || java_error
[[ -x $java_bin ]] || java_error
[[ $java_bin == /* ]] || java_bin=$PWD/$java_bin
plain_path "$java_bin"
java_version=$("$java_bin" -version 2>&1) || java_error
[[ $java_version =~ version[[:space:]]+\"(1\.)?([0-9]{1,5}) ]] && (( 10#${BASH_REMATCH[2]} >= 17 )) || java_error

if [[ $action == install ]]; then
    if "$tls"; then
        [[ -n $keystore ]] || die '启用 --tls 必须提供 --keystore'
        keystore=$(shell_path "$keystore")
        [[ $keystore == /* ]] || keystore=$PWD/$keystore
        [[ -f $keystore && -r $keystore ]] || die '无法读取 TLS 密钥库'
        keystore=$(native_path "$keystore")
    fi
    if [[ -n $control_file ]] && absolute_path "$control_file"; then control_file=$(native_path "$(shell_path "$control_file")"); fi
    for token in "$admin_token" "$data_token"; do
        if [[ -n $token ]] && ! (LC_ALL=C; (( ${#token} >= 32 && ${#token} <= 4096 )) && [[ $token =~ ^[!-~]+$ ]]); then
            die 'Agent Token 必须是 32 至 4096 个不含空白的可见 ASCII 字符'
        fi
    done
    if [[ -n $admin_token && $admin_token == "$data_token" ]]; then die 'Admin Token 与 Data Token 不得相同'; fi
    [[ -z $admin_token || ! -e $admin_file ]] || die '已有 Admin Token 文件；请移走它或省略 --token'
    [[ -z $data_token || ! -e $data_file ]] || die '已有 Data Token 文件；请移走它或省略 --data-token'
fi
if "$tls" && ! command -v curl >/dev/null && ! command -v wget >/dev/null; then die 'HTTPS 就绪探测需要 curl 或 wget'; fi

if [[ -n $jar_source ]]; then
    jar_source=$(shell_path "$jar_source")
elif [[ -n $url ]]; then
    [[ $url == http://?* || $url == https://?* ]] || die '--url 仅支持 HTTP(S)'
    download_file=$(mktemp "${TMPDIR:-/tmp}/fm-agent-download.XXXXXXXX")
    if command -v curl >/dev/null; then
        curl -q --fail --silent --show-error --location --proto '=http,https' --proto-redir '=http,https' \
            --connect-timeout 10 --max-time 300 --output "$download_file" -- "$url" || die '下载 JAR 失败'
    elif command -v wget >/dev/null; then
        wget -q -T 30 -O "$download_file" -- "$url" || die '下载 JAR 失败'
    else die '通过 --url 安装需要 curl 或 wget'; fi
    jar_source=$download_file
else
    [[ -n ${BASH_SOURCE[0]:-} && -f ${BASH_SOURCE[0]} ]] || die '请通过 --jar 或 --url 指定 JAR'
    script_dir=$(cd -P -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
    shopt -s nullglob
    jars=("$script_dir"/file-manager-agent-*.jar)
    shopt -u nullglob
    (( ${#jars[@]} == 1 )) || die '脚本同目录未找到唯一的 file-manager-agent-*.jar，请指定 --jar 或 --url'
    jar_source=${jars[0]}
fi
[[ -f $jar_source && -s $jar_source && -r $jar_source ]] || die 'JAR 不存在、为空或不可读'
if [[ -n $checksum ]]; then
    if [[ -z ${download_file:-} ]]; then
        verified_file=$(mktemp "${TMPDIR:-/tmp}/fm-agent-verify.XXXXXXXX")
        cp -- "$jar_source" "$verified_file"
        jar_source=$verified_file
    fi
    if command -v sha256sum >/dev/null; then actual=$(sha256sum < "$jar_source")
    elif command -v shasum >/dev/null; then actual=$(shasum -a 256 < "$jar_source")
    else die 'SHA-256 校验需要 sha256sum 或 shasum'; fi
    [[ ${actual%% *} == "${checksum,,}" ]] || die 'SHA-256 校验失败，未修改安装'
fi

own() { if [[ $run_user != "$(id -un)" ]]; then chown -- "$run_user" "$@"; fi; }
windows_private() {
    # Git Bash 的 chmod 不会移除 Windows ACL 的继承权限；JVM 严格要求凭据文件仅当前用户可见。
    FM_AGENT_PRIVATE_PATH=$(native_path "$1") powershell.exe -NoProfile -NonInteractive -Command '
        $ErrorActionPreference = "Stop"
        $path = $env:FM_AGENT_PRIVATE_PATH
        $acl = Get-Acl -LiteralPath $path
        $acl.SetAccessRuleProtection($true, $false)
        $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
        foreach ($rule in $acl.Access) { $acl.RemoveAccessRuleSpecific($rule) }
        $inherit = if (Test-Path -LiteralPath $path -PathType Container) { "ContainerInherit,ObjectInherit" } else { "None" }
        $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid, "FullControl", $inherit, "None", "Allow"))
        Set-Acl -LiteralPath $path -AclObject $acl
    ' || die '无法设置独占 Windows ACL'
}
prepare_dir() {
    if [[ ! -d $1 ]]; then
        mkdir -- "$1"
        own "$1"
        if "$windows"; then windows_private "$1"; fi
    elif [[ $mode == control ]]; then
        # 不更改同机主服务已有共享目录的权限，只保护本脚本写入的文件。
        return 0
    fi
    chmod 700 -- "$1"
}
write_private_file() {
    local target=$1 value=$2
    # Windows 必须先去掉继承权限，再写入凭据。
    : > "$target"
    if "$windows"; then windows_private "$target"; fi
    printf '%s' "$value" > "$target"
    own "$target"
}
write_config() {
    local yaml_bind yaml_root yaml_control yaml_store yaml_password yaml_type yaml_alias
    yaml_bind=$(yaml_string "$bind")
    yaml_root=
    if [[ $mode == data ]]; then yaml_root=$(yaml_string "$(native_path "$root_dir")"); fi
    yaml_control=$(yaml_string "${control_file:-data/local-control.token}")
    yaml_store=$(yaml_string "$keystore")
    yaml_password=$(yaml_string "$store_password")
    yaml_type=$(yaml_string "$store_type")
    yaml_alias=$(yaml_string "$key_alias")
    : > "$config"
    if "$windows"; then windows_private "$config"; fi
    {
        printf 'agent:\n  bind: %s\n  port: %s\n  token-file: "data/agent.token"\n' "$yaml_bind" "$port"
        printf '  control-token-file: %s\n  ssl:\n    enabled: %s\n' "$yaml_control" "$tls"
        if "$tls"; then
            printf '    key-store: %s\n    key-store-password: %s\n    key-store-type: %s\n' "$yaml_store" "$yaml_password" "$yaml_type"
            if [[ -n $key_alias ]]; then printf '    key-alias: %s\n' "$yaml_alias"; fi
        fi
        if [[ $mode == data ]]; then
            printf '  data:\n    enabled: true\n    root-dir: %s\n    read-only: %s\n    token-file: "data/agent-data.token"\n' "$yaml_root" "$read_only"
        else printf '  data:\n    enabled: false\n'; fi
    } > "$config"
    own "$config"
}
unit_exec_arg() {
    local value=${1//%/%%}
    value=${value//\$/\$\$}
    json_string "$value"
}
write_unit() {
    cat > "$unit" <<UNIT
$unit_marker
[Unit]
Description=File Manager Agent
After=network.target

[Service]
Type=simple
User=$run_user
WorkingDirectory=${install_dir//%/%%}
ExecStart=$(unit_exec_arg "$java_bin") -Dfile.encoding=UTF-8 -jar $(unit_exec_arg "$jar")
UMask=0077
Restart=on-failure
RestartSec=2s

[Install]
WantedBy=multi-user.target
UNIT
    chmod 644 -- "$unit"
    systemctl daemon-reload
}
write_state() {
    local target
    target=$(mktemp "$install_dir/.fm-agent-state.XXXXXXXX") || return 1
    if printf '%s\0' fm-agent-v1 "$install_dir" "$mode" "$backend" "$service_name" "$run_user" "$bind" "$port" "$endpoint_host" "$root_dir" "$tls" "$java_bin" "$version" "$cert" > "$target" && mv -f -- "$target" "$state"; then
        return 0
    fi
    rm -f -- "$target"
    return 1
}

start_agent() {
    if [[ $backend == systemd ]]; then systemctl start "$service_name.service"; return; fi
    (
        cd -- "$install_dir" || exit 1
        # 不让安装者当前 shell 的 Agent 环境变量覆盖托管配置。
        while IFS= read -r name; do
            case $name in AGENT_*|FILE_MANAGER_AGENT_*|SERVER_SSL_*|STORAGE_CONTROL_*|ENV_FILE) unset "$name" ;; esac
        done < <(compgen -e)
        exec nohup "$java_bin" -Dfile.encoding=UTF-8 "-Dfm.agent.install.dir=$install_native" -jar "$(native_path "$jar")" </dev/null
    ) > "$log_file" 2>&1 &
    printf '%s\n' "$!" > "$pid_file"
}
fetch_local() {
    local url_to_fetch=$1
    local -a tls_args=()
    if command -v curl >/dev/null; then
        if "$tls"; then tls_args+=(--insecure); fi
        curl -q --noproxy '*' --globoff --fail --silent --max-time 1 "${tls_args[@]}" -- "$url_to_fetch"
    elif command -v wget >/dev/null; then
        if "$tls"; then tls_args+=(--no-check-certificate); fi
        http_proxy= https_proxy= all_proxy= HTTP_PROXY= HTTPS_PROXY= ALL_PROXY= wget -q -T 1 -t 1 -O - "${tls_args[@]}" -- "$url_to_fetch"
    else
        # 离线 HTTP 安装不强制依赖下载器。
        timeout 1 bash -c 'exec 3<>"/dev/tcp/$1/$2"; printf "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3; IFS= read -r status <&3; [[ $status == HTTP/*\ 200\ * ]] && cat <&3' bash "$probe_host" "$port"
    fi
}
agent_logs() {
    if [[ $backend == systemd ]]; then journalctl -u "$service_name.service" -n 30 --no-pager -o cat
    else tail -n 30 -- "$log_file"; fi
}
startup_logs() {
    if [[ $backend == pid ]]; then agent_logs; return; fi
    local main_pid
    main_pid=$(systemctl show -p MainPID "$service_name.service") || return 1
    main_pid=${main_pid#MainPID=}
    [[ $main_pid =~ ^[1-9][0-9]*$ ]] || return 1
    journalctl -u "$service_name.service" "_PID=$main_pid" -n 30 --no-pager -o cat
}
wait_ready() {
    local start=$SECONDS response= pid= fingerprint logs
    local service_re='"service"[[:space:]]*:[[:space:]]*"file-manager-agent"'
    local version_re='"version"[[:space:]]*:[[:space:]]*"([A-Za-z0-9._+-]+)"'
    if [[ $backend == pid ]]; then pid=$(<"$pid_file"); fi
    while (( SECONDS - start < 19 )); do
        if [[ $backend == pid ]] && ! kill -0 "$pid" 2>/dev/null; then break; fi
        logs=$(startup_logs 2>/dev/null) || logs=
        if [[ $logs == *"[StorageAgent] ${scheme^^} 监听 $bind，端口 $port"* ]] && (( SECONDS - start < 19 )) &&
            response=$(fetch_local "$probe_url" 2>/dev/null) && [[ $response =~ $service_re && $response =~ $version_re ]]; then
            version=${BASH_REMATCH[1]}
            if [[ $backend == systemd ]]; then systemctl is-active --quiet "$service_name.service" || return 1
            elif ! managed_pid "$pid"; then sleep 0.2; continue; fi
            if "$tls"; then
                fingerprint=$(awk -F '指纹：' '/TLS 证书 SHA-256 指纹：/ {sub(/\r$/, "", $2); out=$2} END {print out}' <<< "$logs")
                fingerprint=${fingerprint//:/}
                if [[ ! $fingerprint =~ ^[0-9A-Fa-f]{64}$ ]]; then sleep 0.2; continue; fi
                cert=$fingerprint
            fi
            return 0
        fi
        sleep 0.2
    done
    return 1
}

if [[ ! -d $install_dir ]]; then
    (umask 022; mkdir -p -- "$(dirname -- "$install_dir")")
    if [[ $backend == systemd ]]; then mkdir -m 755 -- "$install_dir"; else mkdir -- "$install_dir"; fi
fi
staged=$(mktemp "$install_dir/.fm-agent-jar.XXXXXXXX")
cp -- "$jar_source" "$staged"
chmod 644 -- "$staged"
if [[ $action == install ]]; then
    prepare_dir "$config_dir"
    prepare_dir "$state_dir"
    if [[ $mode == data && ! -d $root_dir ]]; then
        (umask 022; mkdir -p -- "$(dirname -- "$root_dir")")
        mkdir -- "$root_dir"
        own "$root_dir"
    fi
    write_config
    if [[ -n $admin_token ]]; then write_private_file "$admin_file" "$admin_token"; fi
    if [[ -n $data_token ]]; then write_private_file "$data_file" "$data_token"; fi
else
    [[ -f $config && -f $jar ]] || die '原安装缺少 config/agent.yml 或 JAR，无法升级'
    cp -p -- "$jar" "$backup"
    stop_agent
fi
chmod 600 -- "$config"
for path in "$admin_file" "$data_file"; do if [[ -e $path ]]; then chmod 600 -- "$path"; fi; done
mv -f -- "$staged" "$jar"
staged=
if [[ $action == install ]]; then write_state; fi
configure_service() {
    if [[ $backend == systemd && ( $action == install || $java_bin != "$old_java_bin" ) ]]; then
        write_unit
    fi
}
if ! configure_service || ! start_agent || ! wait_ready; then
    note 'Agent 启动失败或在 20 秒内未就绪，日志尾部如下：'
    agent_logs >&2 || true
    stop_agent || true
    if [[ $action == upgrade ]]; then
        staged=$(mktemp "$install_dir/.fm-agent-jar.XXXXXXXX")
        cp -p -- "$backup" "$staged"
        mv -f -- "$staged" "$jar"
        staged=
        if [[ $backend == systemd && $java_bin != "$old_java_bin" ]]; then
            java_bin=$old_java_bin
            write_unit
        fi
        java_bin=$old_java_bin
        if start_agent && wait_ready; then die 'Agent 升级失败；已恢复旧 JAR 并启动旧版本'; fi
        stop_agent || true
        die 'Agent 升级失败；已恢复旧 JAR，但旧版本未能启动'
    fi
    die 'Agent 未就绪；请检查日志，可卸载或用 --upgrade 重试'
fi
if [[ $backend == systemd && $action == install ]]; then systemctl enable "$service_name.service" >&2; fi
write_state
admin_token=$(<"$admin_file")
admin_token=${admin_token%$'\r'}
data_token=
if [[ $mode == data ]]; then data_token=$(<"$data_file"); data_token=${data_token%$'\r'}; fi
if [[ $tls == false && $mode == data ]]; then note '安全提示：HTTP 不加密令牌和业务数据，只应在隔离可信内网使用。'; fi
note "Agent 已就绪：$endpoint（$version）"
note "Admin Token 文件：$admin_file"
if [[ $mode == data ]]; then note "Data Token 文件：$data_file"; fi
emit_result
