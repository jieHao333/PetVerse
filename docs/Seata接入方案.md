# PetVerse 微服务版 Seata 分布式事务接入方案

> 决策：微服务版本引入 **Seata 2.5.0 AT 模式**，覆盖"下单扣库存 + 跨服务核销优惠券"这一条跨库写入链路。
> 单体版（PetVerseSingle）**不接入**——单库单数据源，本地事务足够（见文末"边界"）。

---

## 一、范围：哪些链路进全局事务，哪些不进

| 链路 | 是否跨库写入 | 处理方式 |
|---|---|---|
| 下单（shop：扣库存 + 建单 → promotion：核销券） | ✅ 是 | **Seata 全局事务**（本文重点） |
| 取消订单 / 超时取消（shop 回补库存 → promotion 退券） | ✅ 是 | 保持现状：退券失败只记日志，由订单超时链路兜底；不套全局事务（取消不能因为促销服务抖动而失败） |
| 商家审批通过 → 用户角色升级 | ❌ 否 | 已经是 MQ 事件 + 消费重试（最终一致），**不要改回同步调用** |
| 发布动态 → 宠物经验 / ES 索引 | ❌ 否 | MQ 事件 + 幂等消费 |
| 点赞 → 计数 / 通知 / 埋点 | ❌ 否 | Redis 缓冲 + 定时落库 |
| 领券（Redis Lua 扣减 → MQ 落库） | ⚠️ 跨存储 | **Seata 管不到 Redis**，属于另一类问题（见第六节第 4 条） |

一句话：**Seata 只解决"多个 MySQL 库之间要么全成功要么全回滚"，解决不了 MQ 丢消息、Redis 与 DB 不一致、外部 HTTP 调用不可回滚。** 这些仍然要靠幂等 + 补偿 + 对账。

## 二、版本与依赖

| 项 | 取值 | 说明 |
|---|---|---|
| 客户端 | `org.apache.seata:seata-spring-boot-starter:2.5.0` | Apache 版；2.4.0 起 groupId 从 `io.seata` 迁移为 `org.apache.seata`，包名同步变为 `org.apache.seata.*` |
| 服务端 | `apache/seata-server:2.5.0` | 单机 file 存储，TC 端口 8091；**2.4 起没有内置控制台**（已拆到独立的 namingserver），不要再找 7091 |
| JDK | 21 | 2.5.0 支持 8/17/21 |

**兼容性已验证**（不是猜的）：解包 `seata-spring-autoconfigure-core-2.5.0.jar` 确认存在
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，
内容为 `SeataCoreAutoConfiguration`——Spring Boot 3 只认这个文件，不认旧的 `spring.factories`，
所以能自动装配；同时 `META-INF/spring.factories` 也保留，向下兼容。

⚠️ **不要同时引入 `com.alibaba.cloud:spring-cloud-starter-alibaba-seata`。**
SCA 2023.0.3.4 的 BOM 管理的是旧 `io.seata:seata-spring-boot-starter`（1.x/2.0，包名 `io.seata.*`），
与 `org.apache.seata` 包名不同，混用会出现 `ClassNotFoundException: io.seata.core.context.RootContext`
或者两个 `GlobalTransactionScanner` 同时注册、事务被拦截两次。本项目只引 Apache 版。

## 三、链路与角色

```text
        ┌──────────────────────────── Seata Server（TC）────────────────────────────┐
        │  global_table：全局事务会话    branch_table：分支    lock_table：全局行锁     │
        │  唯一对外端口 8091（file 存储，无控制台）                                  │
        └───────────▲──────────────────────────────────────────▲────────────────────┘
                    │ ①begin / ④commit|rollback               │ ②register branch / ③report
                    │                                        │
  HTTP  ──►  shop-service（TM + RM）  ──Feign(TX_XID)──►  promotion-service（RM）
             本地：product 库存、shop_order          本地：user_coupon 核销
             undo_log：前镜像/后镜像                   undo_log：前镜像/后镜像
```

- **TM**：`@GlobalTransactional` 标注的方法（`OrderServiceImpl#createOrder`），负责向 TC 开启/提交/回滚全局事务。
- **RM**：两边的数据源都被 Seata 代理，每条 DML 都记录 `undo_log` 并向 TC 注册分支。
- **XID**：TM 生成后放在 `RootContext`（ThreadLocal），跨服务靠 HTTP 头 `TX_XID` 传递——**这是最容易断的一环，本项目已显式处理**。

