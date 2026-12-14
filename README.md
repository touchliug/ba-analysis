# ba-analysis — 币安数据分析服务

读取 MySQL 中的 K 线/持仓量/多空比,运行各类分析器、共振工作流与定时扫描,并通过 Web / API / 邮件推送结果。
**从不访问币安 API。**

## 职责
- 13 个分析器,其中 3 个核心日线分析器（底部吸筹/持仓背离/首阴日）默认启用以驱动每日共振工作流,其余默认禁用,均可经网页或 API 手动触发(参数规格由各分析器提供,默认值读配置):

| 分析器 | 定位 |
|---|---|
| 首阴日 | 见顶做空信号:连涨后首根阴线,次日开盘做空,带止盈止损 |
| 连续上涨 | 首阴日候选池(已合并缓涨币:限单日涨幅/缩量即温和连涨) |
| 大幅上涨 | N 日涨幅超阈值的强势币 |
| N日区间 | N 日高低点与现价位置,标记豹子号/整数关口(合并 N日高低点 + N日最低) |
| 持仓背离 | 持仓量明显增加而价格不跟,判偏多/偏空(合并持仓量连增 + 价涨仓增) |
| 低位插针 | 低位横盘中的长下影支撑测试 |
| 底部吸筹 | 底部位置 + 低点抬高 + 量能回升 + 振幅收敛评分 |
| 山寨币暴涨预警 | 吃货比 + 量能扩张 + 起爆 K 线 + OI 蓄力评分 |
| 反转做多 | 连跌后温和反转,次日开盘做多,带止盈止损 |
| 多空比异动 | 大户持仓多空比抬升 + 主动买盘 + 与散户背离(1h LSR) |
| 价格连续上涨 | 连续 N 根 K 线收阳(close > open),周期可选 1d/1h |
| 价格连续下跌 | 连续 N 根 K 线收阴(close < open),周期可选 1d/1h |
| OI连续上涨 | 连续 N 期 `sum_open_interest`(币本位数量)递增,周期可选 1d/1h |

- 日线类分析器只用**已收盘**日 K(`AbstractKlineAnalyzer.closedCandlesOnly`),最新已收盘根超过 1 天的币视为同步滞后跳过;
  首阴日/反转做多需要当日开盘价作入场价,自行处理
- 连续扫描分析器支持 `interval=1d/1h` 与 `periods`(默认 5),只使用已收盘数据;1h 模式容忍 2 小时同步延迟
- 行情查询接口 `MarketController`(多空比/涨跌幅/成交额/资金费率排行/阶段识别/选币/资金流)
- 小时连涨 OI 增扫描 `/api/market/hourly-rise-oi`: 最近 N 根已收盘 1h 线全部收阳 + 同窗口 `sum_open_interest`(币数)净增,
  独立页面「小时连涨OI增」, 结果按 periods 缓存在内存, 不落库
- 启动扫描 `/api/market/setup-scan?type=volume-spike|flag-breakout|pullback-confirm|retail-short`:
  四个捕捉器共用一次全市场加载(1h + 1d K线、1h OI、多空比、费率), 独立页面「启动扫描」,
  结果按 type 缓存在内存; `type` 见 `/api/market/setup-scan/types`, `refresh=true` 强制重扫
- 核心共振工作流 `/api/workflow/dashboard`、`POST /api/workflow/run`、`POST /api/workflow/send-digest`:
  日线 72h 观察池（底部吸筹 / 持仓背离）与小时级启动信号（放量突破 / 高位旗形 / 突破回踩 / 散户空头拥挤）共振匹配,并支持早报、共振提醒、单根放量急涨(`sudden-surge`)与 4h 连涨邮件告警
- 邮件推送记录 `/api/workflow/email-logs`: 自动存档每次邮件推送到 `email_push_log`（保留 90 天）,支持按场景/币种检索与回溯详情
- 4h 连涨监控 `/api/market/four-hour-rise`: 最近 N 根已收盘 4h 线连阳 + 放量 + 强于 BTC 过滤,支持定时及手动邮件告警
- 分析接口 `AnalysisController`、报告输出 `ReportWriter`
- 可选管理鉴权 `AdminAuthFilter`: 在 `.env` 配置 `ADMIN_PASSWORD` 后自动保护 `POST /api/**`、`/api/workflow/email-logs*` 及 `refresh=true` 强刷请求(支持 Basic Auth / Bearer / `X-Admin-Token`)
- 币种全集从库推导:`symbols` 表为主、`klines` 去重兜底(同步服务写了哪些币就分析哪些);每次手动/定时分析前都会重新读取
- 健康检查 `/api/health` 会实际查询数据库,MySQL 不可用时返回 503

