# javCurl_ai — JavDB 采集去重系统

一套「采集 → 去重 → 记录 → 入库」的自动化流水线：

- **采集端**（Python）：并发抓取 javdb 列表页，按评分/人数过滤，只输出并记录成功提取到 magnet 的影片；
- **去重服务**（Java，零第三方依赖）：把标题归一化成番号，批量判断是否已采集（精确索引 + ngram 全文兜底）；
- **前端**（纯静态）：登录后对影片库做增删改查；
- **部署脚本**：服务器端编译、nginx 反向代理、改数据库密码并重启服务。

> 本仓库**不包含任何密码、密钥、服务器 IP**。所有敏感信息通过环境变量 / 本地配置文件注入（见「配置」与「安全」）。

---

## 一、整体流程

```
① 采集端（本机运行）
   python3 javCrul_ai.py                      # 默认前 30 页 / 10 并发
        │ 并发抓列表页 → 评分/人数过滤 → 本地按番号去重
        ▼
② 批量去重（HTTP，一次请求一批）
   POST http://YOUR_SERVER:9099/api/crawler/check/batch      （nginx → 去重服务）
        │ 归一化番号 → 查 menu 表（= 已下载入库的影片）
        │ EXACT(索引 IN) → FULLTEXT(ngram 全文兜底) → LIKE(无番号标题兜底)
        ▼
③ 只对「未采集」的抓详情页，提取 magnet（提取不到的不输出、不入库）
        ▼
④ 输出 + 记录
   output/magnet_<结束时间>.txt                 （给你下载用）
   POST /api/crawler/need-view/batch-save       （标题+番号+magnet+来源页，仅作记录）
        ▼
⑤ 你下载种子 → 自己的入库脚本写入 menu 表
        ▼
⑥ 服务端自动给新记录补 code_norm（启动全量 + 每 5 分钟 + 每次判断前增量）
```

去重**只查 `menu`（已下载入库）**；`need_view` 只作采集记录，不参与去重。

---

## 二、目录结构

```
.
├── javCrul_ai.py              采集端（Python，aiohttp）
├── meet-before/               去重服务（Java，纯 JDK 实现，无 Spring）
│   ├── src/main/java/com/example/meetbefore/
│   │   ├── server/MeetBeforeServer.java       HTTP 入口（JDK 内置 HttpServer）
│   │   ├── service/TitleMatchService.java     批量去重判断
│   │   ├── service/CodeNormSyncService.java   code_norm 同步（启动 + 定时 + 判断前增量）
│   │   ├── service/NeedViewService.java       采集记录写入
│   │   ├── service/AppConfig.java             配置（全部来自环境变量）
│   │   ├── repository/MenuRepository.java     menu 查询（IN / ngram 全文 / LIKE / CRUD）
│   │   ├── repository/NeedViewRepository.java
│   │   ├── util/CodeNormalizer.java           番号归一化
│   │   ├── util/JwtVerifier.java              校验登录服务签发的 JWT（HS512）
│   │   ├── util/Json.java                     极简 JSON（无第三方库）
│   │   └── db/Db.java                         JDBC 连接
│   ├── lib/mysql-connector-java-5.1.49.jar    唯一外部依赖（MySQL Connector/J）
│   ├── build.sh / start.sh / stop.sh
│   └── config.env.example                     配置模板（复制为 config.env 后填写）
├── meet-before-front/          前端（index.html / app.js / style.css，无框架无 CDN）
├── sql/01_schema.sql           数据库改动脚本（幂等，可重复执行）
├── deploy/
│   ├── deploy.sh               后端：传源码 → 服务器 javac 编译打包 → 重启 → 健康检查
│   ├── deploy-front.sh         前端：上传静态文件 + 幂等写 nginx 反向代理 + reload
│   ├── change_db_password.sh   改 MySQL 密码并重启两个 Java 服务（失败自动回滚）
│   └── meet-before-ai.service  systemd 单元
└── README.md
```

---

## 三、组件与端口

| 组件 | 默认端口 | 说明 |
|---|---|---|
| 去重服务（本仓库） | 8083 | 采集去重接口 + 菜单增删改查（CRUD 需登录态 JWT） |
| 登录服务（外部依赖） | 8081 | 提供 `POST /api/authenticate`（JWT），前端登录用 |
| nginx 站点 | 9099 | 前端静态文件 + `/api` 反向代理 |

nginx 代理规则（`deploy-front.sh` 自动写入）：

- `^~ /api/crawler/` → `127.0.0.1:8083`（去重服务）
- `^~ /api/` → `127.0.0.1:8081`（登录服务）

---

