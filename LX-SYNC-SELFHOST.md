# LX 同步自建 Web 方案（协议 / 部署 / 安全）

> 状态：**方案 + 客户端预留接口，未接通真实连接。** 客户端当前唯一实现是
> `UnavailableLxSyncClient`（如实报「尚未接通」），不存在假连接、假开关。
> 现在能用的仍是 LX 导出文件导入（`.json`/`.lxmc`/allData，见 `LxPlaylistImport`）。
> 本方案不碰解析/拉流层：同步的只是歌单/收藏的歌曲引用，播放走既有链路。

## 一句话结论

自建一台 **原版 `lyswhut/lx-music-sync-server`**（只有同步、没有 Web 播放器，
攻击面最小），Docker 跑在自己的服务器/NAS 上，前面用反代套 HTTPS；
客户端按 LX 原生协议接：HTTP 握手（`/hello`、`/id`、`/ah`）→ WebSocket
加密 RPC 同步歌单。连接码是服务端给用户设的密码（不是软件授权卡密，
本 App 没有卡密系统），首次配对后换成设备专属密钥，连接码不再保存。

## 两条服务端路线（选原版）

| | 原版 lyswhut/lx-music-sync-server（推荐） | 增强版 XCQ0607/lxserver 等 |
|---|---|---|
| 功能 | 只做歌单/不喜欢规则同步 + 快照 | 同步 + Web 播放器 + 管理后台 + Subsonic + 缓存下载 |
| 寻址 | 根路径，用户靠连接码区分（各用户连接码必须唯一） | 用户路径 `/<用户名>`（默认）或根路径，连接码可重名 |
| 攻击面 | 小：三个握手端点 + WebSocket | 大：后台、播放器、文件管理、自定义音源执行 |
| 部署 | 上游 Dockerfile 自行构建镜像，端口 9527 | 现成镜像（如 `xcq0607/lxserver`），端口 9527 |
| 风险点 | 无现成官方镜像，要自己 build 并跟上游更新 | 默认管理员/播放器密码是弱口令示例（如 `123456`），必须改；功能越多越要盯更新 |

夜雨要的是「自己的同步服务器」，不是再养一个 Web 播放器，所以推荐原版。
增强版只在明确想要网页听歌/Subsonic 时才考虑，且管理员密码、播放器密码、
同步连接码三者必须分开设、全部改掉默认值。客户端接口两种寻址都认
（`LxSyncServerConfig` 保留路径前缀），将来换服务端不用改客户端契约。

## 协议（上游实现口径，接通前须实测复核）

### 握手与认证（HTTP）

1. `GET {base}/hello` —— 探活，确认对面是 LX 同步服务器；
2. `GET {base}/id` —— 取服务器唯一 id（客户端据此判断「还是不是原来那台」，
   换服务器/重装后旧设备凭据作废、重新配对）；
3. `POST {base}/ah` —— 认证协商，两阶段：
   - **首次配对**：客户端用连接码派生的密钥加密认证消息，服务端逐个用户
     比对连接码，命中后生成本机专属 `clientId` + 加密密钥（KeyInfo）下发；
   - **之后**：凭设备密钥认证（可顺带更新设备名），连接码不再出现。
   认证失败按 IP 限流/封禁（防爆破连接码），所以连接码要长、且别在
   公网明文里裸奔（见安全一节）。

### 同步通道（WebSocket）

- HTTP 升级到 WebSocket（与 base 同路径；用户路径形态的升级路径接通时实测）；
- 消息用设备密钥 **AES-128-ECB** 加密，载荷大时 gzip；RPC 风格
  （上游用 `message2call`），三条队列：通用、list、dislike；
- 心跳保活；同一 `clientId` 重复连接时旧连接被顶替关闭；
- 同一用户多设备：任一设备改动，服务端广播给其他在线设备。

### list 模块（歌单同步）

- 数据形态 `ListData = {defaultList, loveList, tempList, userList:[{id,name,list:[歌]}]}`，
  歌曲是 LX musicInfo（`source` 代码 wy/tx/kg/kw/mg/local + `meta` 里的平台 id）；
