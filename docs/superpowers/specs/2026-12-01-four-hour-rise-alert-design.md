# 4 小时 K 线连涨后台监控 + 邮件告警 + 前端告警页面设计

- 日期：2026-12-01
- 状态：待批准
- 方案：A（独立后台监控服务 + 邮件通知模块 + 前端「4h连涨告警」查询页面）

## 1. 背景与目标

用户希望在 `ba-analysis` 中增加一个后台常驻定时监控功能：监控币安所有 U 本位永续合约的 **4 小时（`4h`）K 线**，只要某个合约**最近连续 2 根已收盘的 4h K 线都是上涨（`close > open`，不设涨幅过滤门槛）**，就自动触发告警并发送汇总邮件；同时在前端提供一个可随时查询、切换连涨根数、手动刷新及手动测试发信的**「4h连涨告警」**页面。

代码库现状核查结论：
1. **底层数据已就绪**：`ba-sync` 已经每 15 分钟（`0 1/15 * * * ?`）同步全市场 522 个合约的 `4h` K 线（含强制刷新最新 2 根）写入 MySQL `klines` 表（`interval='4h'`）。因此无需修改 `ba-sync`，也无需从 `ba-analysis` 访问币安 API。
2. **`DataFetchService` 仅需放开 `4h`**：现有 `DataFetchService.fetchKlines` 已支持按任意 `interval` 批量读库并带 60 秒内存缓存，只需在 `intervalMillis(String interval)` 中新增 `case "4h" -> 4 * HOUR_MS` 即可。
3. **邮件模块需新增**：`ba-analysis/pom.xml` 目前未引入 `spring-boot-starter-mail`，需引入并配置 SMTP 参数（通过环境变量注入账号密码，不在版本库硬编码密钥）。

## 2. 需求与非目标

### 2.1 核心需求

| 项 | 定义 |
|---|---|
| 监控范围 | `symbols` 表中 `status='TRADING'` 的全部 U 本位永续合约 |
| K 线周期 | 固定 `4h`（北京时间 `00:00 / 04:00 / 08:00 / 12:00 / 16:00 / 20:00` 整点收盘） |
| 定时频率 | 默认每 4 小时在整点后第 5 分钟执行（`0 5 0/4 * * ?`），比 `ba-sync` 的 `:01` 4h 同步晚 4 分钟，确保刚收盘的 4h K 线已入库 |
| 连涨判定 | 最近 `N` 根**已收盘** `4h` K 线全部满足 `close > open`（严格大于，平盘不算上涨），**不设最小涨幅过滤门槛**；`N` 默认 `2`，配置与前端可切换 `2 ~ 10` |
| 邮件告警 | 定时扫描命中数量 `> 0` 且当前 4h 收盘窗口尚未发过邮件时，将所有命中合约按窗口累计涨幅降序汇总为**一封 HTML 表格邮件**发送 |
| 前端页面 | 左侧导航「行情」分组新增 **「4h连涨告警」**，支持查看最新扫描结果、切换连涨根数（2/3/4/5/6 根）、点击「立即扫描」、点击「发送告警邮件」以及点击任意行跳转该币「资金流」 |

### 2.2 非目标与反目标（Anti-goals）

- **不写数据库、不调币安 API、不改 `ba-sync`**：严格保持 `ba-analysis` 只读 MySQL 边界。
- **不污染现有 13 个分析器**：不改动 `PriceRiseStreakAnalyzer` 的默认 `1d / 5 根` 配置和报告文件输出。
- **禁止逐币单发邮件（反目标）**：全市场 522 个币每 4 小时可能有数十到上百个币满足 2 连阳，必须合并为一封汇总邮件，绝不能一个币发一封导致邮箱轰炸或 SMTP 封禁。
- **邮件未配置或发送失败不得拖垮扫描与页面查询**：未启用邮件或 SMTP 异常时，后台扫描和前端告警页面仍正常工作，并在页面与日志中展示最近一次发信状态。

## 3. 方案对比

