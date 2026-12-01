# 4 小时 K 线连涨监控 + 邮件告警 + 前端告警页面 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `ba-analysis` 中新增 4 小时 K 线连续上涨（默认连续 2 根 `close > open`）后台定时监控与 HTML 汇总邮件告警，并在前端「行情」下提供可查询、可切换连涨根数、可手动刷新和手动测试发信的「4h连涨告警」页面。

**Architecture:** 复用 `DataFetchService`（放开 `"4h"` 周期读取 MySQL `klines` 表）与 `SymbolService`，新增独立的 `FourHourRiseAlertService`（按 `periods` 分槽缓存扫描结果并维护邮件发送状态与同一 4h 周期防重水位 `lastEmailedWindowEnd`）、`EmailNotificationService`（基于 `spring-boot-starter-mail` 发送汇总 HTML 表格邮件，未配置时安全降级）、`FourHourRiseAlertScheduler`（默认 `0 5 0/4 * * ?`）及 `FourHourRiseAlertController`（提供查询与手动发信 REST 接口），前端在 `static/js/app.js` 新增 `market-four-hour-rise` 视图。

**Tech Stack:** Java 21, Spring Boot 3.2.5 (`spring-boot-starter-web`, `spring-boot-starter-jdbc`, `spring-boot-starter-mail`), JUnit 5, Mockito, Vanilla JS.

**Spec:** `D:\ccdeskwork\ba-analysis\docs\superpowers\specs\2026-12-01-four-hour-rise-alert-design.md`

## Global Constraints

- `ba-analysis` 只读 MySQL：不写库、不调 Binance API、不改 `ba-sync`。
- 连涨判定：最近 `N` 根**已收盘**（`closeTime < startedAt`）`4h` K 线全部满足 `closePrice > openPrice`（严格大于，平盘 `close == open` 不算上涨），**不设最小涨幅过滤门槛**；`N` 默认 `2`，范围 clamp 到 `2 ~ 10`。
- 数据新鲜度：最新一根已收盘 `4h` K 线的 `closeTime` 距 `startedAt` 超过 `8 小时`（`2 * 4 * 3_600_000L`）视为过期/停牌，跳过并计入 `skippedStale`。
- 禁止逐币单发邮件：同一 4h 周期所有命中合约按 `windowChangePercent` 降序汇总为**一封 HTML 表格邮件**；定时任务通过 `windowEnd > lastEmailedWindowEnd` 防重，同一 4h 窗口最多自动发一封邮件。
- 邮件未配置或发送异常不得影响扫描缓存与前端页面查询。

## Review Focus

1. **正在走、尚未收盘的当前 4h K 线（`closeTime >= now`）以及刚好在 `closeTime == now` 毫秒边界的 K 线**：必须被丢弃，只用严格已收盘（`closeTime < startedAt`）的 4h K 线参与连阳判定（由 Task 3 `ignoresUnclosedCurrentFourHourBar` 测试覆盖）。
2. **平盘 K 线（`close == open`）或首根 `openPrice <= 0` 的异常数据**：平盘不得算作上涨，且 `openPrice <= 0` 时不得产生 `NaN`/`Infinity` 破坏 JSON 序列化（由 Task 3 `rejectsFlatBarAndHandlesZeroOpenGracefully` 测试覆盖）。
3. **跨新的 4h 收盘整点时的缓存失效**：即便上次扫描距今不足 1 小时（如 `03:50` 手动扫过，到了 `04:05` 已跨过 `04:00` 新一根 4h 收盘线），`getLatest(periods, false)` 也必须识别出已跨过 4h 边界并重新扫描，而不是返回旧周期的缓存（由 Task 3 `invalidatesCacheWhenCrossingFourHourBoundary` 测试覆盖）。
4. **SMTP 未配置、收件人包含空白字符或多收件人逗号分隔、币种数据含特殊字符**：`EmailNotificationService` 必须自动裁剪收件人空白、在未配置 `host/from/to` 或无 `JavaMailSender` 时安全返回失败状态而不抛未捕获异常（由 Task 2 `parsesCommaSeparatedRecipientsAndSkipsWhenUnconfigured` 测试覆盖）。
5. **定时任务在同一 4h 窗口重复运行或上次发信失败后的重试语义**：发信成功才推进 `lastEmailedWindowEnd`；同一窗口已成功发信后再次触发不重发，若上次发信失败则允许同窗口重试（由 Task 3 `deduplicatesScheduledEmailByWindowEndAndAllowsRetryOnFailure` 测试覆盖）。

