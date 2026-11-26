# 晶圆批次派工与开炉执行服务（fab-dispatch）

面向生产调度员、机台操作端、质量人员的派工 / 合炉 / 开炉执行后端。覆盖
**试排 → 确认 → 设备领取 → 开工回执 → 完工回执推进路由** 的完整办理边界，
并处理维护窗、质量冻结 / 炉内暂停 / 处置、人工改排、并发争抢、回执重传、
跨日等候窗口与异常待办。

**特性 3（本题新增）：局部异常下的实物拆批、载具交接扫码与合批办理。**
以晶圆全局唯一编号保存归属，批次片数始终由“当前显式成员”重算；保证每片晶圆
同一时刻只属于一个在用批次、只位于一个载具；支持“整批冻结等待”与“拆出正常片
续产”两种处置的量化对照、扫码搬运幂等、搬运一半的取消冲突与载具冻结恢复、
退回单片后的区间分裂，以及带质量 / 产品 / 工序 / 配方 / 载具容量核验的合批，
订单完成量按晶圆去重。详见文末 **第 9 节** 与 `e2e-feature3.py`。

技术栈：**Java 21 字节码 / JDK 25 实测运行、Spring Boot 3.5、Spring JDBC、PostgreSQL 14+（开发实测 18.1）、springdoc-openapi 2.8**。
纯后端 API + 一个零构建的设备模拟单页；OpenAPI 3 文档与 Swagger UI 齐备。

---

## 1. 一分钟启动

### 方式 A：Docker Compose（一键，推荐验收环境）

```bash
docker compose up --build
```

- PostgreSQL 18：容器 `fab-dispatch-db`，宿主机端口 **5433** → 容器 5432
- 应用：<http://localhost:8080>
- 首次启动自动建表（`schema.sql`，幂等）并写入虚构订单 / 路线 / 批次 / 炉管 / 设备 / 账号

> 当前开发容器内没有 docker 守护进程，因此 Compose 文件未在本容器实际构建；
> 已用下方“方式 B”对应用与 PostgreSQL 做了完整真实验证。Dockerfile 为标准
> `maven:3.9-eclipse-temurin-21` 构建 + `eclipse-temurin:21-jre` 运行的多阶段镜像。

### 方式 B：本地直接运行（本工作区的实际验证方式）

工作区已预装 JDK 25、Maven 3.9、PostgreSQL 18。默认配置连接：

```
jdbc:postgresql://127.0.0.1:5432/dispatch98   用户/密码 ccdev/ccdev
```

如库不存在，先建库（当前工作区已建好）：

```bash
PGPASSWORD=ccdev /opt/postgresql-18/bin/psql -h 127.0.0.1 -U ccdev -d ccdev \
  -c 'CREATE DATABASE dispatch98;'
```

启动（二选一）：

```bash
# 1) Maven 开发运行
/opt/maven/bin/mvn spring-boot:run

# 2) 打包后用 JDK 25 运行（已实测）
/opt/maven/bin/mvn -DskipTests package
/opt/jdk-25/bin/java -jar target/fab-dispatch-1.0.0.jar
```

也可用环境变量覆盖数据源：`FAB_DB_URL` / `FAB_DB_USER` / `FAB_DB_PASSWORD`。

启动后：

| 入口 | 地址 |
| --- | --- |
| 设备模拟控制台（同时含调度 / 质量 / 查询页签） | <http://localhost:8080/> |
| Swagger UI | <http://localhost:8080/swagger-ui/index.html> |
| OpenAPI 3 JSON | <http://localhost:8080/v3/api-docs> |

---

## 2. 测试账号

| 角色 | 账号 | 密码 | 权限边界 |
| --- | --- | --- | --- |
| 调度员甲 | `scheduler` | `scheduler123` | 试排、确认、改排、取消、维护窗 |
| 调度员乙（争抢同一炉时段用） | `scheduler2` | `scheduler123` | 同上 |
| 机台操作端 | `operator` | `operator123` | 领取、开工 / 完工回执、维护状态 |
| 质量人员 | `quality` | `quality123` | 冻结、炉内暂停、处置、**批准拆批 / 合批**、待办处理 |
| 质量人员乙（并发申请同一晶圆用） | `quality2` | `quality123` | 同质量角色 |
| 工装员（扫码搬运 / 载具交接） | `tooling` | `tooling123` | 角色仍为 `EQUIPMENT`，可扫码、载具停用 / 上架 / 交接 |
| 管理员 | `admin` | `admin123` | 全部接口 + 建炉管 / 载具等主数据 |

