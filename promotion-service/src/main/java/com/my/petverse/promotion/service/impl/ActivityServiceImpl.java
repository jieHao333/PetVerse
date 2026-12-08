package com.my.petverse.promotion.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.my.petverse.common.dto.promotion.ActivityDiscountDTO;
import com.my.petverse.common.dto.promotion.ActivityDiscountQueryDTO;
import com.my.petverse.common.dto.promotion.ActivityFormDTO;
import com.my.petverse.common.dto.promotion.ActivityItemFormDTO;
import com.my.petverse.common.dto.promotion.ActivityPageQueryDTO;
import com.my.petverse.common.dto.promotion.OrderProductDTO;
import com.my.petverse.common.dto.promotion.ProductSimpleInfoDTO;
import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.promotion.ActivityItemVO;
import com.my.petverse.common.vo.promotion.ActivityVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.promotion.cache.SeckillStockCache;
import com.my.petverse.promotion.constants.PromotionConstants;
import com.my.petverse.promotion.feign.ShopProductClient;
import com.my.petverse.promotion.mapper.ActivityMapper;
import com.my.petverse.promotion.service.ActivityItemService;
import com.my.petverse.promotion.service.ActivityService;
import com.my.petverse.promotion.strategy.activity.ActivityRuleParser;
import com.my.petverse.promotion.utils.PromotionUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 营销活动服务实现类
 * <p>
 * 三类活动（限时折扣 / 满减 / 秒杀）共用同一套活动模型，区别只在 type：
 * 秒杀活动在发布后会预热 Redis 活动库存，并走「Redis 预扣 + MQ 异步落单」链路；
 * 限时折扣与满减走同步常规下单链路，优惠金额在 shop-service 下单试算时计算
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityServiceImpl extends ServiceImpl<ActivityMapper, Activity> implements ActivityService {

    private final ActivityItemService activityItemService;

    /** 秒杀活动库存缓存（基础设施组件，无业务依赖，不会反向依赖活动域） */
    private final SeckillStockCache seckillStockCache;

    /** 商品查询：活动商品只存 id 与价格快照，名称与主图需回查商品服务 */
    private final ShopProductClient shopProductClient;

    private final StringRedisTemplate redisTemplate;

    /** 元与分的换算倍数（活动价在 DB 中以元存储，优惠计算统一用分） */
    private static final BigDecimal CENT_RATE = BigDecimal.valueOf(100);

    /** 默认提前预热秒数 */
    private static final int DEFAULT_PREHEAT_SECONDS = 300;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long saveActivity(ActivityFormDTO dto) {
        // 1.校验活动参数
        validateActivityForm(dto);
        // 2.保存活动主表（初始为草稿状态）
        Activity activity = PromotionUtils.copyBean(dto, Activity.class);
        activity.setStatus(ActivityStatus.DRAFT);
        applyActivityDefaults(activity);
        save(activity);
        // 3.保存活动商品
        saveActivityItems(activity.getId(), dto.getType(), dto.getItems());
        return activity.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateActivity(ActivityFormDTO dto) {
        Long id = dto.getId();
        if (id == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动ID不能为空");
        }
        // 1.仅草稿状态可修改，避免进行中的活动被改动导致已下单用户价格不一致
        Activity activity = getById(id);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getStatus() != ActivityStatus.DRAFT) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅草稿状态的活动可以修改");
        }
        // 2.校验活动参数
        validateActivityForm(dto);
        // 3.更新活动主表
        Activity update = PromotionUtils.copyBean(dto, Activity.class);
        applyActivityDefaults(update);
        updateById(update);
        // 4.全量替换活动商品（草稿态尚未产生订单，可安全重建）
        activityItemService.remove(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ActivityItem>()
                        .eq(ActivityItem::getActivityId, id));
        saveActivityItems(id, dto.getType(), dto.getItems());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void publishActivity(Long id) {
        Activity activity = getById(id);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getStatus() != ActivityStatus.DRAFT) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅草稿状态的活动可以发布");
        }
        if (activity.getEndTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动结束时间早于当前时间，无法发布");
        }
        // 必须至少配置一个活动商品
        List<ActivityItem> items = activityItemService.listByActivityId(id);
        if (PromotionUtils.isEmpty(items)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动未配置任何商品，无法发布");
        }
        // 条件更新：仅草稿可发布，并发发布只有一个成功
        int updated = baseMapper.transferStatus(id, ActivityStatus.DRAFT.getValue(),
                ActivityStatus.PUBLISHED.getValue(), null);
        if (updated == 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动状态已变化，请刷新后重试");
        }
        // 秒杀活动立即预热 Redis（若已进入预热窗口），保证发布后第一时间可用
        if (activity.getType() != null && activity.getType().isSeckill()) {
            activity.setStatus(ActivityStatus.PUBLISHED);
            seckillStockCache.preheat(activity, items);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void offlineActivity(Long id) {
        Activity activity = getById(id);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getStatus() != ActivityStatus.PUBLISHED && activity.getStatus() != ActivityStatus.RUNNING) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅已发布或进行中的活动可以下线");
        }
        // 条件更新：仅已发布/进行中可下线
        int updated = baseMapper.transferStatus(id, activity.getStatus().getValue(),
                ActivityStatus.OFFLINE.getValue(), null);
        if (updated == 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动状态已变化，请刷新后重试");
        }
        // 清理 Redis 预热数据，避免下线后仍能通过 Lua 预扣
        seckillStockCache.evict(id, activityItemService.listByActivityId(id));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteActivity(Long id) {
        Activity activity = getById(id);
        if (activity == null || activity.getStatus() != ActivityStatus.DRAFT) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅草稿状态的活动可以删除");
        }
        // 条件删除：仅草稿可删
        boolean removed = remove(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Activity>()
                .eq(Activity::getId, id)
                .eq(Activity::getStatus, ActivityStatus.DRAFT));
        if (!removed) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动状态已变化，请刷新后重试");
        }
        activityItemService.remove(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ActivityItem>()
                        .eq(ActivityItem::getActivityId, id));
    }

    @Override
    public PageResult<ActivityVO> queryActivityPage(ActivityPageQueryDTO query) {
        String name = query.getName();
        Page<Activity> page = lambdaQuery()
                .eq(query.getType() != null, Activity::getType, query.getType())
                .eq(query.getStatus() != null, Activity::getStatus, query.getStatus())
                .like(StringUtils.hasText(name), Activity::getName, name)
                .orderByDesc(Activity::getCreateTime)
                .page(new Page<>(query.getPageNum(), query.getPageSize()));
        List<ActivityVO> list = PromotionUtils.copyList(page.getRecords(), ActivityVO.class);
        list.forEach(this::fillActivityVO);
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), list);
    }

    @Override
    public ActivityVO queryActivityDetail(Long id) {
        Activity activity = getById(id);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        ActivityVO vo = PromotionUtils.copyBean(activity, ActivityVO.class);
        fillActivityVO(vo);
        List<ActivityItem> items = activityItemService.listByActivityId(id);
        vo.setItems(toItemVOs(items));
        return vo;
    }

    @Override
    public List<ActivityVO> queryCurrentActivities() {
        List<Activity> activities = lambdaQuery()
                .in(Activity::getStatus, ActivityStatus.PUBLISHED, ActivityStatus.RUNNING)
                .ge(Activity::getEndTime, LocalDateTime.now())
                .orderByDesc(Activity::getHot)
                .orderByAsc(Activity::getBeginTime)
                .list();
        if (PromotionUtils.isEmpty(activities)) {
            return PromotionUtils.emptyList();
        }
        return activities.stream().map(activity -> {
            ActivityVO vo = PromotionUtils.copyBean(activity, ActivityVO.class);
            fillActivityVO(vo);
            vo.setItems(toItemVOs(activityItemService.listByActivityId(activity.getId())));
            return vo;
        }).collect(Collectors.toList());
    }

    @Override
    public ProductActivityVO queryProductActivity(Long productId) {
        List<ProductActivityVO> activities = queryProductActivities(List.of(productId));
        return activities.isEmpty() ? null : activities.get(0);
    }

    @Override
    public List<ProductActivityVO> queryProductActivities(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return List.of();
        }
        List<ActivityItem> items = activityItemService.listByProductIds(productIds);
        if (PromotionUtils.isEmpty(items)) {
            return List.of();
        }
        // 一次性取出涉及的活动，避免逐个活动查库
        Set<Long> activityIds = items.stream().map(ActivityItem::getActivityId).collect(Collectors.toSet());
        Map<Long, Activity> activityMap = listByIds(activityIds).stream()
                .collect(Collectors.toMap(Activity::getId, a -> a, (a, b) -> a));
        LocalDateTime now = LocalDateTime.now();
        Map<Long, ProductActivityVO> result = new LinkedHashMap<>();
        for (ActivityItem item : items) {
            Activity activity = activityMap.get(item.getActivityId());
            if (activity == null || !activity.getStatus().isSellable()) {
                continue;
            }
            if (now.isBefore(activity.getBeginTime()) || now.isAfter(activity.getEndTime())) {
                continue;
            }
            ProductActivityVO vo = toProductActivityVO(activity, item);
            // 同一商品命中多个活动时秒杀优先（优惠力度最大），与商城列表口径一致
            ProductActivityVO existing = result.get(item.getProductId());
            if (existing == null || Boolean.TRUE.equals(vo.getSeckill())) {
                result.put(item.getProductId(), vo);
            }
        }
        return List.copyOf(result.values());
    }

    @Override
    public ActivityDiscountDTO queryActivityDiscount(ActivityDiscountQueryDTO query) {
        Long activityId = query.getActivityId();
        if (activityId == null) {
            return null;
        }
        // 1.校验活动在售
        Activity activity = requireSellableActivity(activityId);
        // 2.查询活动商品
        List<ActivityItem> items = activityItemService.listByActivityId(activityId);
        if (PromotionUtils.isEmpty(items)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动未配置任何商品");
        }
        Map<Long, ActivityItem> itemMap = items.stream()
                .collect(Collectors.toMap(ActivityItem::getProductId, i -> i, (a, b) -> a));
        // 3.组装出参：单价映射 + 满减优惠金额
        ActivityDiscountDTO dto = new ActivityDiscountDTO()
                .setActivityId(activityId)
                .setActivityType(activity.getType().getValue())
                .setJoinCoupon(Boolean.TRUE.equals(activity.getJoinCoupon()));
        // 满减活动不改变商品单价：优惠只体现在订单级阶梯抵扣，单价与门槛都按商品售价计算
        boolean fullReduction = activity.getType() == ActivityType.FULL_REDUCTION;
        int totalAmount = 0;
        for (OrderProductDTO product : query.getProductList()) {
            ActivityItem item = itemMap.get(product.getId());
            if (item == null) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "商品「" + product.getId() + "」不在本次活动范围内，请重新选择");
            }
            if (fullReduction) {
                // product.getPrice() 是该行小计（商品售价 × 数量），直接作为满减门槛的累计金额
                totalAmount += product.getPrice();
                continue;
            }
            int activityPriceCent = item.getActivityPrice().multiply(CENT_RATE).intValue();
            dto.getUnitPriceMap().put(product.getId(), activityPriceCent);
            dto.getActivityPriceMap().put(product.getId(), item.getActivityPrice());
            // product.getPrice() 是该行小计（单价 × 数量），用活动价重算小计用于订单总额
            int quantity = product.getPrice() / currentUnitPriceCent(item);
            totalAmount += activityPriceCent * Math.max(quantity, 1);
        }
        // 4.满减活动计算优惠金额
        if (activity.getType() == ActivityType.FULL_REDUCTION) {
            int discount = ActivityRuleParser.calculateFullReduction(activity.getRuleJson(), totalAmount);
            dto.setDiscountAmount(discount);
            dto.setRule(ActivityRuleParser.describeFullReduction(activity.getRuleJson()));
        } else {
            dto.setRule(activity.getName());
        }
        return dto;
    }

    @Override
    public void transferActivityStatus() {
        LocalDateTime now = LocalDateTime.now();
        // 1.已发布且到点 → 进行中
        List<Activity> toStart = lambdaQuery()
                .eq(Activity::getStatus, ActivityStatus.PUBLISHED)
                .le(Activity::getBeginTime, now)
                .list();
        for (Activity activity : toStart) {
            baseMapper.transferStatus(activity.getId(), ActivityStatus.PUBLISHED.getValue(),
                    ActivityStatus.RUNNING.getValue(), now);
        }
        // 2.进行中且已过结束时间 → 已结束
        List<Activity> toFinish = lambdaQuery()
                .eq(Activity::getStatus, ActivityStatus.RUNNING)
                .le(Activity::getEndTime, now)
                .list();
        for (Activity activity : toFinish) {
            int updated = baseMapper.transferStatus(activity.getId(), ActivityStatus.RUNNING.getValue(),
                    ActivityStatus.FINISHED.getValue(), null);
            if (updated > 0) {
                // 活动结束后清理预热标记，Redis key 依靠 TTL 自然淘汰
                redisTemplate.delete(PromotionConstants.SECKILL_PREHEATED_KEY_PREFIX + activity.getId());
            }
        }
    }

    @Override
    public void preheatSeckillActivities() {
        LocalDateTime now = LocalDateTime.now();
        // 查询已发布/进行中、且已进入预热窗口的秒杀活动
        List<Activity> activities = lambdaQuery()
                .in(Activity::getStatus, ActivityStatus.PUBLISHED, ActivityStatus.RUNNING)
                .eq(Activity::getType, ActivityType.SECKILL)
                .list();
        if (PromotionUtils.isEmpty(activities)) {
            return;
        }
        for (Activity activity : activities) {
            int preheatSeconds = activity.getPreheatSeconds() == null || activity.getPreheatSeconds() <= 0
                    ? DEFAULT_PREHEAT_SECONDS : activity.getPreheatSeconds();
            // 未进入预热窗口则跳过
            if (activity.getBeginTime().minusSeconds(preheatSeconds).isAfter(now)) {
                continue;
            }
            // 已预热过则跳过（预热幂等，避免重复写 Redis）
            if (seckillStockCache.isPreheated(activity.getId())) {
                continue;
            }
            seckillStockCache.preheat(activity, activityItemService.listByActivityId(activity.getId()));
        }
    }

    @Override
    public Activity requireSellableActivity(Long activityId) {
        Activity activity = getById(activityId);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (!activity.getStatus().isSellable()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动已结束或已下线");
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(activity.getBeginTime())) {
            throw new BusinessException(ResultCode.ACTIVITY_NOT_START, "活动尚未开始");
        }
        if (now.isAfter(activity.getEndTime())) {
            throw new BusinessException(ResultCode.ACTIVITY_ENDED, "活动已结束");
        }
        return activity;
    }

    // ---------- 内部方法 ----------

    /** 校验活动表单参数 */
    private void validateActivityForm(ActivityFormDTO dto) {
        if (dto.getBeginTime() == null || dto.getEndTime() == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动开始时间与结束时间不能为空");
        }
        if (!dto.getEndTime().isAfter(dto.getBeginTime())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动结束时间必须晚于开始时间");
        }
        // 满减活动必须配置阶梯规则
        if (dto.getType() == ActivityType.FULL_REDUCTION
                && !ActivityRuleParser.isValidFullReduction(dto.getRuleJson())) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "满减活动必须配置有效的阶梯规则，格式如 {\"tiers\":[{\"threshold\":20000,\"discount\":3000}]}");
        }
        List<ActivityItemFormDTO> items = dto.getItems();
        if (!PromotionUtils.isEmpty(items)) {
            // 活动价不能高于原价
            for (ActivityItemFormDTO item : items) {
                if (item.getActivityPrice() != null && item.getOriginPrice() != null
                        && item.getActivityPrice().compareTo(item.getOriginPrice()) > 0) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "活动价不能高于原价");
                }
            }
            // 同一活动内商品不能重复
            long distinct = items.stream().map(ActivityItemFormDTO::getProductId).distinct().count();
            if (distinct != items.size()) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "同一活动内不能重复配置相同商品");
            }
        }
    }

    /** 填充活动默认值 */
    private void applyActivityDefaults(Activity activity) {
        if (activity.getPreheatSeconds() == null || activity.getPreheatSeconds() <= 0) {
            activity.setPreheatSeconds(DEFAULT_PREHEAT_SECONDS);
        }
        if (activity.getJoinCoupon() == null) {
            activity.setJoinCoupon(false);
        }
        if (activity.getHot() == null) {
            activity.setHot(false);
        }
        // 秒杀活动固定每人每商品限购 1 件（配合 activity_order_unique 唯一索引）
        if (activity.getType() != null && activity.getType().isSeckill()) {
            activity.setLimitPerUser(1);
        } else if (activity.getLimitPerUser() == null || activity.getLimitPerUser() <= 0) {
            activity.setLimitPerUser(1);
        }
    }

    /** 保存活动商品列表 */
    private void saveActivityItems(Long activityId, ActivityType type, List<ActivityItemFormDTO> items) {
        if (PromotionUtils.isEmpty(items)) {
            return;
        }
        List<ActivityItem> list = new ArrayList<>(items.size());
        for (ActivityItemFormDTO itemDTO : items) {
            ActivityItem item = PromotionUtils.copyBean(itemDTO, ActivityItem.class);
            item.setActivityId(activityId);
            item.setSoldNum(0);
            // 满减是订单级优惠，商品单价不变：活动价强制对齐原价，避免叠加出双重折扣
            if (type == ActivityType.FULL_REDUCTION) {
                if (item.getOriginPrice() == null) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "满减活动的商品必须填写原价");
                }
                item.setActivityPrice(item.getOriginPrice());
            }
            // 秒杀活动强制限购 1 件
            if (type != null && type.isSeckill()) {
                item.setLimitPerUser(1);
            } else if (item.getLimitPerUser() == null || item.getLimitPerUser() <= 0) {
                item.setLimitPerUser(1);
            }
            if (item.getSort() == null) {
                item.setSort(0);
            }
            list.add(item);
        }
        activityItemService.saveBatch(list);
    }

    /**
     * 活动商品转 VO，并批量回填商品名与主图。
     * <p>
     * activity_item 只存商品 id 与价格快照，名称/图片在 shop-service 的商品表，
     * 这里一次 Feign 批量查询后回填，避免逐条调用
     */
    private List<ActivityItemVO> toItemVOs(List<ActivityItem> items) {
        List<ActivityItemVO> vos = PromotionUtils.copyList(items, ActivityItemVO.class);
        if (vos.isEmpty()) {
            return vos;
        }
        List<Long> productIds = items.stream().map(ActivityItem::getProductId).distinct().toList();
        Map<Long, ProductSimpleInfoDTO> productMap;
        try {
            Result<List<ProductSimpleInfoDTO>> result = shopProductClient.listSimpleInfo(productIds);
            if (result == null || result.getData() == null) {
                return vos;
            }
            productMap = result.getData().stream()
                    .collect(Collectors.toMap(ProductSimpleInfoDTO::getId, p -> p, (a, b) -> a));
        } catch (Exception e) {
            // 商品服务不可用时只缺名称与图片，不影响活动价格与库存展示
            log.warn("回填活动商品名称失败，activityItemCount={}", vos.size(), e);
            return vos;
        }
        for (ActivityItemVO vo : vos) {
            ProductSimpleInfoDTO product = productMap.get(vo.getProductId());
            if (product != null) {
                vo.setProductName(product.getName());
                vo.setProductImage(product.getImageUrl());
            }
        }
        return vos;
    }

    /** 填充活动 VO 的派生字段（epoch 时间戳、规则描述） */
    private void fillActivityVO(ActivityVO vo) {        if (vo == null) {
            return;
        }
        if (vo.getBeginTime() != null) {
            vo.setBeginTimeEpoch(PromotionUtils.toEpochSecond(vo.getBeginTime()));
        }
        if (vo.getEndTime() != null) {
            vo.setEndTimeEpoch(PromotionUtils.toEpochSecond(vo.getEndTime()));
        }
        if (vo.getType() == ActivityType.FULL_REDUCTION) {
            vo.setRuleDesc(ActivityRuleParser.describeFullReduction(vo.getRuleJson()));
        }
    }

    /** 组装商品当前生效活动 VO */
    private ProductActivityVO toProductActivityVO(Activity activity, ActivityItem item) {
        ProductActivityVO vo = new ProductActivityVO();
        vo.setProductId(item.getProductId());
        vo.setActivityId(activity.getId());
        vo.setActivityName(activity.getName());
        vo.setActivityType(activity.getType().getValue());
        // 满减不改商品单价：不返回折后单价，前端按原价展示、结算时再按阶梯抵扣
        if (activity.getType() != ActivityType.FULL_REDUCTION) {
            vo.setActivityPrice(item.getActivityPrice());
        }
        vo.setOriginPrice(item.getOriginPrice());
        vo.setStock(item.getStock());
        vo.setLimitPerUser(item.getLimitPerUser());
        vo.setBeginTimeEpoch(PromotionUtils.toEpochSecond(activity.getBeginTime()));
        vo.setEndTimeEpoch(PromotionUtils.toEpochSecond(activity.getEndTime()));
        vo.setSeckill(activity.getType().isSeckill());
        return vo;
    }

    /** 商品原价（分），用于反推购买数量 */
    private int currentUnitPriceCent(ActivityItem item) {
        int origin = item.getOriginPrice().multiply(CENT_RATE).intValue();
        return origin <= 0 ? 1 : origin;
    }
}
