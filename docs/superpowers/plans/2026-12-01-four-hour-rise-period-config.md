# 4h 连涨根数跟随配置 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让「4h连涨告警」页面的默认根数和下拉范围跟随后端配置 `binance.four-hour-alert.periods`，接口在缺省参数时使用配置值。

**Architecture:** 配置仍只有 `AppProperties.FourHourAlertConfig.periods` 一个来源。接口 `periods` 改为可选，缺省时由服务层返回配置值；`ScanResult` 附带 `configuredPeriods/minPeriods/maxPeriods`，前端据此生成下拉并选中。无新增依赖、无写库。

**Tech Stack:** Java 21 / Spring Boot 3.2 / JUnit 5 + Mockito / 原生 JS。

**Spec:** `docs/superpowers/specs/2026-12-01-four-hour-rise-period-config-design.md`

## Global Constraints

- 服务只读 MySQL：不新增任何写库逻辑。
- 不新增第三方依赖。
- 兼容旧调用：显式传 `?periods=N` 行为不变；范围始终 clamp 到 2~10。
- 前端保持无构建链的原生 JS，只改 `static/js/app.js`。

## Review Focus

- 配置值越界（如 1 或 12）：接口与页面都必须 clamp 到 2~10，且下拉选中 clamp 后的值。
- 显式 `?periods=` 空串：Spring 绑定为 null，必须回落到配置值而不是报错。
- 页面首次加载完成前点击「发送告警邮件」：不得传 `undefined` 拼出 `periods=undefined`；未选时由后端用配置值。
- 不同环数并发：缓存按 `periods` 分槽（已有），新增字段不得破坏 `withCurrentMailStatus` 的拷贝。
- 定时任务：不读取页面状态，始终按配置；本计划不得改动调度逻辑。

---

### Task 1: 后端缺省根数取配置 + 返回配置信息

**Files:**
- Modify: `src/main/java/com/ba/analyzer/service/FourHourRiseAlertService.java:72-96`（`ScanResult` 定义）、`:130`（新增方法）、`:177`、`:264`、`:357-362`（构造点）
- Modify: `src/main/java/com/ba/analyzer/controller/FourHourRiseAlertController.java:26-29`、`:43-45`
- Test: `src/test/java/com/ba/analyzer/controller/FourHourRiseAlertControllerTest.java`
- Test: `src/test/java/com/ba/analyzer/scheduler/FourHourRiseAlertSchedulerTest.java`
- Test: `src/test/java/com/ba/analyzer/service/FourHourRiseAlertServiceTest.java`

**Interfaces:**
- Consumes: `AppProperties.getFourHourAlert().getPeriods()`、`FourHourRiseAlertService.clampPeriods(int)`、常量 `MIN_PERIODS=2` / `MAX_PERIODS=10`。
- Produces:
  - `public int FourHourRiseAlertService.configuredPeriods()` —— 返回 `clampPeriods(配置值)`。
  - `ScanResult` 新签名（新增 3 个 int，放在 `periods` 之后）：
    `ScanResult(long scannedAt, int totalSymbols, int matchedCount, int periods, int configuredPeriods, int minPeriods, int maxPeriods, int skippedStale, long windowStart, long windowEnd, MailStatus mailStatus, List<Match> matches)`
  - 控制器两个方法的 `periods` 参数类型改为 `Integer` 且 `required = false`。

- [ ] **Step 1: 写失败测试（控制器缺省取配置）**

在 `FourHourRiseAlertControllerTest` 增加：

```java
@Test
void usesConfiguredPeriodsWhenParamMissing() {
    FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
    when(svc.configuredPeriods()).thenReturn(3);
    when(svc.getLatest(3, false)).thenReturn(empty(3));
    when(svc.sendManualAlertEmail(3))
            .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));
    FourHourRiseAlertController controller = new FourHourRiseAlertController(svc);

    assertEquals(200, controller.fourHourRise(null, false).getStatusCode().value());
    assertEquals(200, controller.sendMail(null).getStatusCode().value());
    verify(svc).getLatest(3, false);
    verify(svc).sendManualAlertEmail(3);
}
```

- [ ] **Step 2: 写失败测试（服务返回配置信息）**

在 `FourHourRiseAlertServiceTest` 增加（复用现有 `setUp` 的 mock 与 `props`）：

```java
@Test
void reportsConfiguredAndAllowedPeriodRange() {
    props.getFourHourAlert().setPeriods(3);
    long t0 = 100 * FOUR_HOUR_MS;
    when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
    when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenReturn(Map.of(
            "BTCUSDT", List.of(
                    bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                    bar(t0 - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000))));

    FourHourRiseAlertService.ScanResult r = service.scan(2);

    assertThat(r.periods()).isEqualTo(2);
    assertThat(r.configuredPeriods()).isEqualTo(3);
    assertThat(r.minPeriods()).isEqualTo(2);
    assertThat(r.maxPeriods()).isEqualTo(10);
    assertThat(FourHourRiseAlertService.clampPeriods(12)).isEqualTo(10);
}
```