| 方案 | 做法 | 权衡与结论 |
|---|---|---|
| **方案 A（选定）** | **独立 `FourHourRiseAlertService` + `FourHourRiseAlertScheduler` + `EmailNotificationService` + `FourHourRiseAlertController` + 前端「4h连涨告警」页** | **用户已选**。与现有 `HourlyRiseOiService` 模式一致，后台定时告警与前端独立查询页职责清晰，不影响现有 13 个分析器。 |
| 方案 B | 改造 `PriceRiseStreakAnalyzer` 支持 `4h` 并在 `AnalysisScheduler` 挂载邮件钩子 | 会把「网页手动分析器默认配置（1d/5根）」与「后台 4h 2连阳定时告警」耦合在同一个配置项上，已排除。 |

## 4. 详细设计

### 4.1 整体数据流

```text
FourHourRiseAlertScheduler (cron: "0 5 0/4 * * ?")
   └─> FourHourRiseAlertService.runScheduledScanAndAlert()
         ├─ 1. scan(defaultPeriods=2)
         │     ├─ SymbolService.getSymbolNames()
         │     ├─ DataFetchService.fetchKlines(symbols, "4h", max(periods + 20, 26))
         │     ├─ 过滤未收盘 (closeTime >= now) 与过期 (最新已收盘 closeTime 距 now > 8h) K线
         │     ├─ 逐币判定最近 periods 根是否全部 close > open
         │     ├─ 计算实际连阳根数 streak、窗口累计涨幅、倒数第2根与最新根涨幅、24h成交额(近6根4h之和)
         │     └─ 按窗口累计涨幅降序写入内存槽 slots.put(periods, result)
         └─ 2. 若 mail.enabled=true 且 matchedCount > 0 且 latestWindowEnd > lastEmailedWindowEnd
               └─> EmailNotificationService.sendFourHourRiseAlert(result)
                     └─ 发送成功后更新 lastEmailedWindowEnd、lastMailSentAt、lastMailStatus
```

### 4.2 匹配与指标计算口径

对每个交易对（`symbol`）：

1. **取数与已收盘过滤**：
   - 取最近 `max(periods + 20, 26)` 根 `4h` K 线（多取 20 根用于统计实际已连续上涨多少根 `streak`，至少取 6 根用于计算 24h 成交额）。
   - 仅保留 `k.getCloseTime() < startedAt` 的**已收盘** K 线。
   - 若已收盘 K 线为空，或最后一根的 `closeTime` 距 `startedAt` 超过 `8 小时`（`2 * FOUR_HOUR_MS`，视为停牌或同步滞后），跳过该币并计入 `skippedStale`。
   - 若已收盘 K 线数量 `< periods`，跳过。
2. **连涨判定**：
   - 从最后一根已收盘 K 线往前倒推，统计连续满足 `closePrice > openPrice` 的根数 `streak`。
   - 若 `streak < periods`，不命中。
3. **指标计算（命中时）**：
   - **窗口范围**：取最近 `periods` 根已收盘 K 线（`win = closed.subList(closed.size() - periods, closed.size())`）：
     - `windowStart = win.get(0).getOpenTime()`
     - `windowEnd = win.get(win.size() - 1).getCloseTime()`
     - `price = last.getClosePrice()`
     - `windowChangePercent = (last.closePrice / win.get(0).openPrice) - 1`（小数形式，如 `0.085` 表示 `+8.50%`，与 `HourlyRiseOiService` / `AlertService` 保持一致）
   - **最后两根单根涨幅**（便于直观对比这两根 4h K 线各自的强度）：
     - `prevBarChangePercent = (prev.closePrice / prev.openPrice) - 1`（倒数第 2 根 `4h` 涨幅）
     - `lastBarChangePercent = (last.closePrice / last.openPrice) - 1`（最新已收盘 `4h` 涨幅）
   - **实际连阳根数与累计涨幅**：
     - `streak`：实际连续收阳的 `4h` 根数（`>= periods`）
     - `streakChangePercent = (last.closePrice / closed.get(closed.size() - streak).openPrice) - 1`
   - **成交额**：
     - `lastBarQuoteVolume = last.getQuoteAssetVolume()`（最新一根 4h 成交额）
     - `quoteVolume24h` = 最近 `min(6, closed.size())` 根已收盘 `4h` K 线的 `quoteAssetVolume` 之和（6 根 4h = 24h）。
