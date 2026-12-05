-- petverse_promotion 数据库初始化脚本
-- CREATE DATABASE IF NOT EXISTS petverse_promotion DEFAULT CHARSET utf8mb4;

-- 促销活动（形式多种多样，例如优惠券；当前预留扩展）
CREATE TABLE IF NOT EXISTS promotion
(
    id          BIGINT       NOT NULL COMMENT '主键(雪花ID)',
    name        VARCHAR(50)  DEFAULT NULL COMMENT '活动名称',
    type        TINYINT      DEFAULT 1 COMMENT '活动类型 1-优惠券 2-分销',
    hot         TINYINT      DEFAULT 0 COMMENT '是否热门活动 0-否 1-是',
    begin_time  DATETIME     DEFAULT NULL COMMENT '活动开始时间',
    end_time    DATETIME     DEFAULT NULL COMMENT '活动结束时间',
    create_time DATETIME     DEFAULT NULL COMMENT '创建时间',
    update_time DATETIME     DEFAULT NULL COMMENT '更新时间',
    deleted     TINYINT      DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='促销活动';

-- 优惠券（规则信息，金额字段单位为分）
CREATE TABLE IF NOT EXISTS coupon
(
    id                 BIGINT       NOT NULL COMMENT '主键(雪花ID)',
    `name`             VARCHAR(20)  NOT NULL COMMENT '优惠券名称',
    type               TINYINT      DEFAULT 1 COMMENT '优惠券类型 1-普通券(保留)',
    discount_type      TINYINT      NOT NULL COMMENT '折扣类型 1-每满减 2-折扣 3-无门槛 4-满减',
    `specific`         TINYINT      DEFAULT 0 COMMENT '是否限定使用范围 0-否 1-是',
    discount_value     INT          NOT NULL COMMENT '折扣值：满减为抵扣金额(分)，打折为折扣率(80表示8折)',
    threshold_amount   INT          DEFAULT 0 COMMENT '使用门槛(分)，0表示无门槛',
    max_discount_amount INT         DEFAULT 0 COMMENT '最高优惠金额(分)，0表示无限制',
    obtain_way         TINYINT      NOT NULL COMMENT '获取方式 1-手动领取 2-兑换码',
    issue_begin_time   DATETIME     DEFAULT NULL COMMENT '开始发放时间',
    issue_end_time     DATETIME     DEFAULT NULL COMMENT '结束发放时间',
    term_days          INT          DEFAULT 0 COMMENT '有效期天数，0表示指定有效期',
    term_begin_time    DATETIME     DEFAULT NULL COMMENT '有效期开始时间',
    term_end_time      DATETIME     DEFAULT NULL COMMENT '有效期结束时间',
    status             TINYINT      DEFAULT 1 COMMENT '状态 1-待发放 2-未开始 3-发放中 4-已结束 5-暂停',
    total_num          INT          NOT NULL DEFAULT 1 COMMENT '总数量，不超过5000',
    issue_num          INT          DEFAULT 0 COMMENT '已发行数量，用于判断是否超发',
    used_num           INT          DEFAULT 0 COMMENT '已使用数量',
    user_limit         INT          DEFAULT 1 COMMENT '每人限领数量',
    ext_param          VARCHAR(255) DEFAULT NULL COMMENT '拓展参数(保留)',
    create_time        DATETIME     DEFAULT NULL COMMENT '创建时间',
    update_time        DATETIME     DEFAULT NULL COMMENT '更新时间',
    deleted            TINYINT      DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id),
    KEY idx_status (status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='优惠券';

-- 优惠券作用范围（分类或指定商品）
CREATE TABLE IF NOT EXISTS coupon_scope
(
    id        BIGINT   NOT NULL AUTO_INCREMENT COMMENT '主键(自增)',
    type      TINYINT  DEFAULT 1 COMMENT '范围类型 1-商品分类 2-指定商品',
    coupon_id BIGINT   NOT NULL COMMENT '优惠券id',
    biz_id    BIGINT   NOT NULL COMMENT '范围业务id（分类id或商品id）',
    PRIMARY KEY (id),
    KEY idx_coupon_id (coupon_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='优惠券作用范围';

-- 用户优惠券（领取记录，真正使用的优惠券信息）
CREATE TABLE IF NOT EXISTS user_coupon
(
    id              BIGINT   NOT NULL COMMENT '主键(雪花ID)',
    user_id         BIGINT   NOT NULL COMMENT '优惠券拥有者',
    coupon_id       BIGINT   NOT NULL COMMENT '优惠券模板id',
    term_begin_time DATETIME DEFAULT NULL COMMENT '有效期开始时间',
    term_end_time   DATETIME DEFAULT NULL COMMENT '有效期结束时间',
    used_time       DATETIME DEFAULT NULL COMMENT '使用时间（核销时间）',
    status          TINYINT  DEFAULT 1 COMMENT '状态 1-未使用 2-已使用 3-已过期',
    create_time     DATETIME DEFAULT NULL COMMENT '创建时间',
    update_time     DATETIME DEFAULT NULL COMMENT '更新时间',
    deleted         TINYINT  DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id),
    KEY idx_user_id (user_id),
    KEY idx_coupon_id (coupon_id),
    KEY idx_user_status (user_id, status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='用户优惠券';

-- 兑换码（主键为全局递增序列号，兑换码由序列号+优惠券id编码混淆生成）
CREATE TABLE IF NOT EXISTS exchange_code
(
    id                 INT      NOT NULL COMMENT '兑换码序列号(Redis自增生成)',
    code               VARCHAR(10) NOT NULL COMMENT '兑换码(Base32编码)',
    status             TINYINT  DEFAULT 1 COMMENT '状态 1-待兑换 2-已兑换 3-兑换活动已结束',
    user_id            BIGINT   DEFAULT NULL COMMENT '兑换人',
    type               TINYINT  DEFAULT 1 COMMENT '兑换类型 1-优惠券(保留)',
    exchange_target_id BIGINT   NOT NULL COMMENT '兑换目标id（优惠券id）',
    create_time        DATETIME DEFAULT NULL COMMENT '创建时间',
    expired_time       DATETIME DEFAULT NULL COMMENT '兑换码过期时间',
    update_time        DATETIME DEFAULT NULL COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_target_status (exchange_target_id, status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='兑换码';

-- =============================================================
-- 营销活动（限时折扣 / 满减 / 秒杀三类共用）
-- 新建独立表而非扩展 promotion：promotion 表 type 语义为 1-优惠券 2-分销，
-- 且单体版没有该表，扩展会带来语义冲突与两套迁移
-- =============================================================
CREATE TABLE IF NOT EXISTS activity
(
    id              BIGINT        NOT NULL COMMENT '主键(雪花ID)',
    `name`          VARCHAR(50)   NOT NULL COMMENT '活动名称',
    type            TINYINT       NOT NULL COMMENT '活动类型 1-限时折扣 2-满减 3-秒杀',
    status          TINYINT       NOT NULL DEFAULT 0 COMMENT '状态 0-草稿 1-已发布 2-进行中 3-已结束 4-已下线',
    rule_json       VARCHAR(1000) DEFAULT NULL COMMENT '活动规则(type=2满减阶梯)，如 {"tiers":[{"threshold":20000,"discount":3000}]}，金额单位分',
    begin_time      DATETIME      NOT NULL COMMENT '活动开始时间',
    end_time        DATETIME      NOT NULL COMMENT '活动结束时间',
    preheat_seconds INT           NOT NULL DEFAULT 300 COMMENT '提前预热秒数(秒杀用)，默认5分钟',
    join_coupon     TINYINT       NOT NULL DEFAULT 0 COMMENT '是否可叠加优惠券 0-否 1-是',
    limit_per_user  INT           NOT NULL DEFAULT 1 COMMENT '活动级每人每商品限购兜底值',
    hot             TINYINT       DEFAULT 0 COMMENT '是否热门 0-否 1-是',
    banner_url      VARCHAR(255)  DEFAULT NULL COMMENT '活动横幅图(OSS地址)',
    description     VARCHAR(500)  DEFAULT NULL COMMENT '活动说明',
    create_time     DATETIME      DEFAULT NULL COMMENT '创建时间',
    update_time     DATETIME      DEFAULT NULL COMMENT '更新时间',
    deleted         TINYINT       DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id),
    KEY idx_status_time (status, begin_time, end_time),
    KEY idx_type_status (type, status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='营销活动';

-- 活动商品（活动库存独立于 product.stock，秒杀库存泄漏不影响常规售卖）
CREATE TABLE IF NOT EXISTS activity_item
(
    id             BIGINT         NOT NULL COMMENT '主键(雪花ID)',
    activity_id    BIGINT         NOT NULL COMMENT '活动ID',
    product_id     BIGINT         NOT NULL COMMENT '商品ID',
    merchant_id    BIGINT         NOT NULL COMMENT '商家ID(冗余，避免跨库查询)',
    activity_price DECIMAL(10, 2) NOT NULL COMMENT '活动价(元)',
    origin_price   DECIMAL(10, 2) NOT NULL COMMENT '原价快照(元)，用于展示划线价',
    stock          INT            NOT NULL DEFAULT 0 COMMENT '活动库存',
    sold_num       INT            NOT NULL DEFAULT 0 COMMENT '已售数量(DB防超卖兜底依据)',
    limit_per_user INT            NOT NULL DEFAULT 1 COMMENT '每人限购',
    sort           INT            DEFAULT 0 COMMENT '活动页排序，越小越靠前',
    create_time    DATETIME       DEFAULT NULL COMMENT '创建时间',
    update_time    DATETIME       DEFAULT NULL COMMENT '更新时间',
    deleted        TINYINT        DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id),
    UNIQUE KEY uk_activity_product (activity_id, product_id),
    KEY idx_product (product_id),
    KEY idx_activity_sort (activity_id, sort)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='活动商品';

-- 活动下单幂等记录（DB 层保证同一用户同一活动商品只有一笔有效订单）
-- 唯一索引意味着本期秒杀每人每商品限购 1 件；多件需改为累计表 + 行锁累加校验
CREATE TABLE IF NOT EXISTS activity_order_unique
(
    id          BIGINT      NOT NULL COMMENT '主键(雪花ID)',
    activity_id BIGINT      NOT NULL COMMENT '活动ID',
    user_id     BIGINT      NOT NULL COMMENT '用户ID',
    product_id  BIGINT      NOT NULL COMMENT '商品ID',
    order_id    BIGINT      DEFAULT NULL COMMENT '落单成功后回填的订单ID',
    quantity    INT         NOT NULL DEFAULT 1 COMMENT '购买数量',
    token       VARCHAR(64) DEFAULT NULL COMMENT '秒杀令牌(与Redis结果key对应，用于幂等回补)',
    create_time DATETIME    DEFAULT NULL COMMENT '创建时间',
    update_time DATETIME    DEFAULT NULL COMMENT '更新时间',
    deleted     TINYINT     DEFAULT 0 COMMENT '逻辑删除 0-否 1-是',
    PRIMARY KEY (id),
    UNIQUE KEY uk_act_user_product (activity_id, user_id, product_id),
    KEY idx_token (token)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='活动下单幂等记录';

-- =============================================================
-- Seata AT 模式回滚日志表
-- 本服务不发起全局事务，但作为 RM 参与 shop-service 的下单全局事务：
-- user_coupon 的核销写入会在这里留镜像，主事务回滚时据此把券恢复为未使用。
-- =============================================================
CREATE TABLE IF NOT EXISTS undo_log
(
    branch_id     BIGINT       NOT NULL COMMENT '分支事务ID',
    xid           VARCHAR(128) NOT NULL COMMENT '全局事务ID',
    context       VARCHAR(128) NOT NULL COMMENT 'undo_log 序列化方式上下文',
    rollback_info LONGBLOB     NOT NULL COMMENT '回滚信息（行前后镜像）',
    log_status    INT          NOT NULL COMMENT '状态 0-正常 1-已回滚',
    log_created   DATETIME(6)  NOT NULL COMMENT '创建时间',
    log_modified  DATETIME(6)  NOT NULL COMMENT '修改时间',
    UNIQUE KEY ux_undo_log (xid, branch_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='Seata AT 回滚日志';
