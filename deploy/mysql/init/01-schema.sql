-- =============================================================================
-- 群内点餐小程序 · 初始化建表
-- MySQL 8.0 / InnoDB / utf8mb4
--
-- 约定：
--   1. 主键统一 BIGINT AUTO_INCREMENT，由数据库自增生成；所有引用主键的业务列
--      同样用 BIGINT。库里不存字符串主键——对外接口需要字符串时在序列化层转换。
--      0 是保留值，表示「系统操作」（无登录态的定时任务、初始化流程）。
--   2. 金额字段一律 INT，单位「分」（1 分 = 0.01 元），禁止 DECIMAL/浮点
--   3. 快照类字段用 JSON 列，订单不依赖实时表
--   4. 表名/列名是 MySQL 关键字的一律带反引号：`user`、`order`、`combo`.`desc`、`spec_group`.`required`
-- =============================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- -----------------------------------------------------------------------------
-- 1. 用户 user
--
-- 同一张表装两类账号，靠 user_type 区分身份（不用角色区分）：
--   · customer 群成员：openid 有值，username / password_hash 为 NULL，走微信登录
--   · merchant 商家  ：username / password_hash 有值，openid 为 NULL，走账密登录
--
-- openid 与 username 各建唯一索引。MySQL 唯一索引允许多个 NULL，
-- 因此两类账号在对方那条索引上互不冲突。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_type`     VARCHAR(16)  NOT NULL DEFAULT 'customer' COMMENT 'customer 群成员 / merchant 商家',
    `openid`        VARCHAR(64)           DEFAULT NULL COMMENT '微信 openid；商家为 NULL',
    `username`      VARCHAR(64)           DEFAULT NULL COMMENT '商家登录账号；群成员为 NULL',
    `password_hash` VARCHAR(100)          DEFAULT NULL COMMENT 'BCrypt 哈希；群成员为 NULL',
    `nick_name`     VARCHAR(64)           DEFAULT NULL COMMENT '微信昵称 / 商家显示名',
    `avatar_url`    VARCHAR(512)          DEFAULT NULL COMMENT '头像地址',
    `group_open_id` VARCHAR(128)          DEFAULT NULL COMMENT '绑定来源群的 openGId',
    `audit_status`  VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/approved/rejected/disabled/deleted（deleted=用户自助注销，终态）',
    `reject_reason` VARCHAR(255)          DEFAULT NULL COMMENT '驳回原因',
    `phone`         VARCHAR(20)           DEFAULT NULL COMMENT '手机号，商家填或用户授权',
    `role_ids`      JSON                  DEFAULT NULL COMMENT '角色 ID 数组；决定后台权限',
    `login_fail_count` INT      NOT NULL DEFAULT 0 COMMENT '账密连续失败次数；登录成功清零，到 3 触发锁定',
    `lock_until`    DATETIME              DEFAULT NULL COMMENT '锁定截止时间；到期自动解锁，管理员可提前解除',
    `token_version` INT          NOT NULL DEFAULT 0 COMMENT '令牌版本号；踢人 = +1，与令牌内 ver 不一致即 401',
    `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `approved_at`   DATETIME              DEFAULT NULL COMMENT '审核通过时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_openid` (`openid`),
    UNIQUE KEY `uk_user_username` (`username`),
    KEY `idx_user_audit_created` (`audit_status`, `created_at`),
    KEY `idx_user_type` (`user_type`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='用户（群成员 + 商家账号）';

-- -----------------------------------------------------------------------------
-- 2. 区域 region（商家创建；区域下才是用户详细地址）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `region` (
    `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`       VARCHAR(64) NOT NULL COMMENT '区域名称，如「幸福小区」',
    `remark`     VARCHAR(255)         DEFAULT NULL COMMENT '备注，如「东门进，找 3 栋」',
    `sort`       INT         NOT NULL DEFAULT 0 COMMENT '排序',
    `status`     VARCHAR(16) NOT NULL DEFAULT 'enabled' COMMENT 'enabled/disabled',
    `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_region_name` (`name`),
    KEY `idx_region_status_sort` (`status`, `sort`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='区域';

-- -----------------------------------------------------------------------------
-- 3. 地址 address（两级：region -> detail；一个用户可跨区域持有多地址）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `address` (
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`      BIGINT       NOT NULL COMMENT '归属用户',
    `region_id`    BIGINT       NOT NULL COMMENT '所属区域，必填',
    `region_name`  VARCHAR(64)           DEFAULT NULL COMMENT '区域名称冗余，便于列表展示',
    `contact_name` VARCHAR(32)           DEFAULT NULL COMMENT '收货人',
    `phone`        VARCHAR(20)  NOT NULL COMMENT '联系电话，必填（见需求 4.8）',
    `detail`       VARCHAR(255) NOT NULL COMMENT '详细地址（区域内门牌）',
    `tag`          VARCHAR(32)           DEFAULT NULL COMMENT '家 / 公司',
    `source`       VARCHAR(16)  NOT NULL DEFAULT 'user' COMMENT 'merchant/user',
    `status`       VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active 可用 / pending 待确认 / rejected 已驳回',
    `reject_reason` VARCHAR(200)          DEFAULT NULL COMMENT '驳回原因，status=rejected 时有值',
    -- 启用状态与审核状态 status 正交（N-44）：商家可以单独停用一条已通过的地址，
    -- 区域停用则不写这里（派生判定，见技术文档 4.17）。
    `enabled`      TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '启用状态：1 启用 / 0 停用',
    `disabled_reason` VARCHAR(200)        DEFAULT NULL COMMENT '停用原因，enabled=0 时可能非空',
    -- 审计四列（N-27）。pending 队列要按提交时间先来先审，所以 created_at 同时是业务字段。
    -- created_by / updated_by 存操作人 user_id；无登录态的定时任务写 0（系统）。
    `created_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（用户提交时刻）',
    `created_by`   BIGINT       NOT NULL DEFAULT 0 COMMENT '创建人 user_id，系统写 0',
    `updated_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
    `updated_by`   BIGINT       NOT NULL DEFAULT 0 COMMENT '最后修改人 user_id，系统写 0',
    PRIMARY KEY (`id`),
    KEY `idx_address_user_status` (`user_id`, `status`),
    KEY `idx_address_region` (`region_id`),
    -- 待办队列的默认查询：status='pending' 按提交时间正序。没有这个索引，
    -- 待确认积到几千条时每次进页面都是一次全表扫
    KEY `idx_address_status_created` (`status`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='收货地址';

-- -----------------------------------------------------------------------------
-- 4. 菜品 dish（原料层，无售价、不配图——照片只属于盒饭封面）
--    成本只记在这里：盒饭成本 = Σ(本表 cost_price × 组成份数) + 每份包装成本，
--    是算出来的、不落库。同一道菜被多个盒饭共用时只有一个成本，改一次全都跟着变。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `dish` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`        VARCHAR(64)  NOT NULL COMMENT '菜名',
    `category_code` VARCHAR(64)         DEFAULT NULL COMMENT '原料分类存值，见字典 dish_category',
    `cost_price`  INT                   DEFAULT NULL COMMENT '单份原料成本（分）；NULL = 未录入，参与毛利计算时按「缺成本」处理，不按 0',
    `status`      VARCHAR(16)  NOT NULL DEFAULT 'enabled' COMMENT 'enabled/disabled',
    `sort`        INT          NOT NULL DEFAULT 0 COMMENT '排序',
    PRIMARY KEY (`id`),
    KEY `idx_dish_status_sort` (`status`, `sort`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='菜品（原料）';

-- -----------------------------------------------------------------------------
-- 4.1 菜品成本版本 dish_cost_history（P1-2）
--
-- 每道菜的成本每变一次追加一行，`dish.cost_price` 只是「当前价」的投影缓存。
-- 算某供餐日的毛利时取 `effective_from <= 该日` 里 (effective_from DESC, id DESC)
-- 的第一条 —— 于是改价不动历史，补录又能把过去补齐。
--
-- 三个刻意的设计：
--   1. **没有唯一键**：同一生效日改两次就是两行，纠错取最新那版，旧值留痕可查；
--      upsert 覆盖会把「11-20 那天的价为什么变过」永久抹掉。
--   2. **effective_from 是供餐日（DATE），不是修改时刻**：毛利按 serve_date 归属，
--      用日期做分界才不会「同一天一半旧价一半新价」，也没有时区差 8 小时的坑。
--   3. `cost_price` 允许 NULL：表示「从这天起未录」，与 0（真的不要钱）是两件事。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `dish_cost_history` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `dish_id`        BIGINT      NOT NULL COMMENT '菜品主键',
    `cost_price`     INT                  DEFAULT NULL COMMENT '该生效日起的单份成本（分）；NULL = 从这天起标为未录',
    `effective_from` DATE        NOT NULL COMMENT '生效的供餐日，不是修改时间',
    `operator_id`    BIGINT      NOT NULL DEFAULT 0 COMMENT '操作人；0 = 系统（建库基线 / 定时任务）',
    `reason`         VARCHAR(200)         DEFAULT NULL COMMENT '补录 / 纠错时必填，日常改价为空',
    `created_at`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '写入时刻，仅用于追溯',
    PRIMARY KEY (`id`),
    KEY `idx_dish_effective` (`dish_id`, `effective_from`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='菜品成本版本（毛利按供餐日取价）';

-- -----------------------------------------------------------------------------
-- 5. 盒饭 combo（售卖层，整份定价）
--    注意：desc 是 MySQL 关键字，必须带反引号
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `combo` (
    `id`             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`           VARCHAR(64)  NOT NULL COMMENT '盒饭名称，如「A 餐」',
    `cover`          VARCHAR(512)          DEFAULT NULL COMMENT '封面图',
    `desc`           VARCHAR(512)          DEFAULT NULL COMMENT '简介',
    `price`          INT          NOT NULL DEFAULT 0 COMMENT '价格（分）',
    `dishes`         JSON                  DEFAULT NULL COMMENT '组成菜品 [{dishId,name,qty}]',
    `spec_group_ids` JSON                  DEFAULT NULL COMMENT '启用的规格组 ID 数组',
    `status`         VARCHAR(16)  NOT NULL DEFAULT 'off' COMMENT 'on/off',
    `category_code`  VARCHAR(64)           DEFAULT NULL COMMENT '商品分类存值，见字典 combo_category（bento 盒饭 / homemade 自制菜）',
    `sort`           INT          NOT NULL DEFAULT 0 COMMENT '排序',
    PRIMARY KEY (`id`),
    KEY `idx_combo_status_sort` (`status`, `sort`),
    KEY `idx_combo_category` (`category_code`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='盒饭（售卖单元）';

-- -----------------------------------------------------------------------------
-- 6. 规格组 spec_group（当前只有「主食」；price_delta 是差价，不是份数）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `spec_group` (
    `id`            BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`          VARCHAR(64) NOT NULL COMMENT '组名，如「主食」',
    `required`      TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否必选',
    `count_in_prep` TINYINT(1)  NOT NULL DEFAULT 1 COMMENT '是否计入备菜统计',
    `options`       JSON                 DEFAULT NULL COMMENT '选项 [{optionId,name,priceDelta,sort}]',
    `sort`          INT         NOT NULL DEFAULT 0 COMMENT '组的展示顺序',
    `status`        VARCHAR(16) NOT NULL DEFAULT 'enabled' COMMENT 'enabled/disabled',
    `created_at`    DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_spec_group_status_sort` (`status`, `sort`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='规格组';

-- -----------------------------------------------------------------------------
-- 7. 每日菜单 daily_menu（供餐日 + 份数快照；sold_qty 为「下单即占」的已占用份数）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `daily_menu` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `serve_date`     DATE        NOT NULL COMMENT '供餐日期',
    `combo_id`       BIGINT      NOT NULL COMMENT '盒饭 ID',
    `combo_snapshot` JSON                 DEFAULT NULL COMMENT '名称/封面/菜品/规格的完整快照',
    `price_snapshot` INT         NOT NULL DEFAULT 0 COMMENT '盒饭价格快照（分）',
    `limit_qty`      INT                  DEFAULT NULL COMMENT '限量总份数，NULL 表示不限',
    `sold_qty`       INT         NOT NULL DEFAULT 0 COMMENT '已占用份数（下单即占）',
    `status`         VARCHAR(16) NOT NULL DEFAULT 'draft' COMMENT 'draft/published',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_menu_date_combo` (`serve_date`, `combo_id`),
    KEY `idx_menu_date_status` (`serve_date`, `status`),
    KEY `idx_menu_combo` (`combo_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='每日菜单';

-- -----------------------------------------------------------------------------
-- 8. 订单 `order`
--    items / region_snapshot / address_snapshot / cancel_request 为 JSON 快照，
--    历史订单不受后续改价、改配菜、改区域名影响。
--
--    request_id：下单幂等号，前端每次提交生成一个。唯一索引拦住「双击 / 网络重试」
--    造成的重复下单与重复占份。允许 NULL —— 手工补单、代客下单这类没有前端幂等号的场景，
--    MySQL 唯一索引允许多个 NULL，不会互相冲突。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `order` (
    `id`               BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `order_no`         VARCHAR(32) NOT NULL COMMENT '订单号，yyyyMMdd-000001',
    `request_id`       VARCHAR(64)          DEFAULT NULL COMMENT '下单幂等号，前端每次提交生成',
    `user_id`          BIGINT      NOT NULL COMMENT '下单用户',
    `serve_date`       DATE        NOT NULL COMMENT '供餐日期',
    `delivery_type`    VARCHAR(16) NOT NULL COMMENT 'pickup/delivery',
    `region_id`        BIGINT               DEFAULT NULL COMMENT '配送单区域；自取单为空',
    `region_snapshot`  JSON                 DEFAULT NULL COMMENT '{regionId,regionName}',
    `address_snapshot` JSON                 DEFAULT NULL COMMENT '收货人/电话/详细地址快照',
    `items`            JSON                 DEFAULT NULL COMMENT '明细快照（含规格名与差价）',
    `goods_amount`     INT         NOT NULL DEFAULT 0 COMMENT '商品金额（分）',
    `spec_amount`      INT         NOT NULL DEFAULT 0 COMMENT '规格差价合计（分），当前为 0',
    `delivery_fee`     INT         NOT NULL DEFAULT 0 COMMENT '配送费（分）',
    `discount_amount`  INT         NOT NULL DEFAULT 0 COMMENT '优惠金额（分），未用券为 0。快照，改券模板不回写',
    `total_amount`     INT         NOT NULL DEFAULT 0 COMMENT '券后应付（分）= goods + spec + delivery − discount。下单时快照，回写即账变形',
    `received_amount`  INT                  DEFAULT NULL COMMENT '实收金额（分）：商家确认收款时填，默认为 total_amount。**不进六桶**，只用于渠道汇总与收付差额',
    `status`           VARCHAR(24) NOT NULL COMMENT 'pending_accept/accepted/ready(自取=待取餐，配送=配送中)/completed/cancelled/rejected',
    `cancel_requested` TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '取消申请中，为 1 时禁止接单',
    `cancel_request`   JSON                 DEFAULT NULL COMMENT '取消申请与处理结果',
    `cancel_requested_at` DATETIME          DEFAULT NULL COMMENT '取消申请提交时间，超时自动同意按此列扫描',
    `pay_status`       VARCHAR(16) NOT NULL DEFAULT 'unpaid' COMMENT 'unpaid/claimed/paid/refunding/refunded',
    `pay_method`       VARCHAR(64)          DEFAULT NULL COMMENT '收款方式：字典 pay_method 的 item_value（宽度与 dict_item.item_value 一致）；当前值，下单时为空，用户申报或商家确认收款时写入',
    `pickup_code`      CHAR(4)              DEFAULT NULL COMMENT '4 位取餐码，当日唯一',
    `pickup_slot`      VARCHAR(32)          DEFAULT NULL COMMENT '自取时段，仅自取单有值',
    `stock_released`   TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '份数是否已被超时释放',
    `stock_released_at` DATETIME           DEFAULT NULL COMMENT '释放时间',
    `reject_reason`    VARCHAR(255)         DEFAULT NULL COMMENT '商家拒单原因，必填且展示给用户',
    `remark`           VARCHAR(255)         DEFAULT NULL COMMENT '备注',
    `created_at`       DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '下单时间',
    `accepted_at`      DATETIME             DEFAULT NULL COMMENT '接单时间',
    `claimed_at`       DATETIME             DEFAULT NULL COMMENT '用户声称已转账时间',
    `paid_at`          DATETIME             DEFAULT NULL COMMENT '商家确认收款时间',
    `refunded_at`      DATETIME             DEFAULT NULL COMMENT '退款完成时间',
    `refund_operator`  BIGINT               DEFAULT NULL COMMENT '标记退款的操作人，防重复退；系统操作写 0',
    `refund_amount`    INT                  DEFAULT NULL COMMENT '实际退款金额（分）；为空表示 v3.49 之前的历史单，按 total_amount 对待',
    `refund_remark`    VARCHAR(200)         DEFAULT NULL COMMENT '退款备注：退到哪个账户、为什么少退',
    `refunding_at`     DATETIME             DEFAULT NULL COMMENT '转入待退款的时间：退款台账按它算「挂了多久」，比用 updated_at 准',
    `refund_method`    VARCHAR(64)          DEFAULT NULL COMMENT '退款方式：字典 pay_method 的 item_value。渠道净额（收 − 退）靠它',
    `refund_reason`    VARCHAR(32)          DEFAULT NULL COMMENT '退款原因：cancel/undelivered/quality/duplicate/other；历史单为空表示未记录',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_no` (`order_no`),
    UNIQUE KEY `uk_order_request` (`request_id`),
    UNIQUE KEY `uk_order_date_pickup` (`serve_date`, `pickup_code`),
    KEY `idx_order_user_created` (`user_id`, `created_at`),
    KEY `idx_order_date_status` (`serve_date`, `status`),
    KEY `idx_order_date_region` (`serve_date`, `region_id`),
    KEY `idx_order_date_pay` (`serve_date`, `pay_status`),
    -- 超时未转账扫描专用（技术文档 4.4）
    KEY `idx_order_release_scan` (`status`, `pay_status`, `stock_released`, `created_at`),
    -- 取消申请超时自动同意扫描专用
    KEY `idx_order_cancel_scan` (`cancel_requested`, `status`, `cancel_requested_at`),
    -- 退款台账扫描专用：跨供餐日按收款状态取待退 / 已退，按进入待退的时间排序
    KEY `idx_order_refund_scan` (`pay_status`, `refunding_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='订单';

-- -----------------------------------------------------------------------------
-- 9. 邀请码 invite_code（6 位数字 + 可用次数 + 有效期，群卡片走不通时的正式兜底路径）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `invite_code` (
    `id`           BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `code`         VARCHAR(16) NOT NULL COMMENT '邀请码：6 位数字，含前导 0',
    `status`       VARCHAR(16) NOT NULL DEFAULT 'unused' COMMENT 'unused 未使用 / partial 部分使用 / used 已用完 / expired 已过期 / revoked 已作废',
    `max_uses`     INT         NOT NULL DEFAULT 1 COMMENT '可用次数（生成时定，正整数，不设上限）',
    `used_count`   INT         NOT NULL DEFAULT 0 COMMENT '已用次数，与 invite_use 行数一致',
    `expire_at`    DATETIME    NOT NULL COMMENT '过期时间；到期时剩余次数一并作废',
    `last_used_at` DATETIME             DEFAULT NULL COMMENT '最近一次核销时间',
    -- 有人用过但 read_at 为空 = 商家还没看过，后台靠它亮红点；打开邀请码管理时写 NOW()
    `read_at`      DATETIME             DEFAULT NULL COMMENT '商家查看使用提醒的时间；NULL=还没看过',
    `created_by`   BIGINT               DEFAULT NULL COMMENT '生成人 userId；系统生成写 0',
    `created_at`   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    -- 生成时靠它兜住撞码：命中重复键就换一个重试，不做「先查后插」
    UNIQUE KEY `uk_invite_code` (`code`),
    KEY `idx_invite_status_expire` (`status`, `expire_at`),
    -- 红点：used_count > 0 AND read_at IS NULL
    KEY `idx_invite_read` (`read_at`, `used_count`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='邀请码';

-- -----------------------------------------------------------------------------
-- 9.1 邀请码使用明细 invite_use（一个码对应多人，一人一条）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `invite_use` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `invite_code_id` BIGINT      NOT NULL COMMENT 'invite_code.id',
    `user_id`        BIGINT      NOT NULL COMMENT '使用者 userId；用户被删除后保留原值',
    `used_at`        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '使用时间',
    PRIMARY KEY (`id`),
    -- 同一个人不能靠同一张码进两次；也保证重放请求不会多扣一次
    UNIQUE KEY `uk_invite_use_code_user` (`invite_code_id`, `user_id`),
    -- 登录时判「这个人是不是靠邀请码进来的」，按 user_id 反查必须走索引
    KEY `idx_invite_use_user` (`user_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='邀请码使用明细';

-- -----------------------------------------------------------------------------
-- 10. 角色 role（内置「商家」角色 builtin = 1，权限不可被改）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `role` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`        VARCHAR(64) NOT NULL COMMENT '角色名称',
    `permissions` JSON                 DEFAULT NULL COMMENT '权限项数组',
    `builtin`     TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否内置角色',
    `created_at`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_role_name` (`name`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='角色';

-- -----------------------------------------------------------------------------
-- 11. 配置 config（键值型，一项一行）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `config` (
    `config_key`   VARCHAR(64)  NOT NULL COMMENT '配置键',
    `config_value` TEXT COMMENT '配置值（JSON 或纯文本）',
    `remark`       VARCHAR(255)          DEFAULT NULL COMMENT '说明',
    `updated_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`config_key`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='系统配置';

-- -----------------------------------------------------------------------------
-- 12. 字典类型 dict_type
--
-- 为什么要字典：状态中文名、颜色散落在 Java 的 switch 里，改一个说法要发版。
-- 内置类型（builtin=1）**只允许改显示名 / 颜色 / 排序 / 启停，不允许增删项** ——
-- 往 order_status 里加一个库里不存在的值，订单状态机就出现无法处理的数据。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `dict_type` (
    `type_code`  VARCHAR(64)  NOT NULL COMMENT '类型编码，代码里按它取值，如 order_status',
    `type_name`  VARCHAR(64)  NOT NULL COMMENT '类型名称，如「订单状态」',
    `builtin`    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 内置类型（项不可增删），0 自定义',
    `remark`     VARCHAR(255)          DEFAULT NULL COMMENT '说明',
    `created_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`type_code`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='字典类型';

-- -----------------------------------------------------------------------------
-- 13. 字典项 dict_item
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `dict_item` (
    `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `type_code`  VARCHAR(64)  NOT NULL COMMENT '所属类型',
    `item_value` VARCHAR(64)  NOT NULL COMMENT '存值，写进库的就是它，如 pending_accept',
    `item_label` VARCHAR(64)  NOT NULL COMMENT '显示名，如「待接单」',
    `tag_type`   VARCHAR(16)           DEFAULT NULL COMMENT '前端配色 info/success/warning/danger',
    `sort`       INT          NOT NULL DEFAULT 0 COMMENT '排序，小的在前',
    `status`     VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active 启用 / disabled 停用',
    `builtin`    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 内置项（不可删除，只能改显示名）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_dict_item` (`type_code`, `item_value`),
    KEY `idx_dict_item_type` (`type_code`, `sort`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='字典项';

-- -----------------------------------------------------------------------------
-- 14. 操作记录 audit_log（N-27）
--
-- 是谁、什么时候、对哪条记录、做了什么。**追加型表**：只 insert，不 update、不 delete
-- （真要清理按 created_at 归档），因此没有 updated_at / updated_by —— 一行写进去就不会再改，
-- 再挂两列「最后修改人」永远为空，只会误导。
--
-- 与 address 等表上的审计四列分工：
--   行内四列回答「这条记录最后是谁动的」；本表回答「谁在什么时候动了它、动了什么」。
-- 只存 summary 一句话，不存改前改后完整快照：回溯时回业务表看现状，历史值对该项目价值不高。
--
-- record_id 存被审计行的主键。只审计有自增主键的表（address / user），
-- 自然主键表（config / dict_type）不参与，因此这里用 BIGINT 与它们的主键类型一致。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `audit_log` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `table_name`  VARCHAR(32)  NOT NULL COMMENT '对象表：address / user（订单域见 order_status_log）',
    `record_id`   BIGINT       NOT NULL DEFAULT 0 COMMENT '对象主键；无对应记录（如登录类事件）写 0',
    `action`      VARCHAR(32)  NOT NULL COMMENT '动作码，如 address.approve / user.disable',
    `summary`     VARCHAR(500) NOT NULL COMMENT '一句话说明，人读的，含关键字段前后值',
    `operator_id` BIGINT       NOT NULL DEFAULT 0 COMMENT '操作人 user_id；定时任务写 0（系统）',
    `operator_name` VARCHAR(64)         DEFAULT NULL COMMENT '操作人当时的昵称/账号快照，改名后仍可读',
    `source`      VARCHAR(16)  NOT NULL COMMENT 'admin 网页后台 / miniprogram 小程序 / task 定时任务',
    `created_at`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (`id`),
    -- 点某条地址/用户看它的历史
    KEY `idx_audit_record` (`table_name`, `record_id`),
    -- 列表页按时间倒序翻页
    KEY `idx_audit_created` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='操作记录';

-- -----------------------------------------------------------------------------
-- 15. 订单状态流转记录 order_status_log（N-30）
--
-- 订单域**不复用** audit_log：那张表服务的是「运维追责」，只存一句话摘要；
-- 而这里要的是「商家看懂这一单」—— from_status → to_status 是结构化字段，
-- 前端才能按状态上色、算节点耗时。混在通用表里只能从中文句子里抠状态值。
--
-- **追加型**：只 insert，不改不删（清理按 created_at 归档），所以没有 updated_at / updated_by。
--
-- created_at 用 DATETIME(3) 而不是 DATETIME：接单后立刻点出餐，两条记录常常落在同一秒内，
-- 只到秒时「时间正序」会退化成随机序，时间轴可能把出餐排在接单前面。
-- 存毫秒只用于排序，界面仍显示到秒。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `order_status_log` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `order_id`      BIGINT       NOT NULL COMMENT '订单主键',
    `log_type`      VARCHAR(16)  NOT NULL COMMENT 'order 订单状态线 / pay 收款状态线 / event 业务事件',
    `action`        VARCHAR(32)  NOT NULL COMMENT '动作码，如 order.accept / pay.confirm / event.cancel_apply',
    `from_status`   VARCHAR(32)           DEFAULT NULL COMMENT '变更前存值；无前值（如下单）为空',
    `to_status`     VARCHAR(32)           DEFAULT NULL COMMENT '变更后存值；event 类为空',
    `remark`        VARCHAR(200)          DEFAULT NULL COMMENT '补充说明：拒单原因、取消原因、释放原因等',
    -- 方式值只在 pay.claim（用户申报）与 pay.confirm（商家确认）两条上有值，
    -- 两条含义不同靠 action 区分；不单开「方式变更」记录，两行并排即是差异依据。
    `pay_method`    VARCHAR(64)           DEFAULT NULL COMMENT '收款方式快照：字典 pay_method 的 item_value（宽度与 dict_item.item_value 一致）；仅 pay.claim 与 pay.confirm 有值',
    `operator_id`   BIGINT       NOT NULL DEFAULT 0 COMMENT '操作人 user_id；系统任务写 0',
    `operator_name` VARCHAR(64)           DEFAULT NULL COMMENT '操作人当时的名称快照',
    `source`        VARCHAR(16)  NOT NULL COMMENT 'admin 网页后台 / miniprogram 小程序 / task 定时任务',
    `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '发生时间（毫秒仅用于排序）',
    PRIMARY KEY (`id`),
    -- 本期唯一查询形态：某订单的全部记录，按时间正序
    KEY `idx_osl_order` (`order_id`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='订单状态流转记录';

-- -----------------------------------------------------------------------------
-- 18. 站内消息 user_message（见 站内通知需求.md）
--
-- 存在的理由：order_status_log 是「订单维度」，回答不了一个人「有没有被通知到、读没读」。
-- 订阅消息有三重失败（未授权 / 额度用完 / 总是保持后拒绝），且失败后界面不留任何痕迹，
-- 用户事后说「你没通知我」时没有凭证。所以推送照发，站内消息照写，两条线互不依赖。
--
-- 触发点：NotifyService.doFire() 进入时先写本表，再去调微信。推送成不成功都不影响这里。
--
-- user_type 存的是**这条消息属于哪一侧**（customer 用户侧 / merchant 商家侧），
-- 不是接收人账号的类型 —— 商家自己下单时，他收到的那条「已接单」属于用户侧。
--
-- 收件范围分两种：
--   customer 侧按 user_id 逐人，一人一份、各自算未读；
--   merchant 侧是全店共享的一个收件箱，user_id 恒为 NULL，任何商家账号都能看、都能标已读，
--   标已读时把「谁点的」记进 read_by_id / read_by_name。
-- 共享而不是逐账号复制：商家要的是「这件事店里已经有人处理过了」，
-- 逐账号存会让 A 读过之后 B 的红点还亮着，等于同一件事被反复提醒。
--
-- 保留 90 天，由 MessageCleanupTask 删除（含未读）。所以 idx_msg_cleanup 是必要的：
-- 按 created_at 全表扫的删除在消息量大时会锁住整表。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_message` (
    `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`    BIGINT                DEFAULT NULL COMMENT '接收人；商家侧为全店共享收件箱，固定 NULL',
    `user_type`  VARCHAR(16)  NOT NULL COMMENT 'customer 用户侧 / merchant 商家侧',
    `order_id`   BIGINT                DEFAULT NULL COMMENT '关联订单；为将来非订单类消息留空',
    `msg_type`   VARCHAR(32)  NOT NULL COMMENT '与 NotifyType.code 一致，如 accepted / newOrder',
    `title`      VARCHAR(64)  NOT NULL COMMENT '标题，如「商家已接单」',
    `content`    VARCHAR(255) NOT NULL COMMENT '一行摘要',
    `read_at`    DATETIME              DEFAULT NULL COMMENT '已读时间；NULL 即未读',
    `read_by_id` BIGINT                DEFAULT NULL COMMENT '点已读的人 user_id；NULL 即未读',
    `read_by_name` VARCHAR(64)         DEFAULT NULL COMMENT '点已读的人显示名（快照，改昵称不回溯）',
    `created_at` DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '生成时间（毫秒仅用于排序）',
    PRIMARY KEY (`id`),
    -- 用户侧查询形态：某人的消息，按未读与时间筛
    KEY `idx_msg_user` (`user_id`, `user_type`, `read_at`, `created_at`),
    -- 商家侧查询形态：全店一份，不带 user_id，所以索引首列换成 user_type
    KEY `idx_msg_shared` (`user_type`, `read_at`, `created_at`),
    KEY `idx_msg_order` (`order_id`),
    KEY `idx_msg_cleanup` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='站内消息';

-- -----------------------------------------------------------------------------
-- 19. 标签打印记录 order_print_page（见 打印需求.md 第六章）
--
-- **一行 = 一张纸**（订单 × 套餐 × 份序号）。不是「一次作业一行」：
-- 端上是一张一张推给打印机的（count 恒为 1），中间卡纸时才知道缺的是哪一张，
-- 补打也才能只补那一张。按作业存的话，一次打 5 张只出一张失败记录，
-- 回答不了「这单的哪个套餐没出纸」。
--
-- page_key 形如 o1024-i1-c2（订单 + 套餐下标 + 份序号），与 order_id 组成唯一键，
-- 让端上的重复上报变成幂等更新 —— 网络重试不该多算出一张纸。
--
-- 为什么不把「打过几次」冗余到 order 表：多部手机共用一个商家账号，
-- 老板手机打完，店员手机要能看到「这单已打过几张、谁打的」。
-- 只加计数字段回答不了「谁打的、什么结果」，出了问题也追不回来。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `order_print_page` (
    `id`            BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `batch_no`      VARCHAR(36) NOT NULL COMMENT '端上生成的作业号，同一批共用一个，便于按批查',
    `order_id`      BIGINT      NOT NULL COMMENT '订单主键',
    `page_key`      VARCHAR(32) NOT NULL COMMENT '页标识，如 o1024-i1-c2（订单 + 套餐下标 + 份序号）',
    `serve_date`    DATE                 DEFAULT NULL COMMENT '供餐日冗余，便于按天统计耗材',
    `template`      VARCHAR(16) NOT NULL COMMENT 'delivery 配送单 / pickup 自取单',
    `result`        VARCHAR(16) NOT NULL COMMENT 'success 成功 / fail 失败',
    `err_code`      INT                  DEFAULT NULL COMMENT '失败时的 SDK 错误码，成功为 NULL',
    `operator_id`   BIGINT               DEFAULT NULL COMMENT '操作人 user_id',
    `operator_name` VARCHAR(64)          DEFAULT NULL COMMENT '操作人名称快照，改昵称不回溯',
    `device_name`   VARCHAR(64)          DEFAULT NULL COMMENT '打印机广播名，如 B3S-E623012991',
    `created_at`    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '打印时间（毫秒仅用于排序）',
    PRIMARY KEY (`id`),
    -- 端上重复上报按它做幂等：同一张只应该有一行
    UNIQUE KEY `uk_print_order_page` (`order_id`, `page_key`),
    -- 列表角标：按订单批量取「打过几张」
    KEY `idx_print_order` (`order_id`, `result`),
    KEY `idx_print_serve_date` (`serve_date`),
    KEY `idx_print_batch` (`batch_no`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='标签打印记录（一行一张）';

-- -----------------------------------------------------------------------------
-- 日结快照（F-L01 / 需求 4.16 扩展）
--
-- 为什么要有这张表：对账视图原本「进入时实时计算」，历史供餐日的数字会被
-- 之后的每一次改收款、退款、取消订单改写。月底跟账单对账时，账已经被重算过，
-- 没有可固定的「当日快照」——等于只有一面会变形的镜子，没有底片。
--
-- 六桶各存金额与笔数（拆成列，便于排序与自校验），另存 summary_json 放
-- FinanceSummary 全文（含渠道汇总与勾稽明细），将来加字段不必改表。
--
-- uk(serve_date, version)：同一天多次结账递增版本，旧版本保留不覆盖；
-- 这个唯一键同时是并发防重 —— 连点两次、手动与兜底撞车，只会有一次落库。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `finance_daily_snapshot` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `serve_date`          DATE         NOT NULL COMMENT '供餐日',
    `version`             INT          NOT NULL DEFAULT 1 COMMENT '版本号，同日每次重新结账 +1',
    `receivable_amount`   INT          NOT NULL DEFAULT 0 COMMENT '应收（分）',
    `receivable_count`    INT          NOT NULL DEFAULT 0 COMMENT '应收笔数',
    `paid_amount`         INT          NOT NULL DEFAULT 0 COMMENT '已确认收款（分）',
    `paid_count`          INT          NOT NULL DEFAULT 0,
    `unpaid_amount`       INT          NOT NULL DEFAULT 0 COMMENT '未收款（分）',
    `unpaid_count`        INT          NOT NULL DEFAULT 0,
    `claimed_amount`      INT          NOT NULL DEFAULT 0 COMMENT '用户声称已付款（分）',
    `claimed_count`       INT          NOT NULL DEFAULT 0,
    `refunding_amount`    INT          NOT NULL DEFAULT 0 COMMENT '待退款（分）',
    `refunding_count`     INT          NOT NULL DEFAULT 0,
    `refunded_amount`     INT          NOT NULL DEFAULT 0 COMMENT '已退款（实际退出去的钱，分）',
    `refunded_count`      INT          NOT NULL DEFAULT 0,
    `order_count`         INT          NOT NULL DEFAULT 0 COMMENT '当日订单总数（含已取消）',
    `check_net_receivable` INT         NOT NULL DEFAULT 0 COMMENT '结账时的净应收（分）',
    `check_net_received`  INT          NOT NULL DEFAULT 0 COMMENT '结账时的净已收（分）',
    `check_difference`    INT          NOT NULL DEFAULT 0 COMMENT '结账时的勾稽差额（分）；不为 0 说明当天就是不平的，页面标红',
    `no_order`            TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '当日无订单：也结账，避免每天被重复扫到',
    `trigger_type`        VARCHAR(16)  NOT NULL COMMENT 'auto 兜底自动 / manual 手动 / reopen 重新结账',
    `operator_id`         BIGINT       NOT NULL DEFAULT 0 COMMENT '操作人；兜底任务写 0（与 refund_operator 的约定一致）',
    `reason`              VARCHAR(200)          DEFAULT NULL COMMENT '重新结账原因，v1 手动结账时为空',
    `summary_json`        JSON                  DEFAULT NULL COMMENT 'FinanceSummary 全文（六桶 + 渠道汇总 + 勾稽明细）',
    `created_at`          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '结账时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_snapshot_date_version` (`serve_date`, `version`),
    KEY `idx_snapshot_created` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='日结快照（一天一版，重结留旧版）';

-- -----------------------------------------------------------------------------
-- 快照明细（一行一单）
--
-- 只存汇总答不了「那天到底是哪 20 单」—— 订单表的现状早被后续操作改过，
-- 事后补不出来。存明细之后，「切到 v1 查看」看到的才是 v1 那一刻的状态，
-- 否则版本切换只是个装饰品（点得动，看到的还是现在）。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `finance_snapshot_order` (
    `id`            BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `snapshot_id`   BIGINT      NOT NULL COMMENT '所属快照版本',
    `order_id`      BIGINT      NOT NULL COMMENT '订单主键',
    `order_no`      VARCHAR(32) NOT NULL COMMENT '订单号快照',
    `total_amount`  INT         NOT NULL DEFAULT 0 COMMENT '金额（分）',
    `status`        VARCHAR(24) NOT NULL COMMENT '结账那一刻的订单状态',
    `pay_status`    VARCHAR(16) NOT NULL COMMENT '结账那一刻的收款状态',
    `refund_amount` INT         NOT NULL DEFAULT 0 COMMENT '结账那一刻的实际退款额（分）',
    `pay_method`    VARCHAR(64)          DEFAULT NULL COMMENT '结账那一刻的收款方式',
    -- 下面两列是优惠券同轮补的：不补的话切到历史版本看到的是「这单 15 元」，
    -- 而当时页面明明写 12 元 —— 版本下拉就成了装饰，这正是单独存明细要避免的事
    `discount_amount` INT       NOT NULL DEFAULT 0 COMMENT '结账那一刻的优惠金额（分）',
    `received_amount` INT                DEFAULT NULL COMMENT '结账那一刻的实收金额（分）；为空表示当时未填，按 total_amount 对待',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_snapshot_order` (`snapshot_id`, `order_id`),
    KEY `idx_snapshot_order_no` (`order_no`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='日结快照明细（一单一行）';

-- -----------------------------------------------------------------------------
-- 结账后的差异调整
--
-- 分两档：surcharge（补收，欠 → 收，不弹框，系统自动标）与
-- correct（改账：回退、退款额变、方式变、订单被取消/拒单，强制填原因）。
-- 分档不是为某个钟点打的补丁 —— 结账之后世界还在变，跟几点结无关。
--
-- snapshot_id 决定归属：v1 期间产生的调整挂在 v1 上，重结成 v2 之后
-- 新调整挂 v2。删除版本时一起走，查询时天然按版本分组。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `finance_snapshot_adjust` (
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `snapshot_id`  BIGINT       NOT NULL COMMENT '归属的快照版本（当时最新的一版）',
    `serve_date`   DATE         NOT NULL COMMENT '供餐日，冗余便于按日查',
    `order_id`     BIGINT       NOT NULL COMMENT '订单主键',
    `order_no`     VARCHAR(32)  NOT NULL COMMENT '订单号快照',
    `field`        VARCHAR(32)  NOT NULL COMMENT '变化字段：pay_status/refund_amount/pay_method/status',
    `before_value` VARCHAR(64)           DEFAULT NULL COMMENT '原值',
    `after_value`  VARCHAR(64)           DEFAULT NULL COMMENT '新值',
    `tag`          VARCHAR(16)  NOT NULL COMMENT 'surcharge 补收 / correct 改账',
    `reason`       VARCHAR(200)          DEFAULT NULL COMMENT '原因；correct 档必填，surcharge 档为空',
    `operator_id`  BIGINT       NOT NULL DEFAULT 0 COMMENT '操作人，系统为 0',
    `created_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',
    PRIMARY KEY (`id`),
    KEY `idx_adjust_snapshot` (`snapshot_id`),
    KEY `idx_adjust_date` (`serve_date`),
    KEY `idx_adjust_order_no` (`order_no`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='结账后的差异调整（补收 / 改账）';

-- -----------------------------------------------------------------------------
-- 20. 优惠券模板 coupon（见 优惠券需求.md）
--
-- 券**模板**：一种券一行。「满减 / 无门槛直减 / 折扣」在业务上三个名字，
-- 在数据上只有两个参数：threshold_amount（门槛，0 = 无门槛）与
-- deduction_mode（AMOUNT 固定额 / RATE 折扣率）。分三张表等于把
-- 状态机、锁放、发放、核销、对账整套抄三遍，抄三遍迟早漏改一份。
--
-- grant_type 只回答「这张券**有没有**自动发放规则」（本期只有 MANUAL），
-- **不约束每一张券是谁发的** —— 设了自动规则的券，商家照样可以手动补发，
-- 来路记在 user_coupon.operator_id。这两件事曾被写成必须一致，那是个自造的死结：
-- 手动补发一张自动券时，填模板值会与系统已发的那张撞 grant_key，填实际值又违反一致性。
--
-- issued_qty 是「已发出」的计数列，发放时条件更新：
--   UPDATE coupon SET issued_qty = issued_qty + N
--    WHERE id = ? AND (total_qty = 0 OR issued_qty + N <= total_qty)
-- 影响行数 = 0 即超量，整批拒绝（不做部分发放，否则商家不知道到底差几张）。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `coupon` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `name`                VARCHAR(50)  NOT NULL COMMENT '券名，用户端原样展示；系统不自动拼接',
    `deduction_mode`      VARCHAR(16)  NOT NULL COMMENT 'AMOUNT 固定金额 / RATE 折扣率',
    `threshold_amount`    INT          NOT NULL DEFAULT 0 COMMENT '门槛（分），0 = 无门槛；只为 0 时才是直减券',
    `discount_amount`     INT                   DEFAULT NULL COMMENT '固定减免（分），AMOUNT 时必填 > 0',
    `discount_percent`    INT                   DEFAULT NULL COMMENT '折扣率，90 = 9 折，取值 1~99；RATE 时必填',
    `max_discount_amount` INT                   DEFAULT NULL COMMENT '折扣券封顶（分），为空 = 不封顶',
    `scope_type`          VARCHAR(16)  NOT NULL DEFAULT 'ALL' COMMENT 'ALL 全部商品 / CATEGORY 指定分类',
    `scope_values`        VARCHAR(200)          DEFAULT NULL COMMENT '分类字典**存值**逗号分隔（bento,homemade），不存项 ID',
    `total_qty`           INT          NOT NULL DEFAULT 0 COMMENT '发行总量（张），0 = 不限',
    `issued_qty`          INT          NOT NULL DEFAULT 0 COMMENT '已发出张数，发放时条件更新',
    `per_user_limit`      INT          NOT NULL DEFAULT 0 COMMENT '每人限领（张），0 = 不限；按「持有且未过期未撤回」计',
    `valid_type`          VARCHAR(16)  NOT NULL COMMENT 'FIXED 固定起止 / RELATIVE 领取后生效（可延迟 delay_days 天）',
    `valid_start`         DATETIME              DEFAULT NULL COMMENT 'FIXED 起，可带时分秒；留空取领取日 00:00:00（配置页默认预填 00:00:00）',
    `valid_end`           DATETIME              DEFAULT NULL COMMENT 'FIXED 止，可带时分秒；留空取领取日 23:59:59（配置页默认预填 23:59:59）',
    `duration_value`      INT                   DEFAULT NULL COMMENT 'RELATIVE 用：**生效后** N 个 duration_unit 有效。DAY 取 1~365（终点第 N 天 23:59:59）/ HOUR 取 1~168（终点 start_at + N 小时，不减 1 秒）',
    `duration_unit`       VARCHAR(8)   NOT NULL DEFAULT 'DAY' COMMENT 'DAY 天 / HOUR 小时。取值大写在 service 入口归一化。**起点归零 + 终点减一秒只在 DAY 成立**：HOUR 的 start_at 保留领取时刻到秒',
    `delay_days`          INT          NOT NULL DEFAULT 0 COMMENT 'RELATIVE 的生效延迟天数：0 = 领取即生效，1~365，按自然日计。只决定哪天开始能用，不吃 duration_value 的时长；可与 HOUR 组合（起点 = 领取时刻 + D 天）；FIXED 恒 0',
    `grant_type`          VARCHAR(16)  NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL 无自动规则（本期唯一）/ NEWBIE / ORDER_COUNT（后两个未实现）',
    `status`              VARCHAR(16)  NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT 草稿 / ACTIVE 进行中 / STOPPED 已停发。停发只影响新发放，已发出的券照常可用',
    `remark`              VARCHAR(200)          DEFAULT NULL COMMENT '内部备注，用户端不可见',
    `created_by`          BIGINT                DEFAULT NULL COMMENT '创建人 userId',
    `created_at`          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_coupon_status_grant` (`status`, `grant_type`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='优惠券模板';

-- -----------------------------------------------------------------------------
-- 21. 用户券 user_coupon（见 优惠券需求.md 第四章）
--
-- 券的**实例**：一张券发给一个人一行。状态机、锁放、核销都在这里。
--
-- 状态机五个态，后三个是终态、**不能改回 UNUSED**：
--   UNUSED 可用 → LOCKED 被订单占用 → USED 已核销
--                                  ↘ （订单取消/拒单）回 UNUSED，或（固定期券已过节）EXPIRED
--   UNUSED → EXPIRED（过期任务）/ REVOKED（商家撤回）
-- 要补偿用户就再发一张新的：改状态会让「这张券到底何时被用掉」永久失真。
--
-- grant_key 唯一键是发放幂等的**唯一依靠**（双击「发放」只落一行）。
-- 它的前缀由**发起者**决定，与模板 grant_type 无关：
--   商家手动发  manual:{couponId}:{batchNo}:{userId}   ← 同批同人只一行
--   系统自动发  newbie:{couponId}:{userId} / count:{couponId}:{userId}:{周期键}  ← 本期不产生
--
-- start_at / expire_at 在发放时算好写死，判定只看这两列、不回查模板：
-- 模板改了有效期时长或延迟天数，已发出的券不受影响 —— 这也是「把模板 valid_end 改到昨天」
-- 只危害**之后发的券**（发出来就是过去时刻）、不危害已发券的原因。
--   FIXED         start_at = valid_start             expire_at = valid_end
--   RELATIVE+DAY  start_at = (领取日 + D) 00:00:00   expire_at = start_at + N 天 − 1 秒
--   RELATIVE+HOUR start_at = 领取时刻 + D 天         expire_at = start_at + N 小时（不减 1 秒）
-- 「起点归零 + 终点减一秒」只在 DAY 成立：HOUR 归零会让下午领的 2 小时券发出来就过期。
-- **退回一律不改这两列**（v3.107）：expire_at > now 原样回 UNUSED，<= now 直接 EXPIRED。
-- 曾按「顺延被锁定的时长」写过，等于每取消一次白赚一段时间，反复下单-取消就是无限续命。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_coupon` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `coupon_id`      BIGINT      NOT NULL COMMENT '所属模板',
    `user_id`        BIGINT      NOT NULL COMMENT '归属用户；顾客与商家账号都可以',
    `status`         VARCHAR(16) NOT NULL DEFAULT 'UNUSED' COMMENT 'UNUSED/LOCKED/USED/EXPIRED/REVOKED；后三个终态不可逆',
    `received_at`    DATETIME    NOT NULL COMMENT '发放时刻',
    `start_at`       DATETIME    NOT NULL COMMENT '生效时刻，发放时算好写死：FIXED=valid_start / RELATIVE+DAY=(领取日+D) 00:00 / RELATIVE+HOUR=领取时刻+D 天。未到这一刻即「未生效」：不能锁券、不进可用列表、不计角标',
    `expire_at`      DATETIME    NOT NULL COMMENT '到期时刻，发放时算好写死：FIXED=valid_end / RELATIVE+DAY=start_at+N 天−1 秒 / RELATIVE+HOUR=start_at+N 小时；判定只看 start_at / expire_at 两列',
    `grant_key`      VARCHAR(80) NOT NULL COMMENT '发放幂等键，唯一。前缀由发起者决定，与模板 grant_type 无关',
    `batch_no`       VARCHAR(32)          DEFAULT NULL COMMENT '手动发券批次号；一次提交一个',
    `lock_order_id`  BIGINT               DEFAULT NULL COMMENT '占用它的订单；UNUSED 时为空',
    `locked_at`      DATETIME             DEFAULT NULL COMMENT '锁定时刻；**不再参与有效期计算**（v3.107 起退回不顺延），保留作审计与排查',
    `used_order_id`  BIGINT               DEFAULT NULL COMMENT '核销的订单',
    `used_at`        DATETIME             DEFAULT NULL COMMENT '核销时刻',
    `released_count` INT         NOT NULL DEFAULT 0 COMMENT '被退回次数；仅观测用，不参与任何校验',
    `operator_id`    BIGINT      NOT NULL DEFAULT 0 COMMENT '这一张券**谁发的**：0 = 系统，非 0 = 商家 user_id（同时是撤回操作人）。来源只认这一列',
    `revoke_reason`  VARCHAR(200)         DEFAULT NULL COMMENT '撤回原因（内部可见，不发给用户）；仅撤回时写入，其余状态为空',
    `created_at`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_coupon_grant` (`grant_key`),
    KEY `idx_uc_user_status_expire` (`user_id`, `status`, `expire_at`),
    KEY `idx_uc_coupon_status` (`coupon_id`, `status`),
    KEY `idx_uc_lock_order` (`lock_order_id`),
    KEY `idx_uc_status_expire` (`status`, `expire_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='用户券实例（状态机与锁放）';

-- -----------------------------------------------------------------------------
-- 定时任务执行记录（P0-4）
--
-- 为什么成功也记：只记失败的话，唯一能证明「它跑过」的只有 logs/ 里的文本，
-- 而文本会被轮转、也拿不到「影响了几行」。表里没有记录 = 没人知道它今天跑没跑。
--
-- 为什么记 instance：现在是单实例，但「这条记录是谁写的」在排查
-- 「两台机器各跑了一遍」这类问题时是唯一线索。字段便宜，后补很贵。
--
-- 为什么没有 fail_streak 列：「连续失败几次」是查询时的派生结论（从最新往回数），
-- 存成列就要在每次插入时维护一致，反而多一个可能出错的地方。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `task_run_log` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `task_code`     VARCHAR(64)  NOT NULL COMMENT '任务标识，与 TaskDef 的 code 一致',
    `trigger_type`  VARCHAR(16)  NOT NULL COMMENT 'schedule 定时触发 / manual 手动执行',
    `operator_id`   BIGINT       NOT NULL DEFAULT 0 COMMENT '手动执行的操作人；定时为 0',
    `started_at`    DATETIME     NOT NULL COMMENT '开始时间',
    `finished_at`   DATETIME     NOT NULL COMMENT '结束时间',
    `duration_ms`   INT          NOT NULL DEFAULT 0 COMMENT '耗时（毫秒）',
    `result`        VARCHAR(16)  NOT NULL COMMENT 'success / fail',
    `affected_rows` INT          NOT NULL DEFAULT 0 COMMENT '影响行数（释放份数 / 关单数 / 结账天数 / 删除条数）',
    `error_msg`     VARCHAR(500)          DEFAULT NULL COMMENT '失败原因，截断 500 字',
    `instance`      VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '执行实例（主机名:PID）',
    PRIMARY KEY (`id`),
    KEY `idx_task_started` (`task_code`, `started_at`),
    KEY `idx_task_result` (`result`, `started_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='定时任务执行记录（成功也记，用于证明跑过与判定超期）';

SET FOREIGN_KEY_CHECKS = 1;