登录：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"scheduler","password":"scheduler123"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')
echo "$TOKEN"
```

之后请求带 `-H "Authorization: Bearer $TOKEN"`。为方便脚本 / curl，
也支持 `-H "X-Actor-No: ACT-SCHED"` 联调头；无任何登录态访问 `/api/**` 返回 401，
角色不符返回 403。

---

## 3. 题目小样例（已内置为种子数据，可直接复算）

炉管 `F-OX-25`：容量 25 片，配方 `OX20`，每炉 20 分钟。
`LOT-A`、`LOT-B` 各 10 片：

- A：就绪（前序实际结束）`2026-11-27 09:00 +08:00`，允许等候 8 分钟 → 最晚开工 **09:08**
- B：就绪 `09:06`，允许等候 14 分钟 → 最晚开工 **09:20**

### 策略一：IMMEDIATE（立即开不足满载炉）

```bash
curl -s -X POST localhost:8080/api/scheduling/trials \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"furnaceNo":"F-OX-25","lotNos":["LOT-A","LOT-B"],"mode":"IMMEDIATE",
       "asOf":"2026-11-26T08:00:00+08:00"}'
```

结果：炉 1 = A，`09:00→09:20`（剩余余量 8m）；炉 2 = B，`09:20→09:40`（余量 0m）。

### 策略二：WAIT_COMPATIBLE（最早截止内等兼容批合炉）

把 `mode` 换成 `WAIT_COMPATIBLE`：

结果：**一炉 A+B，`09:06→09:26`**，A 剩余余量 2m、B 剩余余量 14m。两种都合规。

若通过 `POST /api/master/lots` 再造一个 **09:09 才就绪** 的 B′（截止仍为 09:20），
候选合炉时刻 09:09 已超过 A 的 09:08 截止，算法不会为凑满载牺牲 A：
A 仍在 09:00 单独开，B′ 排在 09:20 第二炉。端到端脚本含该断言。

---

## 4. 调度与合炉策略（可解释，不追求唯一最优）

试排接口 `POST /api/scheduling/trials` 只计算并留痕（`schedule_trial`），不产生确认炉次。

**入炉资格（全部满足才会排入）**

1. 批次 `dispatch_status=READY`：已确认 / 在炉 / `PAUSED_HELD` / 完成 / 报废均不可再派工；
2. 无未关闭质量单、`quality_state≠FROZEN`；
3. 当前工序有配方，且炉管支持该配方（同配方才能合炉）；
4. 前序已实际完工（首工序豁免；其余必须存在 `COMPLETED` 履历）；
5. 候选开工时刻已就绪：`start ≥ prevActualEndAt`；
6. 不突破最晚实际开工：`start ≤ prevActualEndAt + waitLimitMinutes`；
7. 单批不超炉容、合炉总片数不超容量；
8. 与炉管已确认 / 已领取 / 运行中炉次及 `SCHEDULED/IN_PROGRESS` 维护窗不重叠。

**算法**：每轮取截止最早的批次为锚（EDF），在兼容炉管上求可行开炉点：

- `IMMEDIATE`：炉管 + 锚批次最早可行时刻即开，按截止升序贪心装炉、小批填充余容；
- `WAIT_COMPATIBLE`：把每个兼容批次的就绪时刻作为候选开炉点（超过锚截止的等待点丢弃），
  选择装载晶圆数最多（并列比批数、再比最早时刻）的方案。

每个建议炉次输出：炉管 / 配方 / 计划起止 / 利用率 / 每批就绪、截止、
**已消耗等待分钟数与开工后剩余等待余量 `waitMarginMinutes`**，以及中文 `rationale`
解释锚定、候选比较与余量。排不进的批次进入 `unscheduled`，原因码包括
`QUALITY_FROZEN`、`LOT_PAUSED_IN_FURNACE`、`LOT_ALREADY_CONFIRMED`、
`PREDECESSOR_NOT_DONE`、`RECIPE_UNSUPPORTED`、`LOT_EXCEEDS_CAPACITY`、
`MAINTENANCE_CONFLICT`、`MISSED_DEADLINE`、`OUTSIDE_HORIZON` 等。

---

## 5. 状态机与关键一致性设计

### 批次两条独立状态轴

- 派工状态 `dispatch_status`：
  `READY → CONFIRMED → IN_RUN →（完工推进后 READY 进入下一工序）/ COMPLETED`；
  运行中质量暂停：`IN_RUN → PAUSED_HELD`，处置放行后回 `IN_RUN`，
  返工 / 报废在完工回执时落 `READY(同工序返工)` / `SCRAPPED`。
- 质量状态 `quality_state` + `quality_hold` 单：`OK ↔ FROZEN`，
  与派工状态互不覆盖。

### 炉次状态

`CONFIRMED → CLAIMED → RUNNING → COMPLETED`；
异常 / 人工分支：`RESCHEDULED`（旧炉，指向新炉）、`CANCELLED`、`INVALIDATED`
（资格变化后旧指令被开工复核拒绝）。

### 并发安全（已用真并发验证）

- 确认时统一 **先按 id 排序锁全部批次行，再按 id 排序锁全部炉管行**，避免死锁；
  后到事务在锁释放后读到新状态：批次已是 `CONFIRMED` → `LOT_DOUBLE_BOOKED`，
  同时段炉次已存在 → `FURNACE_SLOT_CONFLICT`；
- 数据库再加底层兜底：`furnace_run_lot` 上的**部分唯一索引**
  `WHERE binding_active`，从存储层杜绝一个批次同时有两个有效炉次绑定；
- 炉管时段重叠在炉管行锁内做区间校验（当前 PG 发行版无 `btree_gist`，
  故未使用排他约束；行锁 + 校验已足够并经过双线程 Barrier 并发实测）；
- 冲突时异常待办通过 `REQUIRES_NEW` 独立事务提交，外层确认回滚不影响留痕。

### “确认 ≠ 开工”“无完工回执不释放设备”

- 确认只生成 `CONFIRMED` 炉次，不写实际开工时间；
- 领取时若该炉管存在其它 `CLAIMED/RUNNING` 炉次，直接 `FURNACE_STILL_OCCUPIED`
  （即使计划结束时间已过，也不会按时间自动腾设备）；
- 占用接口以 `occupiedNow` + `currentRunNo` 表达真实占用；
  只有完工回执成功才把绑定 `binding_active=false` 并释放。

### 回执幂等

`furnace_run.start_receipt_no` / `complete_receipt_no` 为唯一列。
相同回执号重传返回 `200 {duplicate:true,...}` 与首次结果，不重复推进履历 / 路由；
同号用于它炉返回 `RECEIPT_NO_CONFLICT`；异号重复开工 / 完工返回 `409`。

### 确认到开工之间的资格漂移

确认时对“炉管 `qual_version` + 各批 `qual_version/open_hold_count/quality_state`”
计算 SHA-256 `qual_token`。新增 / 变更维护窗、质量冻结 / 暂停 / 处置都会提升对应版本。
开工时先做显式资格校验（给出 `QUALITY_CHANGED` / `MAINTENANCE_CHANGED` 精确原因），
再比对指纹：即使异常已恢复，只要确认后资格发生过变化，也返回 `STALE_INSTRUCTION`，
旧炉次置 `INVALIDATED`、批次释放为 `READY`、写异常待办，必须重新试排确认。

### 履历与返工

批次每次进入工序都新插一行 `lot_history` 并取得独立 `historyNo`。
正常完工推进到下一工序并产生下一行 `ENTERED`；质量结论为 `REWORK` 时不推进 seq，
而是为**同一工序**新建 `attempt_no+1、rework=true` 的履历行——
因此工艺路线中 seq10 与 seq30 即使都叫“氧化”，或同名返工再次进入，
都是不同 `historyNo`，不会被当成原工序的重复回执。

---

## 6. 主要接口速览

| 域 | 方法与路径 | 角色 |
| --- | --- | --- |
| 认证 | `POST /api/auth/login`、`POST /api/auth/logout` | 公开 / 登录 |
| 主数据 | `GET /api/master/furnaces`、`/recipes`、`/equipments` | 登录 |
| | `POST /api/master/orders`、`POST /api/master/lots` | SCHEDULER/ADMIN |
| | `POST /api/master/furnaces` | ADMIN |
| 调度 | `POST /api/scheduling/trials` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/trials/{trialNo}` | 登录 |
| | `POST /api/scheduling/confirmations` | SCHEDULER/ADMIN |
| | `POST /api/scheduling/runs/{runNo}/reschedule`、`/cancel` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/runs`、`/runs/{runNo}` | 登录 |
| 设备 | `POST /api/equipment/runs/{runNo}/claim` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/start` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/complete` | EQUIPMENT/ADMIN |
| 质量 | `POST /api/quality/lots/{lotNo}/freeze`、`.../pause` | QUALITY/ADMIN |
| | `POST /api/quality/holds/{holdNo}/disposition`、`GET /api/quality/holds` | QUALITY/ADMIN / 登录 |
| 维护 | `GET/POST /api/maintenances`、`POST /api/maintenances/{maintNo}/status` | 登录 / 调度 |
| 查询 | `GET /api/lots`、`/api/lots/{lotNo}`、`/api/lots/{lotNo}/history` | 登录 |
| | `GET /api/orders`、`/api/orders/{orderNo}/progress` | 登录 |
| | `GET /api/furnaces/occupancy`、`/api/furnaces/{furnaceNo}/occupancy` | 登录 |
| | `GET /api/todos?status=OPEN|RESOLVED|ALL`、`POST /api/todos/{todoNo}/resolve` | 登录 |
| | `GET /api/dashboard` | 登录 |

请求 / 响应均为 JSON，时间字段使用 ISO-8601 带偏移格式（如 `2026-11-27T23:50:00+08:00`），
跨日窗口按真实时刻计算。

---

## 7. 本地验证方式与真实验证结论

### 一键端到端脚本（64 个断言）

先按“方式 B”启动服务，然后：

```bash
python3 e2e-verify.py                 # 默认 http://127.0.0.1:8080
# FAB_BASE=http://其它主机:8080 python3 e2e-verify.py
```

脚本仅用 Python 标准库，可重复执行（每次用时间戳后缀创建独占的新炉管 / 批次）。
它用双线程 Barrier 制造真并发，并核对 HTTP 状态、错误码、数据库状态与各查询接口。

最近一次实际执行（对 `target/fab-dispatch-1.0.0.jar`，JDK 25.0.1，PostgreSQL 18.1）：

```
断言通过 64，失败 0
ALL E2E CHECKS PASSED        # 进程退出码 0
```

### 特性 3 端到端脚本（拆批 / 载具 / 合批，70~77 个断言）

```bash
python3 e2e-feature3.py             # 默认 http://127.0.0.1:8080
# 或 ./verify.sh 会先跑基础 64 项，再跑特性 3 全套
```

脚本同样只用标准库、可重复执行（时间戳后缀自建订单 / 批次 / 载具 / 炉管），
并对内置种子 `LOT-SPLIT-24` 做只读对照。最近一次实际执行（最终
`target/fab-dispatch-1.0.0.jar`，JDK 25.0.1，PostgreSQL 18.1，全新 `dispatch98` 库）：

```
断言通过 77，失败 0     # 并发“扫码 vs 取消”走到“扫码先赢”分支（校验项更多）
ALL FEATURE-3 CHECKS PASSED
断言通过 70，失败 0     # 重跑走到“取消先赢”分支（另一合法交错，子断言较少）
ALL FEATURE-3 CHECKS PASSED
```

两种并发交错都已在多次重复执行中分别观察到且全部通过；同一次验收只会随机走到
其中一种，因此通过断言总数可能是 **77（扫码先提交）或 70（取消先提交）**，均为 0 失败。
同一最终构件上 `e2e-verify.py` 仍为 **64 / 0**，无回归。详见第 9 节。

实际观察到的关键证据（单号每次运行变化）：

- `IMMEDIATE => A 09:00~09:20(margin8), B 09:20~09:40(margin0)，两炉`
- `WAIT_COMPATIBLE => A+B 09:06~09:26 同炉，margin A=2 B=14，一炉`
- `迟到 B(09:09) 场景：A 仍 09:00 单独开，未突破 09:08 截止`
- `争抢结果：炉次 RUN… 确认成功，另一调度收到 409 FURNACE_SLOT_CONFLICT，待办已生成`
- `批次 L-DBL-… 仅绑定一台炉；并发与串行二次装炉均被 LOT_DOUBLE_BOOKED 拒绝`
- `开工回执重传幂等；无完工回执时即使过了计划结束时刻仍 occupiedNow，下一炉 claim 被拒`
- `暂停批 L-L5-… 保留炉内、不可再派工；REWORK 后生成新履历 HIS…`
- `订单 MO-E2E-… 全工序完成，进度 100%；履历 3 行，每步独立 historyNo`
- `试排后维护 -> 确认 MAINTENANCE_CONFLICT；确认后维护 -> 开工拒绝、RUN… INVALIDATED`
- `跨日窗口计算/确认/回读正确；等不到的兼容批不会突破最早截止`

脚本覆盖的核对面：

1. 未登录 401、跨角色 403、五个测试账号登录；
2. A/B 小样例两种策略的起止、组成、等待余量，以及 B 迟到反例；
3. 两位调度 Barrier 并发确认同一炉时段：恰一成一 409 + 占用只有一炉 + 待办；
4. 同一批次 Barrier 并发装两炉：恰一成一 `LOT_DOUBLE_BOOKED`，再串行试仍 409；
5. 开工回执首传 / 重传 `duplicate=true` / 异号 409，履历回执仅一行；
6. 上一炉 RUNNING 且无完工回执时，下一炉 claim 409、`occupiedNow=true`；完工后释放、重传完工幂等；
7. 炉内暂停 → `PAUSED_HELD` 且不在 READY 列表 → 未处置完工 409 → REWORK 处置 → 完工产生同 seq 新返工履历；
8. 三工序订单（seq10/30 同名“氧化”）三次炉次流转，订单 `COMPLETED`、`progressPct=100`、独立 historyNo；
9. 维护在试排后新增：确认 `MAINTENANCE_CONFLICT`；确认后再新增：开工 `MAINTENANCE_CHANGED/STALE_INSTRUCTION`、炉次 `INVALIDATED`、批次回 READY、待办；
10. 跨日 23:50 / 23:58 就绪场景：23:58 合炉、次日 00:18 结束、余量 22/40，可凭 `trialNo` 整份确认并正确回读；另一组反例验证不会为等 00:09 的批突破 00:08 截止；
11. `/v3/api-docs` 返回 3.x、Swagger UI 200；五类关键异常待办均有留痕。

此外还手工实测了脚本未展开的路径：人工改排（旧炉 `RESCHEDULED` → 新炉 `CONFIRMED` + `reschedule_record`）、
取消释放批次、冻结批次确认被 `QUALITY_FROZEN_BLOCK` 拒绝、处置 `RELEASE` 后可重新确认、
维护单状态流转，均符合预期。

### 手工验证建议顺序（Swagger 或模拟页）

1. 用 `scheduler/scheduler123` 登录 → `POST /api/scheduling/trials` 试排 LOT-A/LOT-B；
2. `POST /api/scheduling/confirmations` 传 `{"trialNo":"TRL…"}` 确认；
3. 用 `operator/operator123` 登录 → 页面“设备模拟端”依次 **领取 → 开工 → 重传开工 → 完工 → 重传完工**；
4. 加工中可换 `quality/quality123` 对批次 **暂停 → REWORK 处置**，再回设备端完工；
5. 调度页可试 **改排 / 取消**；质量页可冻结；调度 / 管理员可建维护窗后再试开工旧指令；
6. “占用/履历/进度/待办”页签核对 `occupiedNow`、`lot_history.historyNo`、订单进度与异常待办。

---

## 8. 目录结构

```
.
├── pom.xml
├── Dockerfile / docker-compose.yml / settings-docker.xml
├── e2e-verify.py                 # 基础 64 断言端到端验证（零三方依赖）
├── e2e-feature3.py               # 特性3：拆批/载具/合批 70~77 断言（零三方依赖）
└── src/main/
    ├── resources/
    │   ├── application.yml
    │   ├── schema.sql            # 全部表/序列/部分唯一索引（幂等）
    │   └── static/index.html     # 零构建设备模拟控制台
    └── java/com/example/fabdispatch/
        ├── FabDispatchApplication.java
        ├── common/               # 异常、全局处理、Actor、鉴权注解、Ids、Times
        ├── auth/                 # 登录/Token/拦截器
        ├── data/                 # DAO、行锁、炉次视图、Views
        ├── domain/               # Lot/Furnace/Recipe/RouteStep
        ├── masterdata/           # 订单/路线/批次/炉管/配方/设备接口
        ├── seed/DataSeeder.java  # 虚构数据
        ├── scheduling/           # 合炉规划器、试排/确认/改排/取消
        ├── execution/            # 领取/开工/完工回执与路由推进
        ├── quality/              # 冻结/暂停/处置
        ├── maintenance/          # 维护窗
        ├── todo/                 # 异常待办
        ├── material/             # 特性3：晶圆身份/显式成员/载具/拆批/合批
        └── query/                # 履历/订单进度(含晶圆去重)/占用/看板
```

---

## 9. 特性 3：实物拆批、载具交接与合批（本题交付）

局部质量异常时，质量员要在“整批冻结等待复检”与“把确认正常的晶圆拆成新批先续产”
之间做决定。本服务把**实物动作**（逐片扫码搬运、载具交接）与**系统归属**严格绑定：
只有实物搬运经工装扫码确认，成员关系与真实载具位置才在同一事务里改变，新批也才
从 `PENDING_SPLIT` 变为可派工 / 可领取下一工序的 `READY`。

### 9.1 成员存储：显式逐晶圆关系（本题选定的一种实现）

- `wafer`：每片晶圆一行，`wafer_no` 全局唯一；`(root_lot_id, seq_no)` 唯一，
  `seq_no` 是该片在**根批次内的稳定序号**（样例 1..24），拆 / 合 / 退回都不变。
  `current_carrier_id` 为单列 → 每片**至多在一个载具**。
- `lot_member`：**当前归属**的显式关系，每片晶圆恰好一行，`UNIQUE(wafer_id)`
  从存储层保证一片**同一时刻只属于一个在用批次**；拆 / 退 / 合都是 `UPDATE lot_member
  SET lot_id=? WHERE wafer_id=?` 重挂这一行，因此任意两批交集恒为空。
- `lot.wafer_count` **不再被信任为输入**：每次变动后执行
  `wafer_count := count(lot_member WHERE lot_id=?)` 重算；批次详情同时返回
  `memberCount / membershipRelationCount`（显式关系行数）。
- **区间只是派生压缩视图，不是存储真相**：`GET /api/lots/{lotNo}/segments`
  按 `root_lot_no + 连续 seq_no` 归并出 `[from,to]`。分段键含根批次，跨来源批
  即使序号相邻 / 相同也绝不误并。区间不压缩任何逐片搬运证据——
  `wafer_journey_event` 为每片追加 `CREATED/LOADED/SPLIT_REQUESTED/SPLIT_APPROVED/
  SPLIT_MOVED/WAFER_RETURNED/MERGED/CARRIER_TRANSFER` 证据，可用
  `GET /api/wafers/{waferNo}/path` 查询某片完整路径。

题目序号示例（端到端脚本逐项断言）：

```
初始 24 片：            ranges=[[1,24]]                 segmentCount=1, 关系 24
拆出 1..18 后：         子批 [[1,18]] (18) / 父批 [[19,24]] (6)
第 7 片检测退回后：     出批 [[1,6],[8,18]] (17, 两段) / 父批 [[7,7],[19,24]] (7)
之后 18+6 合批：        目的批恢复 [[1,24]] (24, 一段)
```

### 9.2 样例与“整批等待 vs 拆批”量化对照

启动后已内置只读样例：批次 **`LOT-SPLIT-24`**（24 片 `WF-SPLIT-01..24`，序号 1..24，
整批 `FROZEN`）、原载具 **`CAR-SPLIT-SRC`**（装 24 片）、空载具
**`CAR-SPLIT-NEW-25`**（容量 25）。

| 处置 | 可续产片数 | 占用载具 | 代价 / 收益 |
| --- | ---: | ---: | --- |
| 整批冻结等待复检 | **0** | **1**（原载具） | 工序一致、无需额外载具 / 独立履历 / 合批核验，但 18 片正常晶圆一起等待 |
| 拆出 1..18，扫码搬入空 25 容量载具 | **18** | **2**（原载具 6 + 新载具 18） | 提前释放 18 片产能，但需额外载具、子批独立履历、日后合批核验 |

```bash
# 对照分析（不写库）
curl -s "localhost:8080/api/lots/LOT-SPLIT-24/split-options?normalCount=18&targetCarrierNo=CAR-SPLIT-NEW-25" \
  -H "Authorization: Bearer $QA"
# wholeLotWaitOption.continuableWafers=0 carriersUsed=1
# splitOption.continuableWafersAfterMoveConfirmed=18 carriersUsed=2
```

### 9.3 推荐办理顺序（Swagger 中 tag「10/11/12」）

```bash
QA=$(... login quality/quality123 ...);  OP=$(... login operator/operator123 ...)

# 1) 必须先保持质量冻结（沿用既有质量接口）
curl -X POST localhost:8080/api/quality/lots/L24/freeze -H "Authorization: Bearer $QA" \
  -H 'Content-Type: application/json' -d '{"reason":"局部异常，18 片正常 / 6 片待复检"}'

# 2) 质量员划定可拆成员并批准去向（POST /api/splits 默认“划定+批准”；
#    POST /api/split-applications 默认仅 REQUESTED，需再 .../approve）
curl -X POST localhost:8080/api/splits -H "Authorization: Bearer $QA" \
  -H 'Content-Type: application/json' -d '{
    "parentLotNo":"L24","waferSeqs":[1,2,"...",18],
    "newLotNo":"L24-GOOD","targetCarrierNo":"CAR-NEW-25"}'

# 3) 批准后、搬运前：子批 PENDING_SPLIT / memberCount=0 / producible=false，
#    父批 FROZEN / producible=false —— 不会“两批同时可生产”。
# 4) 工装员逐片扫码确认实物搬运；不传 wafer 标识且 body 为 {} 表示扫完所有剩余片
curl -X POST localhost:8080/api/splits/SPL..../scan -H "Authorization: Bearer $OP" \
  -H 'Content-Type: application/json' -d '{"waferNo":"WF-...-01","scanNo":"SCAN-1"}'
# 全部 confirmed 后 split=COMPLETED，子批转 READY，才能试排/确认/领取下一工序。
```

主要接口（均在 `/api/**` 鉴权内；ADMIN 全放行。另提供 `/api/quality/...`、
`/api/material/...`、`/api/lot-merges`、`/api/lots/{lotNo}/split(s)`、
`/api/lots/merge(s)` 等常见路径别名，请求字段也兼容 `waferNos/waferSeqs/members`、
`newLotNo/childLotNo/targetLotNo`、`targetCarrierNo/destinationCarrierNo/toCarrierNo` 等命名）：

| 域 | 方法与主路径 | 角色 |
| --- | --- | --- |
| 载具 | `POST /api/carriers`、`GET /api/carriers[/{no}]` | 建：ADMIN/SCHEDULER/EQUIPMENT |
| | `POST /api/carriers/{no}/load`、`.../disable|enable|freeze|unfreeze` | EQUIPMENT/ADMIN |
| | `POST /api/carriers/transfer`（只交接载具、不改批次归属） | EQUIPMENT/ADMIN |
| 晶圆 / 成员 | `GET /api/wafers/{waferNo}`、`/api/wafers/{waferNo}/path` | 登录 |
| | `GET /api/lots/{lotNo}/members`、`.../wafers`、`.../segments` | 登录 |
| | `GET /api/material/conservation`、`/api/material/intersection?lotNos=A,B` | 登录 |
| 拆批 | `POST /api/splits`、`GET /api/splits[/{no}]`、`GET /api/lots/{lotNo}/splits` | 写：QUALITY/ADMIN |
| | `POST /api/splits/{no}/approve` | QUALITY/ADMIN |
| | `POST /api/splits/{no}/scan`（支持单片 / `waferSeqs:[...]` 批量 / `{}` 全部） | EQUIPMENT/ADMIN |
| | `POST /api/splits/{no}/cancel`、`.../recover` | cancel：QUALITY/SCHEDULER/ADMIN；recover：+EQUIPMENT |
| | `POST /api/splits/{no}/return-wafer` | EQUIPMENT/QUALITY/ADMIN |
| 合批 | `POST /api/merges/preview`、`GET /api/merges/eligibility` | 登录 |
| | `POST /api/merges`（合格即执行；`pending:true` 建 PENDING 再 `.../confirm`） | QUALITY/SCHEDULER/ADMIN |
| | `POST /api/merges/{no}/confirm|execute|approve|complete` | QUALITY/SCHEDULER/ADMIN |
| 订单 | `GET /api/orders/{orderNo}/progress` 新增 `completedWafers` 等晶圆去重字段 | 登录 |

### 9.4 扫码幂等、取消 / 搬运竞争、中途停用与退回

- **重复扫码不重复计片**：相同 `scanNo` 重传返回 `duplicate:true`；同一片换一个码
  再扫返回 `duplicate:true, reason=WAFER_ALREADY_SCANNED`，`confirmedCount` 不变。
- **两人申请同一晶圆**：创建拆批先 `SELECT ... FOR UPDATE` 锁父批行，再查
  `split_item.reservation_active` 占用；另有**部分唯一索引**
  `uq_split_item_active_wafer ON split_item(wafer_id) WHERE reservation_active`
  兜底。Barrier 并发实测恰一成一 `409 WAFER_ALREADY_IN_SPLIT`。
- **取消只能作用于“零片已搬”**：`confirmed_count=0` 才置 `CANCELLED` 并释放计划占用；
  只要有片已确认，返回 `409 SPLIT_PARTIALLY_MOVED`，同时（`noRollbackFor=ApiException`
  保证落库）把拆批置 `PARTIALLY_MOVED + carriers_frozen=true`、**冻结来源 / 目的载具**、
  固化已确认成员并写异常待办——不假装全部回位。随后可 `.../recover` 解冻载具继续扫完，
  或逐片 `.../return-wafer` 退回。
- **取消 × 扫码并发**：两事务在 `split_application` 行锁上串行，只有两种合法交错，
  端到端脚本都已分别跑到并断言守恒：取消先赢 → `CANCELLED/0` 且扫码收 `SPLIT_CANCELLED`；
  扫码先赢 → 恰搬 1 片、取消收 `SPLIT_PARTIALLY_MOVED`、两载具冻结、冻结期扫码收
  `SPLIT_CARRIERS_FROZEN`，`recover` 后扫完为 `COMPLETED/2`。
- **载具中途停用**：`.../disable` 后再扫码得到 `409 CARRIER_DISABLED`，失败扫码在任何
  写入前拦截，成员 / 位置 / 计数不变；`.../enable` 后可继续扫完。
- **单片检测退回**：`return-wafer` 必须同时给 `fromCarrierNo`（须等于晶圆当前真实载具）
  与 `toCarrierNo`（启用、容量足）；任一不符给 `CARRIER_CONFIRMATION_REQUIRED` /
  `SOURCE_CARRIER_MISMATCH` / `CARRIER_CAPACITY_EXCEEDED` 且**不改归属**；双确认通过后
  才把该行重挂回父批并改真实载具。

### 9.5 合批合格性、工序差异拦截与订单去重产量

`POST /api/merges/preview`（或 `GET /api/merges/eligibility?lotNos=A,B&carrierNo=C`）
逐项核对并返回 `eligible + reasonCodes + checks`，全部满足才可执行：

1. 所有批 / 成员无质量冻结：批 `quality_state≠FROZEN`、无 `OPEN quality_hold`、
   无片级 `FROZEN`（否则 `MERGE_QUALITY_FROZEN`）；
2. 产品相同（`MERGE_PRODUCT_MISMATCH`）；
3. **当前工序 `current_step_seq` 相同**（`MERGE_STEP_MISMATCH` /
   `MERGE_PROCESS_DIVERGED`）——18 片已走完氧化到 seq20、6 片还在 seq10 时，
   **即使同一祖先也不得直接合批**；待 6 片也走完该工序、双方同处 seq20 才放行；
4. 当前工序允许配方一致（`MERGE_RECIPE_MISMATCH` / `MERGE_ALLOWED_RECIPE_MISMATCH`）；
5. 各批为 `READY` 且无在炉有效绑定（`MERGE_LOT_NOT_READY`）；
6. 目的载具启用 / 未冻结，且投影占用
   `载具现占用 − 合批晶圆已在该载具的片数 + 合批总片数 ≤ capacity`
   （`MERGE_CARRIER_CAPACITY_EXCEEDED` / `DEST_CARRIER_CAPACITY_EXCEEDED`）。

执行时所有成员重挂到目的批（可传已存在的 `destinationLotNo`，或给新号自动建继承
订单 / 路线 / 工序的目的批；都不传则取成员最多的来源批为 survivor），来源批置
`MERGED`（成员 0、行政终结，订单完成判定将其视同终态），并为**每一片**（含本就在
目的批的 survivor 成员）写 `MERGED` 路径证据。

**订单完成量按晶圆去重**：批次走完末工序时，为其当前每位成员向
`order_wafer_completion(order_id, wafer_id)` 写 `ON CONFLICT DO NOTHING`，唯一约束
`UNIQUE(order_id, wafer_id)` 保证一片在同一订单只计一次完工；拆批 / 合批产生的祖先批
数量不会放大产量。`GET /api/orders/{orderNo}/progress` 因此给出
`completedWafers = completedWaferQty = completedWaferCount = completedQuantity =
outputWafers` 与 `distinctWafers`、`waferBasedProgressPct`。样例中 24 片历经
“父→18 子 + 6 父→合回 24”，末工序完工后 `completedWafers=24`、`...Pct=100`，
而订单下有 2 条批次记录——产量按 24 片而非按批数倍增。

### 9.6 实际验证结论（本题）

`e2e-feature3.py`（仅标准库、可重复执行）在最终构件上实测通过，覆盖：
401/403 与新账号；种子 24/18/6 只读对照；自建 24 片全流程；申请阶段不可双生产；
单片 + 两种重复扫码幂等；18 片区间 / 载具 / 交集 / 守恒；质量冻结合批拦截；
18 片推进后的工序差异拦截与绕过预览直接合批 409；6 片追平后合批成功、区间恢复
`[1,24]`、来源批 `MERGED/0`、载具 24/25；订单晶圆去重 24；第 7 片退回的
`[[1,6],[8,18]]=17` 与载具双确认；两人 Barrier 并发申请同一晶圆；两阶段申请 /
未批准禁扫 / 零搬运取消；取消×扫码两种交错 + 半搬冻结 + recover；载具中途停用；
晶圆路径事件；OpenAPI 新路径。

```
python3 e2e-feature3.py
# 多次运行：扫码先赢分支 断言通过 77，失败 0；取消先赢分支 断言通过 70，失败 0
```

并发分支导致断言总数在 70 / 77 间变化属预期（两种合法交错的子检查数量不同），
失败数始终为 0。同一最终构件上基础套件 `python3 e2e-verify.py` 实测
**断言通过 64，失败 0**，无回归。