---

### Task 1: 放开 `DataFetchService` 的 `4h` 周期并添加 `spring-boot-starter-mail` 与 `FourHourAlertConfig`

**Files:**
- Modify: `D:\ccdeskwork\ba-analysis\pom.xml`
- Modify: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\service\DataFetchService.java`
- Modify: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\config\AppProperties.java`
- Modify: `D:\ccdeskwork\ba-analysis\src\main\resources\application.yml`
- Test: `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\DataFetchServiceTest.java`

**Interfaces:**
- Produces:
  - `DataFetchService.intervalMillis("4h") -> 14_400_000L`
  - `AppProperties.getFourHourAlert() -> AppProperties.FourHourAlertConfig` (`isEnabled()`, `getPeriods()`, `getMail()`)
  - `AppProperties.FourHourAlertConfig.MailConfig` (`isEnabled()`, `getFrom()`, `getTo()`)
  - `AppProperties.ScheduleConfig.getFourHourAlert() -> String` (default `"0 5 0/4 * * ?"`)

- [ ] **Step 1: 在 `DataFetchServiceTest` 中编写 `4h` 周期毫秒数与缓存隔离的失败测试**

在 `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\DataFetchServiceTest.java` 新增测试：

```java
    @Test
    void supportsFourHourIntervalAndKeepsCacheSeparate() {
        assertEquals(4 * 3_600_000L, DataFetchService.intervalMillis("4h"));

        when(dataStore.getKlinesBatch(anyList(), eq("4h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));
        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));

        dataFetchService.fetchKlines(List.of("BTCUSDT"), "4h", 4);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "4h", 2);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1h", 4);

        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("4h"), anyInt(), anyLong());
        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong());
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=DataFetchServiceTest`
Expected: FAIL with `IllegalArgumentException: Unsupported interval: 4h`

- [ ] **Step 3: 修改 `pom.xml`、`DataFetchService.java`、`AppProperties.java` 和 `application.yml`**

1. 在 `D:\ccdeskwork\ba-analysis\pom.xml` 的 `<dependencies>` 中加入：
```xml
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-mail</artifactId>
        </dependency>
```
2. 在 `DataFetchService.intervalMillis(String interval)` 中新增 `case "4h" -> 4 * HOUR_MS;`。
3. 在 `AppProperties` 中：
   - 顶层字段新增 `private FourHourAlertConfig fourHourAlert = new FourHourAlertConfig();`
   - `ScheduleConfig` 新增 `private String fourHourAlert = "0 5 0/4 * * ?";`
   - 新增静态内部类：
```java
    @Data
    public static class FourHourAlertConfig {
        private boolean enabled = true;
        @Min(2)
        private int periods = 2;
        private MailConfig mail = new MailConfig();

        @Data
        public static class MailConfig {
            private boolean enabled = false;
            private String from = "";
            private String to = "";
        }
    }
```
4. 在 `D:\ccdeskwork\ba-analysis\src\main\resources\application.yml` 增加 `spring.mail`、`binance.schedule.four-hour-alert` 与 `binance.four-hour-alert` 配置块（按 Spec 4.8）。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=DataFetchServiceTest`
Expected: PASS

- [ ] **Step 5: 提交 Task 1**

```bash
git -C D:\ccdeskwork\ba-analysis add pom.xml src/main/java/com/ba/analyzer/service/DataFetchService.java src/main/java/com/ba/analyzer/config/AppProperties.java src/main/resources/application.yml src/test/java/com/ba/analyzer/service/DataFetchServiceTest.java
git -C D:\ccdeskwork\ba-analysis commit -m "feat(config): support 4h kline fetch and add 4h alert & mail config"
```

---

### Task 2: 实现邮件通知服务 `EmailNotificationService`

**Files:**
- Create: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\service\EmailNotificationService.java`
- Test: `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\EmailNotificationServiceTest.java`