- [ ] **Step 3: 跑测试确认失败**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test "-Dtest=FourHourRiseAlertControllerTest,FourHourRiseAlertServiceTest"`
Expected: 编译失败（`configuredPeriods()` / 新 record 字段不存在），或运行期 NoSuchMethod。

- [ ] **Step 4: 实现服务改动**

`ScanResult` 在 `periods` 后插入 `int configuredPeriods, int minPeriods, int maxPeriods`。新增：

```java
/** 配置里的默认连涨根数（已 clamp 到合法范围）。 */
public int configuredPeriods() {
    return clampPeriods(appProperties.getFourHourAlert().getPeriods());
}
```

`scan(int periods)` 里两处 `new ScanResult(...)`、以及 `withCurrentMailStatus` 的 `new ScanResult(...)` 都补上
`configuredPeriods(), MIN_PERIODS, MAX_PERIODS`（三处在 `periods` 之后）。

- [ ] **Step 5: 实现控制器改动**

```java
public ResponseEntity<?> fourHourRise(
        @RequestParam(required = false) Integer periods,
        @RequestParam(defaultValue = "false") boolean refresh) {
    int n = FourHourRiseAlertService.clampPeriods(
            periods != null ? periods : fourHourRiseAlertService.configuredPeriods());
    ...
```

`sendMail` 同样改成 `@RequestParam(required = false) Integer periods` + 同一段回落逻辑。

- [ ] **Step 6: 修正既有测试的构造参数**

`FourHourRiseAlertControllerTest.empty(...)` 与 `FourHourRiseAlertSchedulerTest` 里的 `new ScanResult(...)` 按新签名补 3 个 int（`configured` 传 `periods`，`min` 传 2，`max` 传 10）。

- [ ] **Step 7: 跑相关测试确认通过**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test "-Dtest=FourHourRiseAlertControllerTest,FourHourRiseAlertSchedulerTest,FourHourRiseAlertServiceTest"`
Expected: 全部 PASS。

- [ ] **Step 8: 提交**

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/java/com/ba/analyzer/service/FourHourRiseAlertService.java src/main/java/com/ba/analyzer/controller/FourHourRiseAlertController.java src/test/java/com/ba/analyzer/controller/FourHourRiseAlertControllerTest.java src/test/java/com/ba/analyzer/scheduler/FourHourRiseAlertSchedulerTest.java src/test/java/com/ba/analyzer/service/FourHourRiseAlertServiceTest.java
git -C D:\ccdeskwork\ba-analysis commit -m "feat(alert): default 4h alert periods to config and expose range"
```

### Task 2: 页面跟随配置生成下拉

**Files:**
- Modify: `src/main/resources/static/js/app.js:143-156`（API）、`:222`（state）、`:984-1060`（renderFourHourRise）、`loadFourHourRise`

**Interfaces:**
- Consumes: `GET /api/market/four-hour-rise?refresh=...`（不传 `periods`）、返回字段 `periods / configuredPeriods / minPeriods / maxPeriods`。
- Produces: `state.fourHourRisePeriod` 初次进入为 `null`，拿到首份结果后等于 `r.periods`。

- [ ] **Step 1: API 只在有值时传 periods**

```js
async fourHourRise(periods, refresh) {
    const q = new URLSearchParams({ refresh: refresh ? 'true' : 'false' });
    if (periods) q.set('periods', String(periods));
    const res = await fetch(`${MARKET_BASE}/four-hour-rise?${q.toString()}`);
    if (!res.ok) throw new Error(res.status === 503 ? '扫描进行中，请稍后' : '4h rise scan failed');
    return res.json();
}
```

- [ ] **Step 2: 进入页面时清空手选值，先不传 periods**

`state.fourHourRisePeriod` 初值改为 `null`。`renderFourHourRise()` 开头加一行
`state.fourHourRisePeriod = null;`（每次进入页面回到配置默认）。

- [ ] **Step 3: 下拉由结果动态生成**

`lower`/select 初始只放 `<option value="">加载中…</option>`；新增：

```js
function applyFourHourRiseOptions(r) {
    const sel = document.getElementById('fhr-periods');
    if (!sel || !r) return;
    const min = r.minPeriods || 2;
    const max = r.maxPeriods || 10;
    let html = '';
    for (let i = min; i <= max; i++) {
        const hours = i * 4;
        html += `<option value="${i}">连续 ${i} 根 4h (${hours}小时)</option>`;
    }
    sel.innerHTML = html;
    sel.value = String(r.periods);
}
```

在 `loadFourHourRise` 成功分支里、`renderFourHourRiseTable(r)` 之前调用
`applyFourHourRiseOptions(r); state.fourHourRisePeriod = r.periods;`。

- [ ] **Step 4: 切换下拉时显式传值**

`change` 事件里：`state.fourHourRisePeriod = parseInt(sel.value, 10) || null;` 再 `loadFourHourRise(false)`。

- [ ] **Step 5: 手动发信在未选时不传参**

`sendFourHourRiseMail(state.fourHourRisePeriod)` 的 API 实现改为只有 `periods` 为真才拼查询串（与 Step 1 同款），避免 `periods=undefined`。

- [ ] **Step 6: 验证（无前端测试框架，用真实页面）**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml package -DskipTests` 后本地启动（远程库覆盖）：

```powershell
java -jar target\ba-analysis-1.0.0.jar --server.port=18080 --server.ssl.enabled=false "--spring.datasource.url=jdbc:mysql://43.155.216.33:3306/ba?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
```

打开 `http://127.0.0.1:18080/` → 「4h连涨告警」，确认：
1. 下拉为 2~10 共 9 项，默认选中配置值（当前 2）；
2. 选 6 → 查询结果的表头显示「6根4h涨幅」；
3. 离开再进入 → 回到配置默认值；
4. 点「发送告警邮件」不出 `periods=undefined` 报错。

- [ ] **Step 7: 全量测试并提交**

Run: `mvn -f D:\ccdeskwork\ba-analysis\pom.xml test`
Expected: 186 + 2 新增 = 188 tests PASS。

```bash
git -C D:\ccdeskwork\ba-analysis add src/main/resources/static/js/app.js
git -C D:\ccdeskwork\ba-analysis commit -m "feat(ui): drive 4h alert period dropdown from backend config"
```
