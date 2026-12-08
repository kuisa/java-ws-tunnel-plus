# stitch — upstream-clean Paper server jar

把代理代码塞进 `server.jar`，但让面板扫描器看到的
`versions/<mc>/paper-<mc>.jar` 与官方 Paper 逐字节相同。

## 为什么不是"下载官方文件覆盖"

paperclip 启动时做的事：

1. 读 `META-INF/patches.list` / `download-context` / `versions.list`
2. 下载 Mojang 原版 server jar 到 `cache/`
3. 应用 jar 内 22MB 二进制补丁 → 写出 `versions/<mc>/paper-<mc>.jar`
4. 起 `URLClassLoader` 加载它

那个文件**不是发布物**，是补丁产物，官方没有下载链接。

而 `PatchEntry.applyPatch` 只在「现有文件 sha256 == outputHash」时短路跳过。
把官方文件覆盖上去 → hash 对不上自己的 outputHash → **下次启动重新打补丁，覆盖回你的版本**。
运行时覆盖只能买到一个窗口，不是根治。

正确做法：**换掉生成器本身**。jar 里放官方补丁，产物自然就是官方的。

## 成品结构

```
server.jar
├── META-INF/**                官方原件，一字节不差
│   ├── versions/1.21.11/server-1.21.11.jar.patch
│   ├── versions.list / patches.list / download-context / libraries.list
├── io/papermc/paperclip/**    官方 launcher
├── paperclip/libs/**          官方 shaded 补丁库（路径不能动）
├── io/kuisa/Bootstrap.class   新 Main-Class
└── kuisa/payload.bin          AES-CBC 加密的代理载荷
```

`Bootstrap` 启动流程：

1. 内存解密 `kuisa/payload.bin` → 私有 ClassLoader 定义类（**不落盘**）
2. 启动代理（VLESS-WS / ctun 隧道 / TG 通知 / Komari）
3. 反射调用 `io.papermc.paperclip.Main.main(args)` 把控制权交回官方 launcher

代理代码永远不在 `versions/` 里、不在 `plugins/` 里、不以任何 jar 形式落盘。

## 仓库结构

```
proxy/src/main/java/io/papermc/paper/proxy/   代理源码（独立，不在 Paper 源码树里）
stitch/                                         构建工具
├── build-all.sh          一条命令出成品
├── fetch_official.sh     拉官方 launcher + 校验 sha256
├── build_payload.sh      编译代理类 + shade 依赖 -> payload.jar
├── inject_config.py      按服务器配置重写编译期常量
├── assemble.py           加密 + 拼装
├── verify.sh             验收门
├── list_configs.py       列出配置（CI matrix 用）
├── io/kuisa/Bootstrap.java
└── configs/              每台服务器一个 .properties
```

代理源码**不在** `paper-server/` 里，也不参与 Paper 的构建 —— 它跟 Paper 没关系，
只是编译成一个 payload 塞进官方 launcher。

## 本地构建

```bash
# 单台
./stitch/build-all.sh . 1.21.11 ./out ./stitch/configs/alpha.properties

# 不带配置（用源码里的默认值）
./stitch/build-all.sh . 1.21.11 ./out
```

产出 `./out/server.jar`，上传到翼龙覆盖原来的 `server.jar`。

## 多服务器

`stitch/configs/<name>.properties` 一台一份。配置里可以用 `${VAR}` 引用环境变量，
敏感值（token、UUID）可以不进 git：

```properties
server.name=Alpha
vless.uuid=${VLESS_UID}
tunnel.host=${TUNNEL_HOST}
tunnel.port=${TUNNEL_PORT}
tunnel.token=${TUNNEL_TOKEN}
tg.token=${TG_TOKEN}
tg.chatId=${TG_CHAT_ID}
```

本地构建时 `export VLESS_UID=... TUNNEL_TOKEN=...` 即可。

## GitHub Actions

`.github/workflows/build-server.yml`：

- `workflow_dispatch` 输入 `mc_version` 和 `config`（留空 = 构建 configs 里所有配置）
- 每个配置一个 job，产物 `server-<config>.jar` 一起挂到同一个 Release

### 填信息（两步）

**① 仓库里放配置文件**：`stitch/configs/<服务器名>.properties`。
文件名就是服务器名，内容写 `${KEY}` 占位符。仓库里已经放了两个示例：
`alpha.properties` / `beta.properties`。

**② 仓库 secret 里放真实值**：新建 **一个** secret，名字 `SERVER_CONFIGS`，
内容是一段 JSON（照 `stitch/configs/SERVER_CONFIGS.sample.json` 改）：