**Interfaces:**
- Consumes: `AppProperties`, `ObjectProvider<JavaMailSender>`, `org.springframework.core.env.Environment` (or `@Value("${spring.mail.host:}")` / `@Value("${spring.mail.username:}")`)
- Produces:
  - `EmailNotificationService.SendOutcome(boolean success, String message)`
  - `EmailNotificationService.isConfigured() -> boolean`
  - `EmailNotificationService.missingConfigReason() -> String`
  - `EmailNotificationService.sendFourHourRiseEmail(String subject, String htmlBody) -> SendOutcome`
  - `EmailNotificationService.parseRecipients(String rawTo) -> String[]`

- [ ] **Step 1: 编写 `EmailNotificationServiceTest` 单元测试**

创建 `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\EmailNotificationServiceTest.java`，测试：
1. `parsesCommaSeparatedRecipientsAndSkipsWhenUnconfigured`：当 `mailSender == null` 或 `from/to` 为空时，`isConfigured()` 为 `false`，`sendFourHourRiseEmail` 返回 `SendOutcome(false, ...)` 且不抛异常；逗号/分号分隔带空格的收件人如 `" a@qq.com , b@163.com ; "` 被解析为 `["a@qq.com", "b@163.com"]`。
2. `sendsMimeMessageWhenConfigured`：当 `JavaMailSender`、`from`、`to` 均就绪时，调用 `sendFourHourRiseEmail` 会创建并发送 `MimeMessage`，返回 `SendOutcome(true, ...)`。
3. `capturesMailExceptionGracefully`：当 `mailSender.send(MimeMessage)` 抛出 `MailSendException("auth failed")` 时，捕获异常并返回 `SendOutcome(false, "发送失败: auth failed")`。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=EmailNotificationServiceTest`
Expected: FAIL (class `EmailNotificationService` does not exist)

- [ ] **Step 3: 实现 `EmailNotificationService.java`**

在 `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\service\EmailNotificationService.java` 中实现：
- 构造器注入 `ObjectProvider<JavaMailSender> mailSenderProvider`、`AppProperties appProperties` 及 `@Value("${spring.mail.username:}") String mailUsername`。
- `resolveFrom()`：优先取 `appProperties.getFourHourAlert().getMail().getFrom()`，为空时回退到 `mailUsername`。
- `parseRecipients(String rawTo)`：按 `[,;]+` 切分、trim、过滤空串。
- `isConfigured()`：`mailSenderProvider.getIfAvailable() != null` 且 `!resolveFrom().isBlank()` 且 `parseRecipients(to).length > 0`。
- `sendFourHourRiseEmail(String subject, String htmlBody)`：使用 `MimeMessageHelper(mimeMessage, false, "UTF-8")`，`helper.setFrom(from)`，`helper.setTo(recipients)`，`helper.setSubject(subject)`，`helper.setText(htmlBody, true)`，`mailSender.send(mimeMessage)`。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=EmailNotificationServiceTest`
Expected: PASS

- [ ] **Step 5: 提交 Task 2**

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/java/com/ba/analyzer/service/EmailNotificationService.java src/test/java/com/ba/analyzer/service/EmailNotificationServiceTest.java
git -C D:\ccdeskwork\ba-analysis commit -m "feat(mail): add EmailNotificationService with HTML digest and graceful fallback"
```

---

### Task 3: 实现 4h 连涨扫描与告警核心服务 `FourHourRiseAlertService`

**Files:**
- Create: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\service\FourHourRiseAlertService.java`
- Test: `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\FourHourRiseAlertServiceTest.java`