## 四、已完成的改动

### 4.1 依赖

| 文件 | 改动 |
|---|---|
| `pom.xml` | 新增 `<seata.version>2.5.0</seata.version>`；`dependencyManagement` 增加 `org.apache.seata:seata-spring-boot-starter` |
| `shop-service/pom.xml` | 引入 seata starter（TM + RM） |
| `promotion-service/pom.xml` | 引入 seata starter（仅 RM） |
| `petverse-common/pom.xml` | 引入 seata starter 但标 `<optional>true</optional>`，仅供 XID 透传类编译，不传染给其余服务 |

其余服务（user / pet / space / social / remark / data / gateway）**不加依赖**，也不需要 `undo_log`。

### 4.2 XID 跨服务透传（`petverse-common`）

| 类 | 作用 |
|---|---|
| `common/tx/SeataXidPropagation` | Feign `RequestInterceptor`：出站把 `RootContext.getXID()` 写入 `TX_XID` 头 |
| `common/tx/SeataXidWebConfig` | `WebMvcConfigurer`：注册入站拦截器，`order(-100)` 排在身份拦截器之前 |
| `SeataXidPropagation.SeataXidInterceptor` | 入站 `preHandle` 绑定 XID，`afterCompletion` 解绑（防 Tomcat 线程复用串号） |

两处都加了 `@ConditionalOnClass(RootContext.class)`，未引 Seata 的服务自动跳过，不会 NoClassDefFound。

为什么要手写而不是靠 Seata 自带：OpenFeign 4.x + Boot 3 下 Seata 的 Feign 集成是否被激活取决于自动配置
是否命中，不确定；而 `TX_XID` 头是官方约定，手写 40 行即可确定生效，且与 Seata 自带拦截器重复绑定是幂等的。

### 4.3 全局事务注解

`shop-service/.../service/impl/OrderServiceImpl.java`

```java
@GlobalTransactional(name = "petverse:order:create", rollbackFor = Exception.class)
@Transactional(rollbackFor = Exception.class)
public OrderVO createOrder(Long userId, OrderCreateDTO dto) { ... }
```

`buyNow` 同样处理。两个注解同时保留是刻意的：

- `@GlobalTransactional` 负责跨库协调；
- `@Transactional` 负责 `SEATA_ENABLED=false` 时退化为本地事务（本地开发没起 TC 也能跑）。
- Seata 的拦截器优先级最高，保证全局事务在外、本地事务在内，不会出现"本地先提交、全局再回滚"的错序。

### 4.4 表结构

`shop-service/src/main/resources/db/schema.sql`、`promotion-service/src/main/resources/db/schema.sql` 各追加一张 `undo_log`
（字段必须与官方一致，`context` 列从 1.5 起就必需，不能省）。存量库手工执行：

```sql
CREATE TABLE IF NOT EXISTS undo_log
(
    branch_id     BIGINT       NOT NULL,
    xid           VARCHAR(128) NOT NULL,
    context       VARCHAR(128) NOT NULL,
    rollback_info LONGBLOB     NOT NULL,
    log_status    INT          NOT NULL,
    log_created   DATETIME(6)  NOT NULL,
    log_modified  DATETIME(6)  NOT NULL,
    UNIQUE KEY ux_undo_log (xid, branch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT ='Seata AT 回滚日志';
```

### 4.5 配置

`nacos-config/shop-service.yml`、`nacos-config/promotion-service.yml` 各增加一段 `seata:`（详见文件内注释）。
关键项：

```yaml
seata:
  enabled: ${SEATA_ENABLED:true}        # 没有 TC 时置 false，注解退化为本地事务
  tx-service-group: petverse_tx_group
  service:
    vgroup-mapping: { petverse_tx_group: default }
    grouplist: { default: "${SEATA_SERVER_ADDR:127.0.0.1:8091}" }
  registry: { type: file }
  config: { type: file }
  data-source-proxy-mode: AT
```

**为什么用 file 注册而不是 Nacos 注册**：TC 单实例时，Nacos 注册会把**容器 IP** 下发，而 Docker Desktop 的容器 IP
在宿主机上不可路由——本地起服务（不走 compose）就会连不上 TC。用 `grouplist` + 环境变量，两套环境都能连通：

