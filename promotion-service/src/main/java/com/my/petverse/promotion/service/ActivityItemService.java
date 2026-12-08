package com.my.petverse.promotion.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.entity.promotion.ActivityItem;

import java.util.Collection;
import java.util.List;

/**
 * 活动商品服务接口
 */
public interface ActivityItemService extends IService<ActivityItem> {

    /** 查询指定活动的全部活动商品（按 sort 升序） */
    List<ActivityItem> listByActivityId(Long activityId);

    /** 查询商品当前生效的活动商品（可能属于多个活动，返回全部候选） */
    List<ActivityItem> listByProductId(Long productId);

    /**
     * 批量查询多件商品的活动商品记录（商品列表 / 购物车批量展示活动价）
     *
     * @param productIds 商品ID集合
     * @return 命中的活动商品记录，按商品ID去重前可能包含同一商品的多个活动
     */
    List<ActivityItem> listByProductIds(Collection<Long> productIds);

    /**
     * 查询某商家报名的活动商品（商家中心「我的活动商品」）
     *
     * @param merchantId 商家 id
     * @param activityId 活动 id，为空时查询该商家全部报名记录
     */
    List<ActivityItem> listByMerchant(Long merchantId, Long activityId);

    /** 条件扣减活动库存（DB 防超卖兜底），返回是否成功 */
    boolean deductStock(Long activityItemId, int quantity);

    /** 回补活动库存 */
    void restoreStock(Long activityItemId, int quantity);

    /**
     * 抢占秒杀下单幂等记录：首次抢占返回 true，
     * 记录已存在（重复投递/并发提交）返回 false
     */
    boolean tryAcquireOrderUnique(ActivityOrderUniqueDTO dto);

    /** 查询已存在的幂等记录（重复投递时取回订单 id） */
    ActivityOrderUniqueDTO queryOrderUnique(Long activityId, Long userId, Long productId);

    /** 回填幂等记录的订单 id */
    void fillOrderId(Long activityId, Long userId, Long productId, Long orderId);

    /**
     * 释放幂等记录（秒杀订单取消/超时后由 shop-service 调用）
     * <p>
     * 限购额度已随订单取消归还，记录也必须物理删除，
     * 否则用户重新参与秒杀时落单会被唯一索引判为重复投递，直接返回那笔已取消的订单
     *
     * @param activityId 活动 id
     * @param userId     用户 id
     * @param productId  商品 id
     */
    void releaseOrderUnique(Long activityId, Long userId, Long productId);
}