**Interfaces:**
- Consumes: `DataFetchService`, `SymbolService`, `EmailNotificationService`, `AppProperties`
- Produces:
  - `FourHourRiseAlertService.MIN_PERIODS = 2`, `MAX_PERIODS = 10`
  - `FourHourRiseAlertService.clampPeriods(int periods) -> int`
  - `FourHourRiseAlertService.Match(String symbol, double price, double windowChangePercent, double prevBarChangePercent, double lastBarChangePercent, int periods, int streak, double streakChangePercent, long windowStart, long windowEnd, double lastBarQuoteVolume, double quoteVolume24h)`
  - `FourHourRiseAlertService.MailStatus(boolean enabled, boolean configured, long lastSentAt, long lastEmailedWindowEnd, String statusText)`
  - `FourHourRiseAlertService.ScanResult(long scannedAt, int totalSymbols, int matchedCount, int periods, int skippedStale, long windowStart, long windowEnd, MailStatus mailStatus, List<Match> matches)`
  - `FourHourRiseAlertService.ScanBusyException`
  - `FourHourRiseAlertService.scan(int periods) -> ScanResult`
  - `FourHourRiseAlertService.getLatest(int periods, boolean refresh) -> ScanResult`
  - `FourHourRiseAlertService.runScheduledScanAndAlert() -> ScanResult`
  - `FourHourRiseAlertService.sendManualAlertEmail(int periods) -> EmailNotificationService.SendOutcome`

- [ ] **Step 1: 编写 `FourHourRiseAlertServiceTest` 单元测试**

创建 `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\service\FourHourRiseAlertServiceTest.java`，覆盖以下 7 个场景：
1. `matchesTwoConsecutiveRisingFourHourBarsAndComputesMetrics`：4 根已收盘 4h K 线全部收阳（或后 2 根收阳），验证 `periods=2` 时命中，`windowChangePercent`、`prevBarChangePercent`、`lastBarChangePercent`、`streak`、`streakChangePercent`、`lastBarQuoteVolume`、`quoteVolume24h`（近 6 根之和）及降序排序正确。
2. `ignoresUnclosedCurrentFourHourBar`：当前正在走、尚未收盘的第 3 根 4h K 线为大阴线，而前 2 根已收盘 4h K 线收阳 → 丢弃未收盘根，依然命中。
3. `rejectsFlatBarAndHandlesZeroOpenGracefully`：其中一根 `close == open`（平盘）时不命中；`open == 0` 时不产生 `NaN`/`Infinity`。
4. `skipsStaleSymbolWhenLatestClosedBarOlderThan8Hours`：最新已收盘 4h K 线距 `now` 超过 8 小时 → 跳过并计入 `skippedStale`。
5. `invalidatesCacheWhenCrossingFourHourBoundary`：在 `03:55` 扫描缓存后，时钟推进到 `04:05`（虽仅过 10 分钟 `< 1h`，但跨越了 `04:00` 的 4h 整点边界），调用 `getLatest(2, false)` 自动触发重扫。
6. `deduplicatesScheduledEmailByWindowEndAndAllowsRetryOnFailure`：
   - 第一次 `runScheduledScanAndAlert()` 命中且发信成功 → `lastEmailedWindowEnd` 更新为当前 `windowEnd`；
   - 同一 4h 窗口内第二次调用 `runScheduledScanAndAlert()` → 不再调用 `emailService.sendFourHourRiseEmail`；
   - 若发信返回 `SendOutcome(false, ...)`，`lastEmailedWindowEnd` 不推进，允许重试；
   - 下一个 4h 窗口（`windowEnd` 变大）到来时再次发送邮件。
