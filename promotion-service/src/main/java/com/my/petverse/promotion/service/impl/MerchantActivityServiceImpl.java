package com.my.petverse.promotion.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.my.petverse.common.dto.promotion.MerchantActivityJoinDTO;
import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;
import com.my.petverse.promotion.cache.SeckillStockCache;
import com.my.petverse.promotion.mapper.ActivityItemMapper;
import com.my.petverse.promotion.mapper.ActivityMapper;
import com.my.petverse.promotion.service.ActivityItemService;
import com.my.petverse.promotion.service.MerchantActivityService;
import com.my.petverse.promotion.strategy.activity.ActivityRuleParser;
import com.my.petverse.promotion.utils.PromotionUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 商家活动报名服务实现类
 * <p>
 * 核心约束与单体版保持一致：
 * <ul>
 *   <li>只有已发布/进行中且未结束的活动可以报名；</li>
 *   <li>同一活动内同一商品只能报名一次（唯一索引兜底并发）；</li>
 *   <li>活动库存不能小于已售数量；已产生订单的商品不允许退出；</li>
 *   <li>秒杀活动每人限购固定 1 件，与 activity_order_unique 唯一索引一致。</li>
 * </ul>
 * 与单体版的关键差异：报名/改库存/退出都要同步 Redis 活动库存。
 * 秒杀活动的商品是「发布之后」才进入 activity_item 的，预热任务已按商品粒度补写，
 * 但用户下单不会等下一轮任务，因此必须在写库后立即预热
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MerchantActivityServiceImpl implements MerchantActivityService {

    private final ActivityMapper activityMapper;

    private final ActivityItemMapper activityItemMapper;

    private final ActivityItemService activityItemService;

    private final SeckillStockCache seckillStockCache;

    @Override
    public List<MerchantActivityVO> listAvailableActivities(Long merchantId) {
        LocalDateTime now = LocalDateTime.now();
        // 可报名：已发布/进行中，且未结束
        List<Activity> activities = activityMapper.selectList(new LambdaQueryWrapper<Activity>()
                .in(Activity::getStatus, ActivityStatus.PUBLISHED, ActivityStatus.RUNNING)
                .ge(Activity::getEndTime, now)
                .orderByAsc(Activity::getBeginTime));
        if (activities.isEmpty()) {
            return List.of();
        }
        Map<Long, Long> joinedCount = countJoinedByActivity(merchantId,
                activities.stream().map(Activity::getId).collect(Collectors.toSet()));
        List<MerchantActivityVO> list = new ArrayList<>(activities.size());
        for (Activity activity : activities) {
            MerchantActivityVO vo = new MerchantActivityVO()
                    .setActivityId(activity.getId())
                    .setName(activity.getName())
                    .setType(activity.getType().getValue())
                    .setStatus(activity.getStatus().getValue())
                    .setBeginTime(activity.getBeginTime())
                    .setEndTime(activity.getEndTime())
                    .setBeginTimeEpoch(PromotionUtils.toEpochSecond(activity.getBeginTime()))
                    .setEndTimeEpoch(PromotionUtils.toEpochSecond(activity.getEndTime()))
                    .setJoinCoupon(Boolean.TRUE.equals(activity.getJoinCoupon()))
                    .setJoinedCount(joinedCount.getOrDefault(activity.getId(), 0L).intValue())
                    .setJoinable(activity.getEndTime().isAfter(now));
            if (activity.getType() == ActivityType.FULL_REDUCTION) {
                vo.setRuleDesc(ActivityRuleParser.describeFullReduction(activity.getRuleJson()));
            }
            list.add(vo);
        }
        return list;
    }

    @Override
    public List<MerchantActivityItemVO> listMyActivityItems(Long merchantId, Long activityId) {
        List<ActivityItem> items = activityItemService.listByMerchant(merchantId, activityId);
        if (items.isEmpty()) {
            return List.of();
        }
        Map<Long, Activity> activityMap = loadActivities(items);
        List<MerchantActivityItemVO> list = new ArrayList<>(items.size());
        for (ActivityItem item : items) {
            list.add(toItemVO(item, activityMap.get(item.getActivityId())));
        }
        return list;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantActivityItemVO joinActivity(MerchantActivityJoinDTO dto) {
        if (dto.getMerchantId() == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商家信息缺失，无法报名活动");
        }
        Activity activity = requireJoinableActivity(dto.getActivityId());
        // 同一活动内同一商品只能报名一次
        Long exists = activityItemMapper.selectCount(new LambdaQueryWrapper<ActivityItem>()
                .eq(ActivityItem::getActivityId, dto.getActivityId())
                .eq(ActivityItem::getProductId, dto.getProductId()));
        if (exists != null && exists > 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该商品已报名此活动，请直接修改活动价或库存");
        }
        // 满减是订单级阶梯优惠，商品单价保持不变；限时折扣/秒杀才需要活动价
        boolean fullReduction = activity.getType() == ActivityType.FULL_REDUCTION;
        // 内部接口同样做基本校验：调用方漏传会造成 activity_item 非空约束报错，暴露出 500
        if (dto.getStock() == null || dto.getStock() <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动库存必须大于0");
        }
        if (dto.getOriginPrice() == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品原价缺失，无法报名活动");
        }
        if (!fullReduction && dto.getActivityPrice() == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "请填写活动价");
        }
        ActivityItem item = new ActivityItem()
                .setActivityId(dto.getActivityId())
                .setProductId(dto.getProductId())
                .setMerchantId(dto.getMerchantId())
                .setActivityPrice(fullReduction ? dto.getOriginPrice() : dto.getActivityPrice())
                .setOriginPrice(dto.getOriginPrice())
                .setStock(dto.getStock())
                .setSoldNum(0)
                // 秒杀活动每人限购固定 1 件（与 activity_order_unique 唯一索引一致）
                .setLimitPerUser(activity.getType().isSeckill() ? 1
                        : (dto.getLimitPerUser() == null ? 1 : dto.getLimitPerUser()))
                .setSort(0);
        try {
            activityItemMapper.insert(item);
        } catch (DuplicateKeyException e) {
            // 唯一索引兜底：并发重复报名
            throw new BusinessException(ResultCode.BAD_REQUEST, "该商品已报名此活动");
        }
        // 秒杀商品报名后必须立即写 Redis 活动库存：
        // 发布时的预热只覆盖当时的商品，后报名商品若没有 key，Lua 预扣会以「未预热」直接拒绝
        if (activity.getType().isSeckill()) {
            seckillStockCache.preheatItem(activity, item);
        }
        log.info("商家报名活动商品成功，activityId={}, productId={}, merchantId={}, type={}, price={}",
                dto.getActivityId(), dto.getProductId(), dto.getMerchantId(),
                activity.getType(), item.getActivityPrice());
        return toItemVO(item, activity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantActivityItemVO updateActivityItem(MerchantActivityJoinDTO dto) {
        ActivityItem item = requireOwnItem(dto.getMerchantId(), dto.getItemId());
        // 商品绑定关系不允许在修改时变更，避免商家把 A 商品的报名记录挪给 B 商品
        if (dto.getProductId() != null && !Objects.equals(dto.getProductId(), item.getProductId())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "报名商品不可变更，请退出后重新报名");
        }
        Activity activity = activityMapper.selectById(item.getActivityId());
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getEndTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动已结束，无法修改");
        }
        if (activity.getType() == ActivityType.FULL_REDUCTION) {
            // 满减商品单价保持原价（含商品调价后同步），避免与订单级满减叠加
            if (dto.getOriginPrice() != null) {
                item.setOriginPrice(dto.getOriginPrice());
            }
            item.setActivityPrice(item.getOriginPrice());
        } else if (dto.getActivityPrice() != null) {
            item.setActivityPrice(dto.getActivityPrice());
        }
        if (dto.getStock() != null) {
            // 库存不能小于已售，避免出现负数库存
            int sold = item.getSoldNum() == null ? 0 : item.getSoldNum();
            if (dto.getStock() < sold) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "活动库存不能小于已售数量 " + sold);
            }
            item.setStock(dto.getStock());
        }
        if (dto.getLimitPerUser() != null && !activity.getType().isSeckill()) {
            item.setLimitPerUser(dto.getLimitPerUser());
        }
        activityItemMapper.updateById(item);
        // 秒杀库存以 Redis 为预扣基数：改库存后不同步，用户会按旧库存抢购
        if (activity.getType().isSeckill() && item.getStock() != null) {
            seckillStockCache.syncStock(item.getActivityId(), item.getProductId(), item.getStock());
        }
        log.info("商家修改活动商品成功，itemId={}, merchantId={}", item.getId(), dto.getMerchantId());
        return toItemVO(item, activity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void quitActivity(Long merchantId, Long itemId) {
        ActivityItem item = requireOwnItem(merchantId, itemId);
        Activity activity = activityMapper.selectById(item.getActivityId());
        if (activity != null && activity.getEndTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动已结束，无法退出");
        }
        // 已产生销量的商品不允许直接退出，避免订单与活动商品脱节
        if (item.getSoldNum() != null && item.getSoldNum() > 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "该商品已产生 " + item.getSoldNum() + " 笔活动订单，无法退出活动");
        }
        activityItemMapper.deleteById(itemId);
        // 退出后立即清掉 Redis 活动库存，否则该商品仍能通过 Lua 预扣，到落单阶段才失败
        if (activity != null && activity.getType() != null && activity.getType().isSeckill()) {
            seckillStockCache.evictItem(item.getActivityId(), item.getProductId());
        }
        log.info("商家退出活动，itemId={}, merchantId={}", itemId, merchantId);
    }

    // ---------- 内部方法 ----------

    /** 校验活动可报名：必须存在且未结束 */
    private Activity requireJoinableActivity(Long activityId) {
        Activity activity = activityId == null ? null : activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getStatus() != ActivityStatus.PUBLISHED && activity.getStatus() != ActivityStatus.RUNNING) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动未开放报名");
        }
        if (activity.getEndTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动已结束");
        }
        return activity;
    }

    /** 校验报名记录存在且属于该商家 */
    private ActivityItem requireOwnItem(Long merchantId, Long itemId) {
        ActivityItem item = itemId == null ? null : activityItemMapper.selectById(itemId);
        if (item == null || !Objects.equals(item.getMerchantId(), merchantId)) {
            throw new BusinessException(ResultCode.NOT_FOUND, "活动商品不存在或不属于本店");
        }
        return item;
    }

    /** 统计本店在各活动的报名数量（key = activityId） */
    private Map<Long, Long> countJoinedByActivity(Long merchantId, Set<Long> activityIds) {
        if (merchantId == null || activityIds == null || activityIds.isEmpty()) {
            return Map.of();
        }
        List<ActivityItem> mine = activityItemMapper.selectList(new LambdaQueryWrapper<ActivityItem>()
                .eq(ActivityItem::getMerchantId, merchantId)
                .in(ActivityItem::getActivityId, activityIds));
        return mine.stream().collect(Collectors.groupingBy(ActivityItem::getActivityId, Collectors.counting()));
    }

    /** 批量加载报名记录涉及的活动，避免逐条查库 */
    private Map<Long, Activity> loadActivities(List<ActivityItem> items) {
        Set<Long> activityIds = items.stream().map(ActivityItem::getActivityId).collect(Collectors.toSet());
        return activityMapper.selectBatchIds(activityIds).stream()
                .collect(Collectors.toMap(Activity::getId, a -> a, (a, b) -> a));
    }

    /** 组装活动商品 VO：活动字段在此填充，商品名称/主图由 shop-service 回填 */
    private MerchantActivityItemVO toItemVO(ActivityItem item, Activity activity) {
        MerchantActivityItemVO vo = new MerchantActivityItemVO()
                .setId(item.getId())
                .setActivityId(item.getActivityId())
                .setProductId(item.getProductId())
                .setOriginPrice(item.getOriginPrice())
                .setActivityPrice(item.getActivityPrice())
                .setStock(item.getStock())
                .setSoldNum(item.getSoldNum())
                .setLimitPerUser(item.getLimitPerUser());
        if (activity != null) {
            vo.setActivityName(activity.getName())
                    .setActivityType(activity.getType().getValue())
                    .setEndTime(activity.getEndTime())
                    .setEnded(activity.getEndTime().isBefore(LocalDateTime.now()));
        }
        return vo;
    }
}