> 5m 日内链路(短期急涨/综合评分/MarketFeatureService)已移除:ba-sync 不同步 5m 数据,
> 该链路只能产出空报告。若将来需要,先在 ba-sync 补 5m K线/OI 同步再恢复。

## 与 ba-sync 的关系
两个服务**完全独立**,仅通过 MySQL 交换数据。行情数据表(klines/open_interest/funding_rate/long_short_ratio/ticker_24h/premium_index/symbols)的拉取、写入与 DDL 全部由 `ba-sync` 负责,本服务严格只读;本服务仅自行维护一张推送归档表 `email_push_log`(启动/写入失败时自动降级,不影响分析功能)。**首次部署需先启动 `ba-sync` 建表并灌入数据**,否则本服务读到空表。
数据读取层 `DataFetchService` 已无任何币安回退逻辑:读不到就返回空并打 warn,提示同步服务落后。

## 定时任务(application.yml `binance.schedule`,北京时间)
| 任务 | cron | 说明 |
|---|---|---|
| daily-analysis | `0 15 8 * * ?` | 每日 08:15 运行已启用的日线级分析器(默认启用底部吸筹/持仓背离/首阴日),更新 72h 观察池并发送早报 |
| short-term-analysis | `0 */5 * * * ?` | 每 5 分钟运行日内批次(多空比异动;含 interval=1h 的连续扫描;默认关闭) |
| hourly-scan | `0 10 * * * ?` | 每小时扫描最近 N 根已收盘 1h 连阳且同窗口 `sum_open_interest` 净增(页面读内存缓存) |
| setup-scan | `0 12 * * * ?` | 每小时运行四个启动捕捉器(放量突破/高位旗形/突破回踩/散户空头拥挤)并触发共振/急涨告警 |
| four-hour-alert | `0 5 0/4 * * ?` | 每 4 小时扫描已收盘 4h 连涨信号并触发邮件告警 |

## 运行
```bash
mvn package -DskipTests
./start.sh config     # 首次: 从 config/application.yml.example 生成 config/application.yml (全量配置, 不入库)
cp .env.example .env  # 首次: 填 DB_PASSWORD
./start.sh cert       # 首次: 生成自签名证书 keystore.p12 (不入库)
./start.sh setcap     # 非 root 部署: 授权 java 绑定 443 (一次性; 或用 sudo 启动)
./start.sh            # 后台启动; HTTPS, 端口 443
./start.sh log
./start.sh status
```
无需出网,只需能连到 MySQL。访问 `https://<host>/`(自签名证书,浏览器首次需手动信任)。

### 部署配置
- `config/application.yml` 是部署时的配置来源:列出全部配置项,启动时逐项覆盖 jar 内打包的 `application.yml`。
  改完 `./start.sh restart` 即可,无需重新打包。缺失时 `start.sh` 拒绝启动,不会静默沿用 jar 内默认值。
- 模板 `config/application.yml.example` 入库;真实的 `config/application.yml` 被 `.gitignore` 忽略,只留在部署机。
- 密码默认写成 `${DB_PASSWORD}` 由 `.env` 提供(配置引用了它而 `.env` 没填时 `start.sh` 会提示并退出),也可直接写明文。
- 升级代码若新增配置项,`config/application.yml` 没写的新项沿用 jar 内默认值,需对照模板补齐。

### HTTPS / 端口 443 说明
- SSL 配置在 `config/application.yml` 的 `server.ssl.*`,读 `./keystore.p12`(自签名,`.gitignore` 已忽略,不入库)。
- 证书生成命令封装在 `./start.sh cert`(`keytool` 生成 PKCS12,SAN 含公网 IP + localhost,有效期 10 年)。
- 443 是特权端口:非 root 启动需先 `./start.sh setcap`(底层 `setcap cap_net_bind_service`),或直接 `sudo ./start.sh`。生产更推荐用 Nginx 反代在 443 终止 SSL。
- 自签名证书浏览器会提示"不安全";要消除需换正式 CA 证书(如 Let's Encrypt),把 `key-store` 指向对应密钥库即可。
- 敏感口令(`DB_PASSWORD`、`SSL_KEYSTORE_PASSWORD`、`MAIL_PASSWORD`、`ADMIN_PASSWORD`)放本地 `.env`(不入库),`start.sh` 启动时自动加载;`SSL_KEYSTORE_PASSWORD` 默认 `changeit`,`ADMIN_PASSWORD` 留空则不开启接口鉴权。