## 四、数据库改动（MySQL 5.7）

```sql
ALTER TABLE menu
  ADD COLUMN code_norm VARCHAR(64) NULL COMMENT '归一化番号(小写紧凑)',
  ADD INDEX idx_menu_code_norm (code_norm),
  ADD FULLTEXT INDEX ft_menu_code_norm (code_norm) WITH PARSER ngram;

ALTER TABLE need_view
  ADD COLUMN code_norm VARCHAR(64) NULL,
  ADD COLUMN magnet VARCHAR(1024) NULL,
  ADD COLUMN source_url VARCHAR(512) NULL,
  ADD INDEX idx_need_view_code_norm (code_norm);
```

- `menu`：已下载入库的影片（**去重只查这张表**）
- `need_view`：采集记录（标题 + 番号 + magnet + 来源页），仅作记录/审计
- 原有字段与索引不变，不影响已有的入库脚本

---

## 五、番号归一化规则（`CodeNormalizer`）

1. 转小写，去掉常见扩展名（.mp4/.mkv/.avi/.wmv/.ts/.torrent 等）；
2. 含 `@` 时取最后一个 `@` 之后的部分（去掉 `hhd800.com@`、`xxx社区 - big2048.com@` 之类站点前缀）；
3. 按优先级提取番号（同一条里出现多个候选时取**最后一个**，避开站点前缀）：
   - FC2：`fc2-ppv-3182226` / `fc2ppv3182226` → `fc2ppv3182226`
   - 日期型（1pondo / caribbean / 10musume）：`081614-668` → `081614668`
   - 标准番号：可选数字前缀 + 2~10 位字母 + 可选分隔符(`-`/`_`/空格) + 2~6 位数字
4. 结果**紧缩 + 小写**：`SSIS-183` → `ssis183`，`ipx-631ch.mp4` → `ipx631`，
   `SSIS-183_CH-nyap2p.com.mp4` → `ssis183`，`300MAAN-571` → `300maan571`；
5. 提取不到番号（欧美片名等）→ 空，走原文 LIKE 兜底。

**默认不做**去前导 0、不丢数字前缀；需要时在配置里打开
`CRAWLER_MATCH_STRIP_LEADING_ZEROS=true`、`CRAWLER_MATCH_IGNORE_NUMERIC_PREFIX=true`。

匹配顺序：

| 方式 | 说明 |
|---|---|
| EXACT | `code_norm IN (...)`，一次查一批，走普通索引（主路径） |
| FULLTEXT | `MATCH(code_norm) AGAINST('"番号"' IN BOOLEAN MODE)`，要求候选**以查询番号结尾**（`300maan571` 命中 `maan571`；`abf0990` 不命中 `abf09`） |
| LIKE | 无番号标题：`LOWER(title) LIKE %标题%` |
| NONE | 未采集，需要抓取 |

---

## 六、接口文档

### 采集端接口（无需登录）

```
POST /api/crawler/check/batch
{"titles": ["SSIS-183", "ssis-183ch.mp4"]}
→ {"total":2,"existsCount":1,"notExistsCount":1,"elapsedMs":21,
   "results":[{"input":"SSIS-183","code":"ssis183","exists":true,"matchType":"EXACT","matchedTitle":"SSIS-183_CH-nyap2p.com.mp4"}]}

POST /api/crawler/need-view/batch-save
{"items":[{"title":"SABB-002","magnet":"magnet:?xt=...","sourceUrl":"https://javdb.com/v/qAZ9Q6"}]}
→ {"received":1,"inserted":1,"skipped":0}

GET  /api/exists?title=xxx        单条判断，纯文本 true/false（兼容老脚本）
GET  /api/crawler/health          健康检查 + 统计（menuTotal/menuCoded/menuPending/needViewTotal）
POST /api/crawler/admin/sync      手动触发 code_norm 全量同步
```

### 菜单 CRUD（需登录态 JWT）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/crawler/menu/page?page=1&pageSize=10&title=xxx` | 分页查询（`records/total/pages`） |
| POST | `/api/crawler/menu` | 新增（body: title/size/time/path/tag/fSize） |
| PUT | `/api/crawler/menu` | 修改（body 需含 id） |
| DELETE | `/api/crawler/menu?id=xxx` | 删除 |

请求头：`Authorization: Bearer <token>`。token 由登录服务签发
（`POST /api/authenticate` → `{"id_token": "..."}`），本服务用同一套 HS512 密钥校验，
因此 **`JWT_BASE64_SECRET` 必须与登录服务的 `jwt.base64-secret` 完全一致**。
新增/修改时服务端会立即计算 `code_norm`，不用等定时同步。