4. **排序**：
   - 按 `windowChangePercent` 降序（窗口累计涨幅最大的排最前），次序按 `quoteVolume24h` 降序。

### 4.3 服务层与数据结构（`FourHourRiseAlertService`）

- 常量与缓存机制（对齐 `HourlyRiseOiService`）：
  - `MIN_PERIODS = 2`，`MAX_PERIODS = 10`
  - `FOUR_HOUR_MS = 4 * 3_600_000L`
  - `KLINE_STALE_MS = 2 * FOUR_HOUR_MS`（8 小时）
  - `CACHE_MAX_AGE_MS = 3_600_000L`（1 小时缓存有效期，且当跨越新的 4h 整点边界时自动失效重扫）
  - 按 `periods` 分槽缓存 `ConcurrentHashMap<Integer, ScanResult> slots` + `ConcurrentHashMap<Integer, ReentrantLock> locks`（`DEFAULT_LOCK_WAIT_MS = 30_000L`）。
- 邮件状态追踪（内存 volatile / 原子字段，附加在接口返回中供前端展示）：
  - `lastEmailedWindowEnd`（`long`，上次定时发信对应的最新 4h K 线 `closeTime`，防同一 4h 周期重复定时发信）
  - `lastMailSentAt`（`long`，上次成功发信时间戳，未发过为 `0`）
  - `lastMailStatus`（`String`，如 `"未发送"` / `"已发送 (2026-12-01 08:05, 86个币)"` / `"发送失败: ..."` / `"邮件未启用"`）

数据记录定义：

```java
public record Match(
        String symbol,
        double price,
        double windowChangePercent,
        double prevBarChangePercent,
        double lastBarChangePercent,
        int periods,
        int streak,
        double streakChangePercent,
        long windowStart,
        long windowEnd,
        double lastBarQuoteVolume,
        double quoteVolume24h) {}

public record MailStatus(
        boolean enabled,
        boolean configured,
        long lastSentAt,
        long lastEmailedWindowEnd,
        String statusText) {}

public record ScanResult(
        long scannedAt,
        int totalSymbols,
        int matchedCount,
        int periods,
        int skippedStale,
        long windowStart,
        long windowEnd,
        MailStatus mailStatus,
        List<Match> matches) {}
```

### 4.4 邮件通知服务（`EmailNotificationService`）

1. **依赖**：在 `pom.xml` 新增 `org.springframework.boot:spring-boot-starter-mail`。
2. **组件设计**：
   - 使用 `ObjectProvider<JavaMailSender>` 注入（避免未配置 `spring.mail.host` 时容器启动失败）。
   - 检查 `isConfigured()`：`mailSender != null` 且 `spring.mail.host`、`from`、`to` 非空。
   - **邮件标题格式**：
     `[ba-analysis] 4h K线连涨告警：共 {matchedCount} 个合约连续 {periods} 根4h上涨 ({窗口结束时间})`
   - **邮件正文（HTML 表格）**：
     - 顶部摘要：扫描时间、4h K 线窗口区间（北京时间）、扫描总合约数、命中合约数、前 5 名领涨币种速览。
     - 表格列：`#`、`币种`、`现价`、`{periods}根4h累计涨幅`、`前一根4h涨幅`、`最新4h涨幅`、`实际连阳`、`最新4h成交额`、`24h成交额`、`收盘时间`。
   - **发送方式**：支持配置多个收件人（逗号分隔）；发送超时（`connectiontimeout=10000`、`timeout=15000`、`writetimeout=15000`）防止阻塞调度线程。

### 4.5 定时调度器（`FourHourRiseAlertScheduler`）