7. `manualSendEmailValidatesConfigurationAndFormatsHtml`：调用 `sendManualAlertEmail(2)` 构建包含币种、涨幅、成交额的 HTML 并调用 `emailService.sendFourHourRiseEmail`。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=FourHourRiseAlertServiceTest`
Expected: FAIL (class `FourHourRiseAlertService` does not exist)

- [ ] **Step 3: 实现 `FourHourRiseAlertService.java`**

在 `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\service\FourHourRiseAlertService.java` 中实现：
- `FOUR_HOUR_MS = 4 * 3_600_000L`，`KLINE_STALE_MS = 2 * FOUR_HOUR_MS`，`EXTRA_BARS = 20`。
- 缓存有效判断：`now - cached.scannedAt() < CACHE_MAX_AGE_MS && (now / FOUR_HOUR_MS) == (cached.scannedAt() / FOUR_HOUR_MS)`（既不超过 1 小时，也没跨过新的 4h 整点边界）。
- `scan(int periods)`：按 Spec 4.2 计算每个命中合约的指标，按 `windowChangePercent` 降序、`quoteVolume24h` 降序排序，生成当前 `MailStatus` 并存入 `slots.put(n, result)`。
- `buildEmailSubject(ScanResult r)` 与 `buildEmailHtml(ScanResult r)`：生成清晰的 HTML 汇总表格邮件（对 symbol 做 HTML 转义，百分比保留 `+X.XX%`，成交额格式化为 `万/亿 U`，时间为 `Asia/Shanghai` `yyyy-MM-dd HH:mm`）。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=FourHourRiseAlertServiceTest`
Expected: PASS

- [ ] **Step 5: 提交 Task 3**

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/java/com/ba/analyzer/service/FourHourRiseAlertService.java src/test/java/com/ba/analyzer/service/FourHourRiseAlertServiceTest.java
git -C D:\ccdeskwork\ba-analysis commit -m "feat(alert): implement FourHourRiseAlertService with 4h boundary cache and mail dedup"
```

---

### Task 4: 实现定时调度器 `FourHourRiseAlertScheduler` 与 REST 控制器 `FourHourRiseAlertController`

**Files:**
- Create: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\scheduler\FourHourRiseAlertScheduler.java`
- Create: `D:\ccdeskwork\ba-analysis\src\main\java\com\ba\analyzer\controller\FourHourRiseAlertController.java`
- Test: `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\scheduler\FourHourRiseAlertSchedulerTest.java`
- Test: `D:\ccdeskwork\ba-analysis\src\test\java\com\ba\analyzer\controller\FourHourRiseAlertControllerTest.java`

**Interfaces:**
- Consumes: `FourHourRiseAlertService`, `EmailNotificationService`, `AppProperties`
- Produces:
  - `FourHourRiseAlertScheduler.runFourHourAlert()` (`@Scheduled(cron = "${binance.schedule.four-hour-alert:0 5 0/4 * * ?}")`)
  - `GET /api/market/four-hour-rise?periods=2&refresh=false` -> `200 ScanResult` | `503` | `500`
  - `POST /api/market/four-hour-rise/send-mail?periods=2` -> `200 Map("success", true, "message", ..., "mailStatus", ...)` | `400 Map("success", false, "error", ...)`

- [ ] **Step 1: 编写 `FourHourRiseAlertSchedulerTest` 和 `FourHourRiseAlertControllerTest`**

1. `FourHourRiseAlertSchedulerTest`：
   - `skipsWhenDisabled`：`fourHourAlert.enabled=false` 时不调用 `service`；
   - `runsScheduledScanAndAlertWhenEnabled`：启用时调用 `service.runScheduledScanAndAlert()`；
   - `swallowsException`：服务抛异常时不向外抛出。
2. `FourHourRiseAlertControllerTest`：
   - `clampsPeriodsAndReturnsLatest`：`periods=1 -> 2`，`periods=99 -> 10`；
   - `returns503WhenBusyAnd500OnError`；
   - `sendMailReturns200OnSuccessAnd400OnFailure`：手动发信成功返回 200，未配置或失败返回 400 + 错误信息。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=FourHourRiseAlertSchedulerTest,FourHourRiseAlertControllerTest`
Expected: FAIL (classes do not exist)

- [ ] **Step 3: 实现 `FourHourRiseAlertScheduler.java` 与 `FourHourRiseAlertController.java`**

1. `FourHourRiseAlertScheduler`：
   - `@Scheduled(cron = "${binance.schedule.four-hour-alert:0 5 0/4 * * ?}")`
   - 若 `!appProperties.getFourHourAlert().isEnabled()` 直接返回；否则调用 `fourHourRiseAlertService.runScheduledScanAndAlert()` 并记录日志。
2. `FourHourRiseAlertController`：
   - `@GetMapping(value = "/api/market/four-hour-rise", produces = "application/json;charset=UTF-8")`
   - `@PostMapping(value = "/api/market/four-hour-rise/send-mail", produces = "application/json;charset=UTF-8")`

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test -Dtest=FourHourRiseAlertSchedulerTest,FourHourRiseAlertControllerTest`
Expected: PASS