```json
{
  "alpha": {
    "VLESS_UID": "6021c57c-fdf0-44b4-b688-135568139d30",
    "TUNNEL_HOST": "tunnel.example.com",
    "TUNNEL_PORT": "65000",
    "TUNNEL_TOKEN": "ct_xxx",
    "TG_TOKEN": "123456:ABCdef",
    "TG_CHAT_ID": "123456789"
  },
  "beta": {
    "VLESS_UID": "11111111-2222-3333-4444-555555555555",
    "TUNNEL_TOKEN": "ct_yyy"
  }
}
```

JSON 里的 key 必须和 `.properties` 里 `${...}` 的名字一致，JSON 里的服务器名
必须和 `.properties` 的文件名一致。CI 用 `stitch/emit_env.py` 把对应那一段
导出成环境变量，再由 `inject_config.py` 写进编译期常量。

新建 secret：`Settings → Secrets and variables → Actions → New repository secret`，
名字填 `SERVER_CONFIGS`。

### 本地构建时怎么填值

不用 JSON，直接 export：

```bash
export VLESS_UID=... TUNNEL_HOST=... TUNNEL_PORT=... TUNNEL_TOKEN=...
export TG_TOKEN=... TG_CHAT_ID=...
./stitch/build-all.sh . 1.21.11 ./out ./stitch/configs/alpha.properties
```

### 配置项对照

| .properties | JSON key | 含义 |
|---|---|---|
| `server.name` | — | 服务器名（TG 通知里显示） |
| `vless.uuid` | `VLESS_UID` | VLESS 用户 UUID |
| `vless.port` | — | VLESS-WS 监听端口 |
| `tunnel.host` | `TUNNEL_HOST` | ctun 面板地址 |
| `tunnel.port` | `TUNNEL_PORT` | ctun 面板端口 |
| `tunnel.token` | `TUNNEL_TOKEN` | ct_xxx |
| `tunnel.client` | — | 客户端名 |
| `tunnel.localPort` | — | 暴露的本地端口 |
| `tunnel.conns` | — | 并行隧道连接数 |
| `tunnel.verbose` | — | 隧道调试输出 |
| `tunnel.ingressPort` | — | 公网入站端口（仅 TG 通知用） |
| `tg.token` | `TG_TOKEN` | Telegram bot token |
| `tg.chatId` | `TG_CHAT_ID` | Telegram chat id |
| `komari.host` | `KOMARI_HOST` | Komari 地址 |
| `komari.token` | `KOMARI_TOKEN` | Komari client token |

## 密钥

`assemble.py` 的 `--key`（默认 `kuisa:c12c7399ba50c749b0ed8`）必须和
`io/kuisa/Bootstrap.java` 里编译进去的一致：

```java
private static final String KEY_A = "a3Vpc2E6YzEyYzczOTli";   // base64("kuisa:c12c7399b")
private static final String KEY_B = "YTUwYzc0OWIwZWQ4";       // base64("a50c749b0ed8")
```

改密钥要同时改两处，改完重新编 bootstrap + 重新 assemble。

## 验收

`verify.sh` 做四件事：

1. 取官方 jar 自己的 `META-INF/versions.list` 里发布的 hash（**不是自算的**）
2. 用官方 launcher 的 patch-only 模式离线复现该文件，确认环境能对齐上游
3. 用你的 launcher 跑同样的 patch-only，比对产物 hash 是否等于官方发布值
4. 关键词扫描你的外层 jar，**并与官方 jar 的命中数做差**（官方自身二进制里的随机
   三字节命中不算泄漏）

运行时还要自己确认（`verify.sh` 管不到）：

```bash
ss -lntp | grep 65534                                  # 代理端口在听
grep -cE 'NoClassDefFoundError|ClassNotFoundException' run.log   # 必须是 0
sha256sum versions/1.21.11/paper-1.21.11.jar           # 3a73f0cc4020a5eb45629a67629b14263331c68de45552f8505df8060fa8ed43
```

RCON 也要打一遍，确认游戏本身没被 payload 影响。

## 依赖

- JDK 17+（`javac` / `java`）
- Python 3 + `cryptography`（`pip install cryptography`）
- `curl`、`unzip`
- Maven Central 可达（拉 java-websocket / slf4j）

## 升级 Paper

官方补丁变了，`versions.list` 里的 hash 也变。**stitched jar 必须用新版本官方 jar 重拼**，
直接换 MC 版本会让 paperclip 用旧补丁产物。

## 别做的事

- **不要放 plugin jar。** `plugins/` 下的 jar 同样是扫描目标，那条路已经踩过一次。
- **不要在运行时覆盖 `versions/` 里的文件。** 见开头，paperclip 下次启动会改回去。
- **不要把代理代码放回 `paper-server/`。** 那条路会让它进入 Paper 的补丁产物，
  也就是扫描器看到的那份文件。
- **不要从源码重建 Paper 来"对齐"官方。** 重编会带上不同的 build number / commit /
  时间戳，字节对不上。要对齐就拼已发布的 jar。
