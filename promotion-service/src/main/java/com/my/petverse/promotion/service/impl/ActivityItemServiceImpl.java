package com.my.petverse.promotion.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.entity.promotion.ActivityOrderUnique;
import com.my.petverse.promotion.mapper.ActivityItemMapper;
import com.my.petverse.promotion.mapper.ActivityOrderUniqueMapper;
import com.my.petverse.promotion.service.ActivityItemService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/**
 * 活动商品服务实现类
 * <p>
 * 活动库存由 promotion-service 独占写入（守住「每服务独立库」约定）：
 * shop-service 通过内部接口扣减与回补，不跨库直连 activity_item 表
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityItemServiceImpl extends ServiceImpl<ActivityItemMapper, ActivityItem>
        implements ActivityItemService {

    private final ActivityOrderUniqueMapper orderUniqueMapper;

    @Override
    public List<ActivityItem> listByActivityId(Long activityId) {
        return lambdaQuery()
                .eq(ActivityItem::getActivityId, activityId)
                .orderByAsc(ActivityItem::getSort)
                .orderByAsc(ActivityItem::getId)
                .list();
    }

    @Override
    public List<ActivityItem> listByProductId(Long productId) {
        return lambdaQuery()
                .eq(ActivityItem::getProductId, productId)
                .list();
    }

    @Override
    public List<ActivityItem> listByProductIds(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return List.of();
        }
        return lambdaQuery()
                .in(ActivityItem::getProductId, productIds)
                .list();
    }

    @Override
    public List<ActivityItem> listByMerchant(Long merchantId, Long activityId) {
        if (merchantId == null) {
            return List.of();
        }
        return lambdaQuery()
                .eq(ActivityItem::getMerchantId, merchantId)
                .eq(activityId != null, ActivityItem::getActivityId, activityId)
                .orderByDesc(ActivityItem::getCreateTime)
                .list();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean deductStock(Long activityItemId, int quantity) {
        // 条件更新：stock >= quantity 才扣减，并发下只有一个调用者成功，DB 层防超卖兜底
        int updated = baseMapper.deductStock(activityItemId, quantity);
        if (updated == 0) {
            log.warn("活动库存扣减失败（库存不足），activityItemId={}, quantity={}", activityItemId, quantity);
            return false;
        }
        return true;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restoreStock(Long activityItemId, int quantity) {
        baseMapper.restoreStock(activityItemId, quantity);
    }

    @Override
    public boolean tryAcquireOrderUnique(ActivityOrderUniqueDTO dto) {
        ActivityOrderUnique record = new ActivityOrderUnique()
                .setActivityId(dto.getActivityId())
                .setUserId(dto.getUserId())
                .setProductId(dto.getProductId())
                .setQuantity(dto.getQuantity() == null ? 1 : dto.getQuantity())
                .setToken(dto.getToken());
        try {
            orderUniqueMapper.insert(record);
            return true;
        } catch (DuplicateKeyException e) {
            // 唯一索引冲突：重复投递或并发提交，已有记录，幂等跳过
            log.info("秒杀幂等记录已存在，跳过重复落单，activityId={}, userId={}, productId={}",
                    dto.getActivityId(), dto.getUserId(), dto.getProductId());
            return false;
        }
    }

    @Override
    public ActivityOrderUniqueDTO queryOrderUnique(Long activityId, Long userId, Long productId) {
        ActivityOrderUnique record = orderUniqueMapper.selectByUniqueKey(activityId, userId, productId);
        if (record == null) {
            return null;
        }
        return new ActivityOrderUniqueDTO()
                .setActivityId(record.getActivityId())
                .setUserId(record.getUserId())
                .setProductId(record.getProductId())
                .setQuantity(record.getQuantity())
                .setToken(record.getToken())
                .setOrderId(record.getOrderId());
    }

    @Override
    public void fillOrderId(Long activityId, Long userId, Long productId, Long orderId) {
        orderUniqueMapper.update(null, new LambdaUpdateWrapper<ActivityOrderUnique>()
                .eq(ActivityOrderUnique::getActivityId, activityId)
                .eq(ActivityOrderUnique::getUserId, userId)
                .eq(ActivityOrderUnique::getProductId, productId)
                .set(ActivityOrderUnique::getOrderId, orderId));
    }

    @Override
    public void releaseOrderUnique(Long activityId, Long userId, Long productId) {
        if (activityId == null || userId == null || productId == null) {
            return;
        }
        // 物理删除：唯一索引不会因逻辑删除释放槽位，留着已删行会让用户永久无法再次参与秒杀
        int deleted = orderUniqueMapper.physicalDelete(activityId, userId, productId);
        log.info("释放秒杀幂等记录，activityId={}, userId={}, productId={}, deleted={}",
                activityId, userId, productId, deleted);
    }
}