- [ ] **Step 5: 提交 Task 4**

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/java/com/ba/analyzer/scheduler/FourHourRiseAlertScheduler.java src/main/java/com/ba/analyzer/controller/FourHourRiseAlertController.java src/test/java/com/ba/analyzer/scheduler/FourHourRiseAlertSchedulerTest.java src/test/java/com/ba/analyzer/controller/FourHourRiseAlertControllerTest.java
git -C D:\ccdeskwork\ba-analysis commit -m "feat(api): add 4h rise alert scheduler and REST endpoints"
```

---

### Task 5: 实现前端「4h连涨告警」查询页面与全量构建验证

**Files:**
- Modify: `D:\ccdeskwork\ba-analysis\src\main\resources\static\js\app.js`
- Modify: `D:\ccdeskwork\ba-analysis\src\main\resources\static\css\style.css`

**Interfaces:**
- Consumes:
  - `GET /api/market/four-hour-rise?periods={periods}&refresh={refresh}`
  - `POST /api/market/four-hour-rise/send-mail?periods={periods}`
- Produces:
  - Sidebar item `{ view: 'market-four-hour-rise', label: '4h连涨告警' }` in `MARKET_ITEMS`
  - `marketApi.fourHourRise(periods, refresh)` and `marketApi.sendFourHourRiseMail(periods)`
  - `renderFourHourRise()` and `loadFourHourRise(refresh, silent)` in `static/js/app.js`

- [ ] **Step 1: 在 `static/js/app.js` 和 `static/css/style.css` 中实现「4h连涨告警」页面**

1. 在 `marketApi` 中新增：
   - `fourHourRise(periods, refresh)`：`GET /api/market/four-hour-rise?periods=${periods || 2}&refresh=${refresh ? 'true' : 'false'}`
   - `sendFourHourRiseMail(periods)`：`POST /api/market/four-hour-rise/send-mail?periods=${periods || 2}`
2. 在 `MARKET_ITEMS` 顶部加入 `{ view: 'market-four-hour-rise', label: '4h连涨告警' }`。
3. 在 `state` 中加入：
   - `fourHourRisePeriod: 2`, `fourHourRiseSearch: ''`, `fourHourRiseSeq: 0`, `fourHourRiseTimer: null`, `fourHourRiseLastData: null`
4. 在 `renderCurrentView()` 中清理 `state.fourHourRiseTimer` 并路由 `case 'market-four-hour-rise': renderFourHourRise(); break;`。
5. 实现 `renderFourHourRise()`、`loadFourHourRise(refresh, silent)` 与 `renderFourHourRiseTable()`：
   - 展示规则说明与当前 `mailStatus.statusText`；
   - 工具栏提供：连涨根数选择（`2 根 (8h)`、`3 根 (12h)`、`4 根 (16h)`、`5 根 (20h)`、`6 根 (24h)`）、币种搜索输入框、`立即扫描` 按钮、`发送告警邮件` 按钮；
   - 表格列：`#`、`币种`、`现价`、`N根4h涨幅`、`前一根4h`、`最新4h`、`实际连阳`、`最新4h成交额`、`24h成交额`、`收盘时间`；
   - 点击任意币种行跳转到 `market-flow`（资金流）视图。

- [ ] **Step 2: 运行全量单元测试并打包 jar**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test package -DskipTests=false`
Expected: All unit tests PASS and `target/ba-analysis-1.0.0.jar` is built successfully.

- [ ] **Step 3: 提交 Task 5**

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/resources/static/js/app.js src/main/resources/static/css/style.css
git -C D:\ccdeskwork\ba-analysis commit -m "feat(ui): add 4h consecutive rise alert query page"
```
