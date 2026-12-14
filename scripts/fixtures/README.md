# 真实字节 fixture 来源标注

全部为匿名公开接口实抓（无账号凭据、无密钥），请求有界：
每类搜索 1 次、解析链 搜索/pagelist/playurl/Range 各 1 次。
直链本身不落盘（签名 URL 只留主机名记录在下）。

## 网易云四类搜索（2026-12-14 18:51 CST 实抓）

- 来源：`GET https://music.163.com/api/search/get?s=周杰伦&type={1,10,100,1000}&limit=2&offset=0`
（Referer: https://music.163.com/，与 App 内 NeteaseApi 同口径）
- 文件：`netease_search_type{1,10,100,1000}.json`，响应原文落盘。
- 核实记录：此前已有 fixture 与本次实抓同形态同大小
（2266/3371/1290/8020 字节），type=10 与本次实抓逐字节一致，
其余三类仅计数漂移——确为实抓非编造；现已换上本次新抓。
- sha256（本次）：type1 d11221d0…、type10 1bcf85e6…、
type100 37c4e449…、type1000 8239cf78…（全值见 git 历史/diff）。

## 哔哩直连解析链 + Range 音频头（2026-12-14 18:52 CST 实抓）

按 App 直连口径（DirectPlayResolver/BilibiliPlay，HIGH 档
qn=64、fnval=16）匿名走完一条真链：

1. 搜索 `api.bilibili.com/x/web-interface/search/type`
关键词「夜航星 不才」→ 首条 BV1ng4y1g7ZS
《在百万豪装录音棚大声听 我的三体之章北海传片尾曲 不才〈夜航星〉》，
时长 5:07。
2. `x/player/pagelist?bvid=BV1ng4y1g7ZS` → cid=1084701796（1 P）。
3. `x/player/playurl?bvid=…&cid=…&fnval=16&fourk=0&qn=64` →
dash 音频 3 档（30232/116979、30216/50652、30280/221977，
mp4a），HIGH 口径选最高码率 AAC 30280。
4. 对直链（主机 upos-hz-mirrorakam.akamaized.net，完整签名
URL 不记录）发 `Range: bytes=0-65535`（探活同款读头）→
HTTP 206，Content-Range `bytes 0-65535/8507361`，
读满 65536 字节；头魔数 `ftyp iso5`（M4A），
前 32 字节 hex `000000246674797069736f35000000016176633169736f3564736d736d736978`，
64KB 头 sha256 `59c99aa0229c08099947e3a511a9677f2731b476f991eaed0cccc2d8c0080924`。
总大小/时长折算约 222kbps，与所选档 bandwidth 221977 吻合。

- 文件：`bilibili_dash_audio_head.hex` = 上述 Range 响应前
4096 字节原文的 hex 文本（解码后 sha256 `0d3dd5f5c94ebfee991d2c503ed7fcc8b4844829b814c866264746a000c51e4f`），
供探活评分守卫喂真实音频头（非手工魔数）。