---

## 七、前端

纯静态（无框架、无 CDN），功能：

- 登录（token 存 localStorage，401 自动退回登录页）
- 影片列表：按标题搜索、分页（10/20/50/100 条/页）、显示归一化番号
- 新增 / 编辑（弹窗）/ 删除（二次确认）
- 顶栏显示当前用户、退出登录

本地调试可指定后端地址：`index.html?auth=http://HOST:8081&api=http://HOST:8083`；
部署到 nginx 后用相对路径即可（`/api/authenticate` 与 `/api/crawler/*` 由 nginx 代理）。

---

## 八、部署

### 1) 数据库
```bash
mysql -h <DB_HOST> -u <DB_USER> -p <DB_NAME> < sql/01_schema.sql
```

### 2) 后端
```bash
# 先在服务器上准备配置（含密码，不要提交到仓库）
cp meet-before/config.env.example /opt/meet-before-ai/config.env
vi /opt/meet-before-ai/config.env        # 填 DB_PASSWORD / JWT_BASE64_SECRET 等

bash deploy/deploy.sh root@YOUR_SERVER
```
`deploy.sh` 做的事：上传源码 → **在服务器上用 javac 编译打包**（服务器需 JDK 8+，无需联网）→
复制到 `/opt/meet-before-ai/` → `systemctl restart meet-before-ai` → 健康检查。

systemd 单元见 `deploy/meet-before-ai.service`（`EnvironmentFile=/opt/meet-before-ai/config.env`）。

### 3) 前端 + nginx
```bash
bash deploy/deploy-front.sh root@YOUR_SERVER
# 可覆盖：WEB_ROOT / NGINX_SITE_CONF / NGINX_BIN / NGINX_CONF / SITE_PORT / API_PORT / AUTH_PORT
```
脚本会：备份旧站点（检测到 React 站点才备份）→ 覆盖静态文件 → 幂等写入 nginx 反向代理 →
`nginx -t` + `reload` → 验证首页/接口。

### 4) 常用运维
```bash
systemctl status  meet-before-ai
systemctl restart meet-before-ai
tail -f /var/log/meet-before-ai.log
curl http://127.0.0.1:8083/api/crawler/health
```

---

## 九、采集端使用

```bash
pip install aiohttp beautifulsoup4          # 依赖
python3 javCrul_ai.py                        # 默认 30 页 / 10 并发
python3 javCrul_ai.py --pages 5 --concurrency 3
python3 javCrul_ai.py --dry-run              # 只跑不写服务器
```

结果在 `output/magnet_<结束时间>.txt`，每行 `标题: 详情页: magnet:...`
（运行中先写隐藏临时文件 `.magnet_tmp_*.txt`，结束时按结束时间重命名；中断也不丢已提取结果）。

| 参数 | 默认 | 说明 |
|---|---|---|
| `--pages` | 30 | 抓取页数 |
| `--concurrency` | 10 | 并发数 |
| `--min-score` | 4.5 | 最低评分（严格大于） |
| `--min-count` | 600 | 最低评价人数（严格大于） |
| `--proxy` | 空 | 代理，如 `http://127.0.0.1:7897`（或环境变量 `JAVCRUL_PROXY`） |
| `--rps` | 4.0 | 全局限速：每秒最多请求数，0=不限速（建议 2~5） |
| `--min-interval` | 0 | 两次请求最小间隔（秒），0 表示由 `--rps` 换算 |
| `--delay` | 0 | 每次请求前额外等待（秒），想更慢就加 |
| `--cooldown` | 20 | 某个请求被 429 后，**所有任务**一起暂停的秒数 |
| `--max-retries` | 5 | 单个请求最大重试次数 |
| `--output-dir` | output | 结果目录 |
| `--api-base` | `http://YOUR_SERVER:9099` | 去重服务地址（或环境变量 `JAVCRUL_API_BASE`） |
| `--batch-size` | 100 | 每次批量判断/保存条数 |
| `--api-key` | 空 | 服务端配了 `CRAWLER_API_KEY` 时填（或环境变量 `JAVCRUL_API_KEY`） |
| `--dry-run` | 关 | 只抓取不写服务器 |

### 限速控制

内置全局限速器（所有并发任务共用）：`--rps` 控制每秒请求数、`--delay` 额外放慢、
`--cooldown` 让所有任务在遇到 429 时一起暂停；被限流后自动拉大间隔，成功后逐步恢复，
并优先遵守 `Retry-After`。运行结束会打印限流统计。

```bash
python3 javCrul_ai.py --rps 2                 # 慢速稳妥
python3 javCrul_ai.py --rps 4 --delay 0.3     # 默认再慢一点
python3 javCrul_ai.py --rps 0                 # 关闭限速（不推荐）
```