| 运行方式 | `SEATA_SERVER_ADDR` |
|---|---|
| `docker compose -f docker-compose.micro.yml` | `seata-server:8091`（已在 `x-java-env` 注入） |
| 本机跑 jar，TC 在 docker | `127.0.0.1:8091`（默认值，无需配置） |

后期要上 TC 集群再换 Nacos 注册：

```yaml
seata:
  registry:
    type: nacos
    nacos: { application: seata-server, server-addr: ${NACOS_SERVER_ADDR:localhost:8848}, group: SEATA_GROUP }
```

### 4.6 部署

`docker-compose.micro.yml` 新增 `seata-server` 服务 + `seata-data` / `seata-logs` 卷，**直接使用镜像自带的
`application.yml`**（file 存储、端口 8091），只通过环境变量 `STORE_MODE` 和卷挂载做微调。

> ⚠️ 不要挂载自定义 `application.yml` 覆盖它。镜像默认配置里有 `spring.main.web-application-type: none`，
> 一旦被覆盖，Spring 会误判成 Servlet 应用，而 seata-server 不带 tomcat，启动即报
> `No qualifying bean of type 'ServletWebServerFactory'` 并无限重启。

```bash
docker compose -f docker-compose.micro.yml up -d --build
```

启动顺序由 compose 的依赖保证：

```
mysql → mysql-init（建库 + 建 undo_log）┐
                                        ├→ shop-service / promotion-service → 网关 / 前端
seata-server（healthcheck 探 8091）─────┘
nacos → nacos-init（下发配置）──┘
```

**关键：Seata 的 TM 在启动时就会连 TC。** `GlobalTransactionScanner#afterPropertiesSet` →
`TMClient.init` → `initReconnect`，连不上直接抛 `BeanCreationException`，整个应用起不来（不是"启动后
第一次下单才失败"）。所以 shop-service / promotion-service 必须 `depends_on: seata-server: condition: service_healthy`，
这也是给 TC 加 healthcheck 的原因。

### 4.7 实测踩到的问题（已修）

| 现象 | 原因 | 处理 |
|---|---|---|
| `seata-server` 无限重启，日志 `No qualifying bean of type 'ServletWebServerFactory'` | 自定义 `application.yml` 覆盖了镜像默认配置，丢了 `spring.main.web-application-type: none` | 删掉挂载，用镜像默认配置；`seata-config/` 目录已删除 |
| 找不到 7091 控制台 | Seata 2.4 起控制台已拆到独立 namingserver，seata-server 镜像不含 web 控制台 | 直接删掉 7091 的端口映射与文档描述 |
| shop-service 启动即失败：`can not connect to [xxx:8091]` | TM 启动时强制连 TC，且服务启动先于 TC 健康 | 给 TC 加 healthcheck，两个服务 `depends_on: service_healthy` |
| 网关返回 503 | 上面三条导致两个服务没注册到 Nacos，网关拿不到实例 | 服务起来并注册后自动恢复，`/api/shop/**`、`/api/promotion/**` 正常 |


## 五、验证：怎么证明它真的生效

只看"下单成功"证明不了任何事，必须**故意让它失败**：

1. **看 XID 是否串起来了**。下单后查日志，shop 与 promotion 打出的 `xid` 必须是同一个：
   ```bash
   docker compose -f docker-compose.micro.yml logs shop-service | grep -i "xid"
   docker compose -f docker-compose.micro.yml logs promotion-service | grep -i "xid"
   ```
   建议在 `createOrder` 里临时加一行 `log.info("全局事务 XID={}", RootContext.getXID());`。

2. **看回滚是否真的把券还回去了**。在 `buildOrder` 核销券成功之后、方法返回之前临时抛一个异常：
   ```java
   if (userCouponId != null) {
       Result<Void> writeOff = promotionFeignClient.writeOffCoupon(List.of(userCouponId));
       if (...) throw ...;
       throw new IllegalStateException("故意失败，验证全局回滚");  // 临时加
   }
   ```
   期望：接口返回失败；`shop_order` 没多出记录、`product.stock` 恢复原值、`user_coupon.status` 仍是 1（未使用）。
   **验证完记得删掉这行。**