```java
@Scheduled(cron = "${binance.schedule.four-hour-alert:0 5 0/4 * * ?}")
public void runFourHourAlert() { ... }
```

- 当 `binance.four-hour-alert.enabled=true`（默认 `true`）时执行：
  1. 调用 `fourHourRiseAlertService.scan(periods)` 更新默认 `periods`（2 根）缓存槽；
  2. 若命中数 `> 0`，测定本轮最大 `windowEnd`（即最新已收盘 4h K 线的 `closeTime`）；若 `windowEnd > lastEmailedWindowEnd` 且 `mail.enabled=true`，调用 `sendAlertEmail(result, false)`，发送成功后将 `lastEmailedWindowEnd` 更新为该 `windowEnd`。
  3. 捕获所有异常打 `log.error`，不影响下次调度与 Web 服务。

### 4.6 Web API（`FourHourRiseAlertController`）

1. **查询 / 手动刷新扫描结果**：
   ```http
   GET /api/market/four-hour-rise?periods=2&refresh=false
   ```
   - `periods`：默认取配置的 `2`，clamp 到 `2 ~ 10`。
   - `refresh=false`：优先读缓存（缓存未满 1 小时且未跨新的 4h 整点收盘时直接返回）；`refresh=true`：强制重新扫描。
   - 并发锁被占用且无缓存时返回 `503`（与 `HourlyRiseOiController` 一致）。
2. **手动触发发送告警邮件（供前端按钮测试/重发）**：
   ```http
   POST /api/market/four-hour-rise/send-mail?periods=2
   ```
   - 取当前 `periods` 的最新扫描结果（无缓存则先扫一次），立即调用邮件服务发送一封告警邮件（不受 `lastEmailedWindowEnd` 防重限制，也不要求 `mail.enabled=true`，只要 SMTP 账号与收件人已配置即可发；若未配置 SMTP/收件人则返回 `400` 及具体缺失项提示，方便排查配置）。

### 4.7 前端「4h连涨告警」页面（`static/js/app.js`）

1. **导航菜单**：
   - 在 `MARKET_ITEMS` 第一项或紧挨「小时连涨OI增」新增：
     `{ view: 'market-four-hour-rise', label: '4h连涨告警' }`
2. **页面结构（`renderFourHourRise()`）**：
   - **规则说明栏**：说明口径（全市场合约最近 N 根已收盘 4h K 线全部 `close > open`，不限涨幅；每 4 小时在 `00:05 / 04:05 / 08:05 / 12:05 / 16:05 / 20:05` 自动扫描并发送汇总邮件）及当前邮件状态（如 `邮件告警：已开启 · 上次发送：12-01 08:05` 或 `邮件告警：未配置 SMTP`）。
   - **工具栏**：
     - 连涨根数下拉框：`2 根 (8h)`（默认）、`3 根 (12h)`、`4 根 (16h)`、`5 根 (20h)`、`6 根 (24h)`；
     - 搜索过滤框（前端按币种名即时过滤，方便在命中较多时秒找特定币如 `EVAA`、`PIEVERSE`）；
     - 「立即扫描」按钮（触发 `refresh=true`）；
     - 「发送告警邮件」按钮（触发 `POST /api/market/four-hour-rise/send-mail`，带发送中状态与结果提示）。
   - **结果表格列**：
     `#` | `币种` | `现价` | `N根4h涨幅` | `前一根4h` | `最新4h` | `实际连阳` | `最新4h成交额` | `24h成交额` | `收盘时间`
   - **交互**：点击任意币种行，直接跳转到该币的「资金流」页面（复用 `state.flowSymbol`）；页面打开期间每 60 秒静默拉一次缓存。

### 4.8 配置文件设计（`application.yml` & `AppProperties.java`）

在 `application.yml` 中增加：

