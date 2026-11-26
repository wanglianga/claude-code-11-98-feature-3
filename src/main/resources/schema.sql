-- ============================================================================
-- 晶圆批次派工与开炉执行服务 - PostgreSQL 14+ schema
-- 所有时间列使用 timestamptz，接口一律 ISO-8601（可带偏移，支持跨日窗口）。
-- 并发安全不依赖 btree_gist（部分发行版未附带），而由：
--   1) furnace / lot 行级 SELECT ... FOR UPDATE
--   2) 事务内时间区间重叠校验
--   3) 活跃批次绑定的部分唯一索引
-- 共同保证。
-- ============================================================================

-- 业务单号统一序列（前缀在应用层拼接）
CREATE SEQUENCE IF NOT EXISTS biz_no_seq START 1000;

-- ----------------------------------------------------------------------------
-- 账号 / 会话（轻量 Token，角色：SCHEDULER / EQUIPMENT / QUALITY / ADMIN）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS app_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    display_name  VARCHAR(128) NOT NULL,
    role          VARCHAR(32)  NOT NULL,
    actor_no      VARCHAR(64)  NOT NULL UNIQUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS user_session (
    token        VARCHAR(128) PRIMARY KEY,
    username     VARCHAR(64) NOT NULL,
    display_name VARCHAR(128),
    role         VARCHAR(32) NOT NULL,
    actor_no     VARCHAR(64) NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_session_expires ON user_session (expires_at);

-- ----------------------------------------------------------------------------
-- 配方 / 炉管 / 炉管支持配方 / 设备
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS recipe (
    id               BIGSERIAL PRIMARY KEY,
    recipe_code      VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    duration_minutes INTEGER      NOT NULL CHECK (duration_minutes > 0),
    description      VARCHAR(500),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace (
    id               BIGSERIAL PRIMARY KEY,
    furnace_no       VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    capacity_wafers  INTEGER      NOT NULL CHECK (capacity_wafers > 0),
    enabled          BOOLEAN      NOT NULL DEFAULT TRUE,
    -- 资格版本：维护窗等“炉管侧资格”每次变化 +1，用于旧确认指令失效判定
    qual_version     BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace_recipe (
    furnace_id BIGINT NOT NULL REFERENCES furnace (id),
    recipe_id  BIGINT NOT NULL REFERENCES recipe (id),
    PRIMARY KEY (furnace_id, recipe_id)
);

CREATE TABLE IF NOT EXISTS equipment (
    id           BIGSERIAL PRIMARY KEY,
    equipment_no VARCHAR(64)  NOT NULL UNIQUE,
    name         VARCHAR(128) NOT NULL,
    furnace_id   BIGINT       REFERENCES furnace (id),
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 生产订单 / 工艺路线 / 工序
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS production_order (
    id           BIGSERIAL PRIMARY KEY,
    order_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64)  NOT NULL,
    product_name VARCHAR(255),
    total_wafers INTEGER      NOT NULL DEFAULT 0,
    -- RELEASED / IN_PROGRESS / COMPLETED
    status       VARCHAR(24)  NOT NULL DEFAULT 'RELEASED',
    due_at       TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS route (
    id           BIGSERIAL PRIMARY KEY,
    route_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64),
    name         VARCHAR(255) NOT NULL,
    version      INTEGER      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS route_step (
    id                   BIGSERIAL PRIMARY KEY,
    route_id             BIGINT       NOT NULL REFERENCES route (id),
    seq                  INTEGER      NOT NULL,
    step_code            VARCHAR(64)  NOT NULL,
    step_name            VARCHAR(128) NOT NULL,
    -- 该工序要求的炉管配方；派工合炉以相同配方为前提
    required_recipe_code VARCHAR(64),
    -- 从上工序实际结束到本工序最晚实际开工允许的等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL DEFAULT 1440,
    UNIQUE (route_id, seq)
);

-- ----------------------------------------------------------------------------
-- 批次（晶圆批 / Lot）
--   prev_actual_end_at + wait_limit_minutes => 当前工序最晚实际开工时刻
--   dispatch_status 与 quality_state 是两条互相独立的状态轴
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot (
    id                   BIGSERIAL PRIMARY KEY,
    lot_no               VARCHAR(64)  NOT NULL UNIQUE,
    order_id             BIGINT       REFERENCES production_order (id),
    route_id             BIGINT       REFERENCES route (id),
    wafer_count          INTEGER      NOT NULL CHECK (wafer_count > 0),
    current_step_seq     INTEGER      NOT NULL,
    -- 前序实际结束时刻；首工序取就绪/释放时刻
    prev_actual_end_at   TIMESTAMPTZ  NOT NULL,
    -- 当前工序允许等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL,
    -- READY / CONFIRMED / IN_RUN / PAUSED_HELD / COMPLETED / SCRAPPED
    dispatch_status      VARCHAR(24)  NOT NULL DEFAULT 'READY',
    -- OK / FROZEN（质量冻结是独立状态，不覆盖派工状态）
    quality_state        VARCHAR(16)  NOT NULL DEFAULT 'OK',
    qual_version         BIGINT       NOT NULL DEFAULT 0,
    open_hold_count      INTEGER      NOT NULL DEFAULT 0,
    rework_count         INTEGER      NOT NULL DEFAULT 0,
    completed_at         TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_dispatch_status ON lot (dispatch_status);
CREATE INDEX IF NOT EXISTS idx_lot_order ON lot (order_id);

-- ----------------------------------------------------------------------------
-- 批次工序履历：每次“进入工序”（含同名返工）都新建一行，history_no 独立
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot_history (
    id                  BIGSERIAL PRIMARY KEY,
    history_no          VARCHAR(40)  NOT NULL UNIQUE,
    lot_id              BIGINT       NOT NULL REFERENCES lot (id),
    attempt_no          INTEGER      NOT NULL DEFAULT 1,
    step_seq            INTEGER      NOT NULL,
    step_code           VARCHAR(64),
    step_name           VARCHAR(128) NOT NULL,
    rework              BOOLEAN      NOT NULL DEFAULT FALSE,
    -- ENTERED / IN_PROCESS / COMPLETED
    status              VARCHAR(24)  NOT NULL,
    furnace_run_no      VARCHAR(64),
    planned_start_at    TIMESTAMPTZ,
    actual_start_at     TIMESTAMPTZ,
    actual_end_at       TIMESTAMPTZ,
    start_receipt_no    VARCHAR(80),
    complete_receipt_no VARCHAR(80),
    result_note         VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_history_lot ON lot_history (lot_id, id);

-- ----------------------------------------------------------------------------
-- 炉次（Furnace Run）：一次确认/执行的一炉
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run (
    id                   BIGSERIAL PRIMARY KEY,
    run_no               VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id           BIGINT       NOT NULL REFERENCES furnace (id),
    recipe_code          VARCHAR(64)  NOT NULL,
    planned_start        TIMESTAMPTZ  NOT NULL,
    planned_end          TIMESTAMPTZ  NOT NULL,
    actual_start         TIMESTAMPTZ,
    actual_end           TIMESTAMPTZ,
    -- CONFIRMED / CLAIMED / RUNNING / COMPLETED / CANCELLED / RESCHEDULED / INVALIDATED
    status               VARCHAR(24)  NOT NULL,
    -- IMMEDIATE / WAIT_COMPATIBLE / MANUAL
    strategy             VARCHAR(32),
    scheduler_actor_no   VARCHAR(64),
    scheduler_name       VARCHAR(128),
    confirmed_at         TIMESTAMPTZ,
    equipment_id         BIGINT       REFERENCES equipment (id),
    equipment_no         VARCHAR(64),
    claimed_by           VARCHAR(128),
    claimed_at           TIMESTAMPTZ,
    started_by           VARCHAR(128),
    start_receipt_no     VARCHAR(80)  UNIQUE,
    started_at           TIMESTAMPTZ,
    completed_by         VARCHAR(128),
    complete_receipt_no  VARCHAR(80)  UNIQUE,
    completed_at         TIMESTAMPTZ,
    -- 确认时刻的资格指纹；开工前任一资格变化 => 指纹不符 => 拒绝旧指令
    qual_token           VARCHAR(128),
    replaced_by_run_no   VARCHAR(64),
    invalid_reason       VARCHAR(1000),
    note                 VARCHAR(500),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version              BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_run_furnace ON furnace_run (furnace_id, planned_start);
CREATE INDEX IF NOT EXISTS idx_run_status ON furnace_run (status);

-- ----------------------------------------------------------------------------
-- 炉次-批次组成
-- binding_active=TRUE 表示该批次仍被这一炉占用（已确认/在炉/暂停在炉）。
-- 部分唯一索引从数据库层杜绝“一个批次同时装进两炉”。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run_lot (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             BIGINT       NOT NULL REFERENCES furnace_run (id),
    lot_id             BIGINT       NOT NULL REFERENCES lot (id),
    wafer_count        INTEGER      NOT NULL,
    lot_deadline       TIMESTAMPTZ  NOT NULL,
    -- 相对计划开工还剩多少等候余量（分钟，deadline - planned_start）
    wait_margin_minutes BIGINT      NOT NULL,
    -- BOUND / PROCESSING / PAUSED_HELD / COMPLETED / RELEASED
    status             VARCHAR(24)  NOT NULL,
    -- 质量处置决定：RELEASE / CONCESSION / REWORK / SCRAP
    disposition        VARCHAR(24),
    binding_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    UNIQUE (run_id, lot_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_active_lot_binding
    ON furnace_run_lot (lot_id) WHERE binding_active;
CREATE INDEX IF NOT EXISTS idx_run_lot_lot ON furnace_run_lot (lot_id);

-- ----------------------------------------------------------------------------
-- 机台维护窗（独立状态：SCHEDULED / IN_PROGRESS / COMPLETED / CANCELLED）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS maintenance_window (
    id          BIGSERIAL PRIMARY KEY,
    maint_no    VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id  BIGINT       NOT NULL REFERENCES furnace (id),
    start_at    TIMESTAMPTZ  NOT NULL,
    end_at      TIMESTAMPTZ  NOT NULL,
    reason      VARCHAR(500),
    status      VARCHAR(24)  NOT NULL DEFAULT 'SCHEDULED',
    created_by  VARCHAR(128),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_maint_furnace_time
    ON maintenance_window (furnace_id, start_at);

-- ----------------------------------------------------------------------------
-- 质量处置单：冻结（开工前）/ 炉内暂停（运行中），独立状态流
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS quality_hold (
    id               BIGSERIAL PRIMARY KEY,
    hold_no          VARCHAR(64)  NOT NULL UNIQUE,
    lot_id           BIGINT       NOT NULL REFERENCES lot (id),
    run_id           BIGINT       REFERENCES furnace_run (id),
    run_lot_id       BIGINT       REFERENCES furnace_run_lot (id),
    -- PRE_START_FREEZE / IN_RUN_PAUSE
    hold_type        VARCHAR(24)  NOT NULL,
    reason           VARCHAR(500) NOT NULL,
    -- OPEN / RESOLVED
    status           VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    -- RELEASE / CONCESSION / REWORK / SCRAP
    disposition      VARCHAR(24),
    created_by       VARCHAR(128),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_by      VARCHAR(128),
    resolved_at      TIMESTAMPTZ,
    resolution_note  VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_hold_lot ON quality_hold (lot_id, status);

-- ----------------------------------------------------------------------------
-- 异常待办（争抢冲突、重复装炉、旧指令失效、质量阻塞等）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS exception_todo (
    id              BIGSERIAL PRIMARY KEY,
    todo_no         VARCHAR(64)  NOT NULL UNIQUE,
    type            VARCHAR(48)  NOT NULL,
    severity        VARCHAR(16)  NOT NULL DEFAULT 'ERROR',
    title           VARCHAR(255) NOT NULL,
    detail          VARCHAR(2000),
    ref_type        VARCHAR(24),
    ref_no          VARCHAR(64),
    -- OPEN / RESOLVED
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ,
    resolved_by     VARCHAR(128),
    resolution_note VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_todo_status ON exception_todo (status, created_at);

-- ----------------------------------------------------------------------------
-- 试排留痕（请求/结果 JSON 全量保存，便于解释与再确认）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS schedule_trial (
    id                 BIGSERIAL PRIMARY KEY,
    trial_no           VARCHAR(64)  NOT NULL UNIQUE,
    scheduler_actor_no VARCHAR(64),
    mode               VARCHAR(32),
    request_json       TEXT,
    result_json        TEXT,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 人工改排记录（旧炉次 -> 新炉次，独立留痕）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS reschedule_record (
    id                BIGSERIAL PRIMARY KEY,
    change_no         VARCHAR(64)  NOT NULL UNIQUE,
    old_run_no        VARCHAR(64)  NOT NULL,
    new_run_no        VARCHAR(64),
    furnace_no        VARCHAR(64),
    change_detail     VARCHAR(2000),
    reason            VARCHAR(500),
    created_by        VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ============================================================================
-- 特性 3：实物拆批 / 载具交接 / 合批
--
-- 成员存储选择：【显式逐晶圆成员关系】。
--   wafer 保存每片晶圆的全局唯一编号与“根批次内稳定序号 seq_no”；
--   lot_member 是“当前归属”，每片晶圆恰好一行（UNIQUE(wafer_id)），
--   拆批/退回/合批都在事务内把这一行重挂到新 lot_id，因此任意时刻：
--     * 一片晶圆至多属于一个在用批次（唯一约束 + 单行重挂）；
--     * 任意两批成员交集为空；
--     * lot.wafer_count 始终由 lot_member 当前行数重算，不相信申请片数。
--   区间 [a,b] 仅作为对显式成员的“压缩视图”派生（同 root_lot 内连续 seq 合并），
--   不作为存储真相，也不会跨根批次因序号相邻而误并。
--   wafer_journey_event 逐片保存搬运/归属证据，区间不压缩这些证据。
-- ============================================================================

-- 拆出的子批在“申请已批准、实物尚未搬完”阶段允许 0 片当前成员；搬完才置 READY。
ALTER TABLE lot DROP CONSTRAINT IF EXISTS lot_wafer_count_check;
ALTER TABLE lot DROP CONSTRAINT IF EXISTS lot_wafer_count_nonneg;
ALTER TABLE lot ADD CONSTRAINT lot_wafer_count_nonneg CHECK (wafer_count >= 0);

-- ----------------------------------------------------------------------------
-- 载具（Carrier / FOUP /  cassette）：晶圆物理存放器具，有容量与启用/冻结状态
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS carrier (
    id                     BIGSERIAL PRIMARY KEY,
    carrier_no             VARCHAR(64)  NOT NULL UNIQUE,
    name                   VARCHAR(128),
    capacity_wafers        INTEGER      NOT NULL CHECK (capacity_wafers > 0),
    -- ENABLED / DISABLED（中途停用）；frozen=TRUE 表示因搬运交叉异常被冻结
    status                 VARCHAR(16)  NOT NULL DEFAULT 'ENABLED',
    enabled                BOOLEAN      NOT NULL DEFAULT TRUE,
    frozen                 BOOLEAN      NOT NULL DEFAULT FALSE,
    location               VARCHAR(128),
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 晶圆唯一身份。seq_no 在 root_lot_id（根批次）内稳定且唯一，跨根批次可重复。
-- current_carrier_id 为单片当前真实载具（单列 => 至多位于一个载具）。
-- quality_state 允许到片级；批次冻结是批级开关，合批时两者都核对。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wafer (
    id                   BIGSERIAL PRIMARY KEY,
    wafer_no             VARCHAR(128) NOT NULL UNIQUE,
    root_lot_id          BIGINT       REFERENCES lot (id),
    root_lot_no          VARCHAR(64),
    seq_no               INTEGER      NOT NULL,
    product_code         VARCHAR(64),
    quality_state        VARCHAR(16)  NOT NULL DEFAULT 'OK',
    current_carrier_id   BIGINT       REFERENCES carrier (id),
    -- 订单末工序完成去重标记（权威去重表另见 order_wafer_completion）
    completed_order_id   BIGINT,
    status               VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (root_lot_id, seq_no)
);
CREATE INDEX IF NOT EXISTS idx_wafer_carrier ON wafer (current_carrier_id);
CREATE INDEX IF NOT EXISTS idx_wafer_root ON wafer (root_lot_id, seq_no);

-- ----------------------------------------------------------------------------
-- 当前批次成员关系（显式）。每片晶圆仅一行 => 同时只能属于一个在用批次。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot_member (
    id          BIGSERIAL PRIMARY KEY,
    lot_id      BIGINT NOT NULL REFERENCES lot (id),
    wafer_id    BIGINT NOT NULL REFERENCES wafer (id),
    member_seq  INTEGER,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (wafer_id)
);
CREATE INDEX IF NOT EXISTS idx_lot_member_lot ON lot_member (lot_id);

-- ----------------------------------------------------------------------------
-- 逐片履历 / 搬运证据（只追加）：创建、上架、拆批申请/批准、扫码搬运、退回、合批
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wafer_journey_event (
    id                  BIGSERIAL PRIMARY KEY,
    event_no            VARCHAR(64)  NOT NULL UNIQUE,
    wafer_id            BIGINT       NOT NULL REFERENCES wafer (id),
    event_type          VARCHAR(32)  NOT NULL,
    from_lot_no         VARCHAR(64),
    to_lot_no           VARCHAR(64),
    from_carrier_no     VARCHAR(64),
    to_carrier_no       VARCHAR(64),
    ref_type            VARCHAR(24),
    ref_no              VARCHAR(64),
    scan_no             VARCHAR(80),
    actor_name          VARCHAR(128),
    note                VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_wje_wafer ON wafer_journey_event (wafer_id, id);
CREATE INDEX IF NOT EXISTS idx_wje_ref ON wafer_journey_event (ref_no);

-- ----------------------------------------------------------------------------
-- 拆批申请 / 批准单。质量员划定成员并批准去向；工装员逐片扫码确认实物搬运。
-- status: REQUESTED / APPROVED / PARTIALLY_MOVED / COMPLETED / CANCELLED
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS split_application (
    id                    BIGSERIAL PRIMARY KEY,
    split_no              VARCHAR(64)  NOT NULL UNIQUE,
    parent_lot_id         BIGINT       NOT NULL REFERENCES lot (id),
    child_lot_id          BIGINT       REFERENCES lot (id),
    child_lot_no          VARCHAR(64),
    source_carrier_id     BIGINT       REFERENCES carrier (id),
    target_carrier_id     BIGINT       REFERENCES carrier (id),
    reason                VARCHAR(500),
    status                VARCHAR(24)  NOT NULL DEFAULT 'REQUESTED',
    planned_count         INTEGER      NOT NULL DEFAULT 0,
    confirmed_count       INTEGER      NOT NULL DEFAULT 0,
    carriers_frozen       BOOLEAN      NOT NULL DEFAULT FALSE,
    requested_by          VARCHAR(128),
    requested_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    approved_by           VARCHAR(128),
    approved_at           TIMESTAMPTZ,
    completed_at          TIMESTAMPTZ,
    cancelled_by          VARCHAR(128),
    cancelled_at          TIMESTAMPTZ,
    cancel_reason         VARCHAR(500),
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_split_parent ON split_application (parent_lot_id, status);

-- 拆批明细：申请批准时写入计划成员；reservation_active 期间该片不能被另一张
-- 未结拆批申请重复占用（部分唯一索引兜底“两人申请同一晶圆”）。
CREATE TABLE IF NOT EXISTS split_item (
    id                   BIGSERIAL PRIMARY KEY,
    split_id             BIGINT       NOT NULL REFERENCES split_application (id),
    wafer_id             BIGINT       NOT NULL REFERENCES wafer (id),
    seq_no               INTEGER,
    -- PLANNED / CONFIRMED / RETURNED / CANCELLED
    status               VARCHAR(16)  NOT NULL DEFAULT 'PLANNED',
    reservation_active   BOOLEAN      NOT NULL DEFAULT TRUE,
    scan_no              VARCHAR(80),
    confirmed_by         VARCHAR(128),
    confirmed_at         TIMESTAMPTZ,
    from_carrier_id      BIGINT       REFERENCES carrier (id),
    to_carrier_id        BIGINT       REFERENCES carrier (id),
    return_scan_no       VARCHAR(80),
    returned_by          VARCHAR(128),
    returned_at          TIMESTAMPTZ,
    UNIQUE (split_id, wafer_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_split_item_active_wafer
    ON split_item (wafer_id) WHERE reservation_active;
CREATE INDEX IF NOT EXISTS idx_split_item_wafer ON split_item (wafer_id);

-- ----------------------------------------------------------------------------
-- 合批记录 / 明细。合格性全部满足才允许执行；执行时把所有成员重挂到目的批。
-- status: PREVIEW / PENDING / COMPLETED / CANCELLED
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS merge_record (
    id                        BIGSERIAL PRIMARY KEY,
    merge_no                  VARCHAR(64)  NOT NULL UNIQUE,
    destination_lot_id        BIGINT       REFERENCES lot (id),
    destination_lot_no        VARCHAR(64),
    destination_carrier_id    BIGINT       REFERENCES carrier (id),
    source_lot_nos            VARCHAR(1000),
    status                    VARCHAR(24)  NOT NULL DEFAULT 'PENDING',
    wafer_count               INTEGER      NOT NULL DEFAULT 0,
    eligibility_ok            BOOLEAN      NOT NULL DEFAULT FALSE,
    eligibility_json          TEXT,
    reason                    VARCHAR(500),
    created_by                VARCHAR(128),
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT now(),
    confirmed_by              VARCHAR(128),
    confirmed_at              TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS merge_item (
    id            BIGSERIAL PRIMARY KEY,
    merge_id      BIGINT NOT NULL REFERENCES merge_record (id),
    source_lot_id BIGINT NOT NULL REFERENCES lot (id),
    source_lot_no VARCHAR(64) NOT NULL,
    wafer_count   INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_merge_item_merge ON merge_item (merge_id);

-- ----------------------------------------------------------------------------
-- 订单完成量按晶圆去重：同一 (订单, 晶圆) 仅一行，拆批祖先数量不会放大产量。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS order_wafer_completion (
    id            BIGSERIAL PRIMARY KEY,
    order_id      BIGINT      NOT NULL REFERENCES production_order (id),
    wafer_id      BIGINT      NOT NULL REFERENCES wafer (id),
    lot_no        VARCHAR(64),
    completed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (order_id, wafer_id)
);

-- 逐晶圆工序完工证据（每次 lot 工序完工，为其当前每位成员追加；可重复工序/返工多行）
CREATE TABLE IF NOT EXISTS wafer_step_completion (
    id            BIGSERIAL PRIMARY KEY,
    wafer_id      BIGINT      NOT NULL REFERENCES wafer (id),
    order_id      BIGINT      REFERENCES production_order (id),
    step_seq      INTEGER     NOT NULL,
    lot_id        BIGINT      REFERENCES lot (id),
    receipt_no    VARCHAR(80),
    completed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_wsc_wafer_step ON wafer_step_completion (wafer_id, step_seq);