3. **看分支是否注册**。本镜像没有控制台，看 TC 日志：
   ```bash
   docker compose -f docker-compose.micro.yml logs seata-server | grep -iE "register|branch|global"
   ```
   下单时能看到 branch register 记录，全局事务名是 `petverse:order:create`。
   也可以直接查两边的 `undo_log`：分支提交后会有对应 `xid` 的行（未回滚的由 TC 定时清理）。

4. **看库里是否真的回滚**（最硬的证据）。接着第 2 步，回滚后再查：
   ```sql
   SELECT id, status, used_time FROM petverse_promotion.user_coupon WHERE id = <券ID>;
   SELECT stock FROM petverse_shop.product WHERE id = <商品ID>;
   SELECT COUNT(*) FROM petverse_shop.shop_order WHERE user_coupon_id = <券ID>;
   ```
   三行分别是：券仍为未使用、库存回补、订单不存在。

   补充：回滚过的分支在 `undo_log` 里能查到对应 `xid` 且 `log_status=1`；正常提交的分支由 TC 按
   `log-save-days` 定期清理，不要指望提交后还能查到。

## 六、六个必须知道的坑

1. **`@GlobalTransactional` 必须是最外层方法，且不能自调用**。
   `createOrder` 内部调 `this.buildOrder(...)` 是同一个类的自调用，`buildOrder` 上的注解不会生效——所以注解只能放在
   Controller 直接调到的那一层。这也是本项目把注解放在 `createOrder` / `buyNow` 而不是 `buildOrder` 的原因。

2. **全局锁会让热点行串行化**。AT 在分支提交时对修改的行加全局锁，同一商品的并发下单从"行锁排队"变成
   "全局锁排队"，QPS 会明显下降。本项目下单量级无所谓，但如果要做秒杀，应当把库存改成 Redis 预扣 + 异步落库，
   而不是硬扛 AT 全局锁。

3. **不可回滚的操作不能放在全局事务里**：OSS 上传、Redis 写入、发 MQ、调第三方支付。
   本项目下单链路里没有这些（券在 MySQL、库存在 MySQL），这是能直接套 AT 的前提。
   反过来，`领券` 走的是 Redis Lua 扣减 + MQ 落库，**Seata 完全管不到**，仍需补偿任务。

4. **MQ 事件与全局事务是两套语义**。`publishAfterCommit` 在**本地事务提交**时触发，而 AT 的本地提交发生在
   全局提交之前。若全局随后回滚，这条消息已经发出去了。本项目里它是订单超时延迟消息，消费者按订单状态幂等，
   订单被回滚后消息到达会被直接跳过——**无害，但要知道它不是原子的**。要严格对齐就得用本地消息表（见
   `docs/分布式事务实现方案.md` 的 outbox 部分，两者互补，不冲突）。

5. **AT 保证"回到之前"，不保证业务幂等**。回滚是把库存加回去、把券改回未使用，如果业务本身重复执行会出错
   （比如重复核销），该幂等还是得自己做。现有 `writeOffCoupon` / `refundCoupon` 都是条件更新，勉强够用。

6. **AT 依赖主键和可解析的 SQL**。`product` 库存扣减用的是
   `UPDATE product SET stock = stock - ? WHERE id = ? AND stock >= ?`，Seata 需要能反查出受影响行的主键才能构建
   前镜像——本项目的更新都带主键条件，没问题；但如果哪天写了不带主键的批量 `UPDATE ... WHERE status = 1`，
   回滚会失败并抛 `Cannot found valid primary key`。

## 七、回退

| 场景 | 操作 |
|---|---|
| 本地开发没起 TC | `SEATA_ENABLED=false`，`@GlobalTransactional` 失效，退化为本地事务，其它功能不受影响 |
| 想彻底撤掉 | 删掉三个 pom 里的依赖 + 两个 `@GlobalTransactional`；`undo_log` 表留着不影响业务 |

## 八、边界：单体版为什么不接入

`PetVerseSingle` 把 6 个库合并为单库 `petverse`（单数据源、单 `DataSourceTransactionManager`），
`OrderServiceImpl` 直接本地调用 `userCouponService.writeOffCoupon(...)`，核销与建单天然在同一个 `@Transactional` 里。
引入 Seata 只会多一个 TC 依赖和一套 undo_log，没有任何收益，**因此单体版不做任何改动**。