- 冲突处理：服务端按设备保存上次同步快照的 MD5，同步时三方合并
  （本机 / 服务器 / 共同快照）；快照对不上或首次同步时，由用户选模式：
  合并（本机优先 / 服务器优先）、覆盖（保留对方独有歌单）、完全覆盖、取消
  ——对应客户端 `LxSyncMode` 的七个值；
- 服务端保留历史快照（`MAX_SNAPSHOT_NUM`，默认量级 10 份），覆盖错了能回滚；
- dislike 模块同步「不喜欢」规则，本 App 暂无对应数据，预留不启用。

### 与本 App 的数据映射

| LX | 本 App | 备注 |
|---|---|---|
| `loveList` | 收藏 | 直接对应 |
| `userList[]` | 自建歌单 | 歌单 id 出站原样带过去；入站目前按名字对齐（见缺口） |
| `defaultList` / `tempList` | 无 | 出站写空数组；「完全以本机为准」会清掉对面试听/临时列表，UI 必须明说 |
| mg / local 来源歌曲 | 无对应平台 | 入站跳过计数，不冒充 |
| 哔哩/汽水/JOOX/番茄歌曲 | LX 不认 | 出站跳过计数（`LxSyncListCodec`），不冒充别的平台 |
| 最近播放 | 不同步 | LX 列表同步本就不带 |

编解码已落地为纯逻辑：`core/network/.../backup/LxSyncListCodec.kt`
（出站编码 + 入站复用 `LxPlaylistImport` 解析 + 按模式合并），
与文件导入共用一套歌曲映射，不写第二套。

## 部署（原版，Docker）

示例文件：`tools/lx-sync/compose.yaml`（含只读根文件系统、去能力、
数据卷、仅绑本机端口等硬化项）。步骤：

```bash
# 1. 在服务器上构建镜像（上游无官方现成镜像）
git clone https://github.com/lyswhut/lx-music-sync-server.git
cd lx-music-sync-server && docker build -t lx-music-sync-server:local .

# 2. 拷 compose.yaml 到部署目录，改掉连接码（20+ 位随机，每用户唯一）
#    连接码放服务器本地 .env/文件（权限 600），不进仓库、不进聊天
docker compose up -d
docker compose logs -f   # 确认监听 9527、无报错
```

关键环境变量（上游口径）：`PORT=9527`、`BIND_IP`、`DATA_PATH`、`LOG_PATH`、
`MAX_SNAPSHOT_NUM`、`LX_USER_<用户名>=<连接码>`（也可 JSON 形态带
`maxSnapshotNum`、`list.addMusicLocationType`）、`CONFIG_PATH`（自定义
`config.js` 时）、`PROXY_HEADER`（反代后取真实 IP 做限流时设，如
`x-real-ip`；只在反代确实覆写该头时才开，否则可被伪造绕过限流）。

### 对外暴露方式（三选一，按场景）

1. **公网 + HTTPS 反代（推荐）**：容器只绑 `127.0.0.1:9527`，Caddy/Nginx
   终止 TLS 后转发，WebSocket 升级头一并透传。客户端填
   `https://sync.你的域名`。Caddy 示例：

   ```caddyfile
   sync.example.com {
       reverse_proxy 127.0.0.1:9527
   }
   ```

2. **纯局域网/NAS**：`9527:9527` 直接暴露内网，客户端填
   `http://192.168.x.x:9527`。客户端明文守卫对局域网 http 自动放行
   （与自建网关同一口径）。不要做端口映射把明文 9527 暴露到公网。
3. **虚拟组网**（Tailscale 等）：绑组网 IP，客户端填组网地址；
   100.64/10 段在明文守卫的放行范围内。

### 运维

- **备份**：同步数据、快照、日志都在数据卷（`./data`），定期打包备份；
  恢复就是把目录放回去重启。客户端文件导入也是一条独立兜底。
- **更新**：拉上游新代码重新 build 镜像、`docker compose up -d`；
  更新前先备份数据卷。原版更新频率低，但别用几年前的镜像裸奔公网。