```yaml
spring:
  mail:
    host: ${MAIL_HOST:smtp.qq.com}
    port: ${MAIL_PORT:465}
    username: ${MAIL_USERNAME:}
    password: ${MAIL_PASSWORD:}
    protocol: smtps
    default-encoding: UTF-8
    properties:
      mail:
        smtp:
          auth: true
          ssl:
            enable: ${MAIL_SSL_ENABLE:true}
          starttls:
            enable: ${MAIL_STARTTLS_ENABLE:false}
          connectiontimeout: 10000
          timeout: 15000
          writetimeout: 15000

binance:
  schedule:
    four-hour-alert: "0 5 0/4 * * ?"

  # 4h K线连涨监控与邮件告警
  four-hour-alert:
    enabled: true
    periods: 2
    mail:
      enabled: ${ALERT_MAIL_ENABLED:false}
      from: ${ALERT_MAIL_FROM:${MAIL_USERNAME:}}
      to: ${ALERT_MAIL_TO:}
```

说明：
- 默认通过环境变量 `MAIL_HOST` / `MAIL_PORT` / `MAIL_USERNAME` / `MAIL_PASSWORD` / `ALERT_MAIL_TO` / `ALERT_MAIL_ENABLED`（或本地 `config/application.yml`）配置邮箱，不会把邮箱授权码泄露到 Git 仓库。
- `AppProperties` 新增 `FourHourAlertConfig`（含 `enabled`、`periods`、`MailConfig` 子对象），`ScheduleConfig` 新增 `fourHourAlert`。

## 5. 边界与异常处理

| 场景 | 处理方式 |
|---|---|
| 当前正在走、尚未收盘的 4h K 线 | `closeTime >= now` 自动丢弃，只看已收盘的完整 4h K 线 |
| 某币 4h K 线最后已收盘根距今 > 8h | 视为过期/停牌，跳过并计入 `skippedStale` |
| 某根 4h K 线平盘（`close == open`） | 不算上涨（要求严格 `close > open`） |
| 同一 4h 窗口内页面多次点「立即扫描」 | 只刷新缓存，不触发定时器的自动发信；只有定时任务或手动点「发送告警邮件」才发信 |
| 定时任务在同一 4h 窗口重复触发 | 比对 `windowEnd <= lastEmailedWindowEnd` 自动跳过发信 |
| 未配置 SMTP 或收件人 | 服务正常启动、定时扫描正常更新缓存、页面正常查询；`mailStatus` 显示“未配置邮箱参数” |
| SMTP 发送抛异常（网络/授权码错误） | 捕获异常记入日志与 `lastMailStatus`，不影响扫描结果缓存与页面返回 |

## 6. 测试计划

1. **`DataFetchServiceTest`**：验证 `intervalMillis("4h") == 14_400_000L` 及 `fetchKlines(..., "4h", ...)` 批量查询与缓存隔离。
2. **`FourHourRiseAlertServiceTest`**：
   - 连续 2 根已收盘 4h `close > open` → 命中，验证 `windowChangePercent`、`prevBarChangePercent`、`lastBarChangePercent`、`streak`（如实际 4 连阳时 `streak=4`）、`quoteVolume24h`（近 6 根 4h 之和）计算准确；
   - 倒数第 1 根或第 2 根收阴/平盘 → 不命中；
   - 未收盘的当前 4h K 线被丢弃，不参与判定；
   - 最新已收盘 4h K 线距今超过 8 小时 → 跳过并计入 `skippedStale`；
   - 定时扫描触发邮件发送后，同一 `windowEnd` 第二次调用不再重复发邮件；下一个 4h 窗口（`windowEnd` 推进）才再次发信。
3. **`EmailNotificationServiceTest`**：
   - 未配置收件人或 `JavaMailSender` 时安全跳过并返回明确状态；
   - 配置齐全时构建的 HTML 邮件包含命中数量、币种、涨幅表格。
4. **`FourHourRiseAlertControllerTest`**：
   - `GET /api/market/four-hour-rise` 参数 clamp、缓存读取与 503 繁忙处理；
   - `POST /api/market/four-hour-rise/send-mail` 成功发送与未配置时返回 400 提示。