### 去重安全

批量判断接口自动重试 3 次；仍失败则降级为逐条 `GET /api/exists`；
逐条也失败或去重结果未覆盖全部标题时，**直接中止运行且不生成结果文件**
（不会把"接口不可用"当成"未采集"）。命中去重的标题会在日志中打印
`跳过 <标题> ← 库中已存在: <menu 中的标题> [EXACT/FULLTEXT/LIKE]`。

服务端不可用时（404/401/连不上），采集端会**自动降级**为逐条 `GET /api/exists`，并跳过写入记录。

---

## 十、配置项（`meet-before/config.env`）

| 变量 | 默认 | 说明 |
|---|---|---|
| `SERVER_PORT` | 8081 | 服务端口（部署时设为 8083） |
| `DB_HOST` / `DB_PORT` / `DB_NAME` | 127.0.0.1 / 3306 / collect | 数据库 |
| `DB_USER` / `DB_PASSWORD` | root / 空 | **必须填写** |
| `JWT_BASE64_SECRET` | 空 | 登录服务的 `jwt.base64-secret`，**必须一致**，否则菜单 CRUD 全部 401 |
| `CRAWLER_API_KEY` | 空 | 留空=不校验；填写后请求需带 `X-API-Key` |
| `CRAWLER_CHECK_MAX_TITLES` | 2000 | 单次批量判断上限 |
| `CRAWLER_SYNC_BATCH_SIZE` | 1000 | 同步批大小 |
| `CRAWLER_SYNC_INTERVAL_MS` | 300000 | 定时同步间隔（5 分钟） |
| `CRAWLER_MATCH_IGNORE_NUMERIC_PREFIX` | false | 忽略番号前的数字前缀 |
| `CRAWLER_MATCH_STRIP_LEADING_ZEROS` | false | 去掉番号数字部分前导 0 |
| `CRAWLER_MATCH_FULLTEXT_ENABLED` | true | 全文兜底开关 |
| `CRAWLER_MATCH_LIKE_MIN_LENGTH` | 4 | 走 LIKE 兜底的最小标题长度 |

---

## 十一、修改数据库密码

```bash
bash /opt/meet-before-ai/change_db_password.sh --dry-run   # 先看会做什么
bash /opt/meet-before-ai/change_db_password.sh             # 正式执行
```

流程：输入两次新密码（8~64 位，仅限 字母数字和 `_ . @ ! # % + = ? ^ ~ -`）→ 校验当前密码 →
备份配置 → `ALTER USER 'root'@'localhost' / 'root'@'%'` → 更新 `config.env` 的 `DB_PASSWORD` →
更新登录服务单元里的 `--spring.datasource.password` → `daemon-reload` + 重启两个服务 →
健康检查；**任一失败自动回滚**（密码、配置、单元全部恢复）。

> 改完密码后，本机直连数据库的脚本（如入库脚本）也要同步更新自己的配置。

---

## 十二、安全注意事项

1. **不要提交**：`meet-before/config.env`、任何 `db_config.json`、日志、`*.pid`、构建产物（已在 `.gitignore`）。
2. `DB_PASSWORD`、`JWT_BASE64_SECRET`、`CRAWLER_API_KEY` 只能通过环境变量 / `config.env` 注入，代码里没有默认值。
3. 采集接口（`check/batch`、`need-view/batch-save`、`health`、`exists`）默认匿名可调用；
   菜单 CRUD 需要登录态 JWT。公网部署建议配置 `CRAWLER_API_KEY`（nginx 代理已透传 `X-API-Key`）。
4. 菜单 CRUD 目前只校验「已登录」，未按角色区分（如需限制删除/修改，可在 JWT 校验后判断 `auth` 声明里的角色）。
5. MySQL 建议只允许本机/白名单访问。

---

## 十三、已知限制 / 待办

- 全文兜底会把 `MAAN-571` 判为已存在（命中 `300MAAN-571`），用于避免同一支影片重复下载；
  不需要时设 `CRAWLER_MATCH_FULLTEXT_ENABLED=false`。
- 去重只看 `menu`，因此**未下载的影片每次运行都会重新输出**（`need_view` 不会重复插入）。
  若希望「输出过就不再输出」，需要把 `need_view` 纳入去重。
- `need_view` 历史数据的 `magnet` 为空（老数据只有标题）。
- 登录服务是外部依赖（本仓库不含其源码），需要它提供 `/api/authenticate`；
  若没有登录服务，菜单 CRUD 不可用，但采集去重接口不受影响。