- **改连接码**：改环境变量重启即可；已配对设备凭设备密钥继续连，
  要踢掉某台设备需在服务端删其 KeyInfo/数据（或整用户换连接码 +
  清设备记录），接通客户端时把「解除配对」做成本机清凭据即可。

## 安全口径（写死，不商量）

- **连接码 = 密码**：长随机、每用户唯一、只在服务器本地与首次配对时出现；
  绝不进 URL、日志、截图、聊天、仓库。客户端配对成功后只存设备密钥，
  且必须 Keystore 加密存储（与平台账号同一口径），不进 App 备份。
- **传输**：公网必须 HTTPS/WSS。协议自身的 AES-128-ECB 是兼容上游的
  混淆级加密（ECB 无完整性、密钥协商靠连接码派生），不能替代 TLS；
  明文 http 只许本机/局域网/组网，客户端守卫默认拦公网明文。
- **服务端**：容器非特权、只读根、数据卷最小权限；反代限流与
  上游 IP 封禁叠加；增强版若用，默认弱口令全部改掉、后台路径不要
  直接暴露公网（或加反代层认证/IP 白名单）。
- **数据**：同步内容是歌单与收藏（听歌偏好），按个人数据对待：
  数据卷备份加密存放，服务器别与不可信服务混部同一容器网络。
- **客户端**：同步只读写资料库快照（`replaceSnapshot` 整体替换），
  不碰解析/拉流/播放；覆盖类模式执行前 UI 必须把方向与删除范围说清，
  「完全覆盖」额外确认；同步失败如实报状态，不静默吞、不假装成功。

## 客户端预留接口（已落地，未接通）

- `core/domain/.../repository/LxSync.kt`：`LxSyncServerConfig`（地址解析/
  规范化/端点派生/明文守卫）、`LxSyncMode`、`LxSyncFeature`、
  `LxSyncState` 状态机、`LxSyncDeviceCredential` + `LxSyncCredentialStore`、
  `LxSyncClient` 契约（probe/connect/chooseMode/disconnect/unpair）、
  `UnavailableLxSyncClient`（当前唯一实现，如实报未接通）。
- `core/network/.../backup/LxSyncListCodec.kt`：ListData 编解码与
  按模式合并（纯逻辑，复用文件导入映射）。
- 单元测试：`LxSyncConfigTest`、`LxSyncListCodecTest`（本次未跑 gradle，
  按任务约束留待统一构建验证）。

## 接通真实连接前的实测清单（不许跳）

1. 对着上游源码逐项核：`/ah` 认证消息的明文格式、连接码派生密钥方式、
   RSA 公钥交换字段、AES 填充与 gzip 阈值、message2call 帧格式、
   `SYNC_CODE` 常量值、list RPC 的方法名与参数形态；
2. `LxSyncMode` 七个 wire 值与上游 `TRANS_MODE` 的方向映射逐个实测
   （拿两台测试设备/两个测试账号真同步一遍，确认「本机优先」没反）；
3. 用户路径形态（增强版）的握手与 WebSocket 升级路径；
4. `LxImportedPlaylist` 补 LX 歌单 id 字段（加法），入站按 id 对齐，
   避免对面改名变新歌单、删除同步不过来；
5. 增量广播的动作形态（加歌/删歌/建单/删单/改名）与本机资料库变更
   的对应关系；断线重连、重复设备顶替、心跳超时行为；
6. 用夜雨自己的服务器（或本地 docker）真连一遍：首次配对、合并、
   覆盖、快照回滚、改连接码后旧设备行为，全部留实测记录再报接通。

## 来源

- 上游原版：`lyswhut/lx-music-sync-server`（Dockerfile、环境变量、
  `src/server/server.ts`、`src/server/auth.ts`、`src/modules/list/`）；
- 增强版文档：XCQ0607/lxserver 部署与同步指南、API 参考
  （用户路径寻址、`/hello`/`/id`/`/ah` 端点、三类密码区分）；
- 本仓库现状：`LxPlaylistImport`（文件导入映射）、`CleartextPolicy`
  （明文口径）、`LibraryRepository.replaceSnapshot`（整体替换写入口）。
