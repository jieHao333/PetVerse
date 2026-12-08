package com.my.petverse.promotion.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.my.petverse.common.dto.promotion.ActivityDiscountDTO;
import com.my.petverse.common.dto.promotion.ActivityDiscountQueryDTO;
import com.my.petverse.common.dto.promotion.ActivityFormDTO;
import com.my.petverse.common.dto.promotion.ActivityPageQueryDTO;
import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.vo.promotion.ActivityVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;

import java.util.Collection;
import java.util.List;

/**
 * 营销活动服务接口
 */
public interface ActivityService extends IService<Activity> {

    /** 新增活动（含活动商品） */
    Long saveActivity(ActivityFormDTO dto);

    /** 修改草稿状态的活动（含活动商品） */
    void updateActivity(ActivityFormDTO dto);

    /** 发布活动（草稿 → 已发布） */
    void publishActivity(Long id);

    /** 紧急下线活动（清 Redis 预热 key） */
    void offlineActivity(Long id);

    /** 删除草稿状态的活动 */
    void deleteActivity(Long id);

    /** 管理端分页查询活动 */
    PageResult<ActivityVO> queryActivityPage(ActivityPageQueryDTO query);

    /** 查询活动详情（含活动商品） */
    ActivityVO queryActivityDetail(Long id);

    /** 用户端查询当前可见活动列表（已发布与进行中） */
    List<ActivityVO> queryCurrentActivities();

    /** 查询商品当前生效的活动（商品详情页展示活动价与划线价） */
    ProductActivityVO queryProductActivity(Long productId);

    /**
     * 批量查询商品当前生效的活动（商品列表 / 购物车批量展示活动价）
     * <p>
     * 一次查询多件商品，避免逐个商品调用造成 N+1；无活动或活动不在售的商品不出现在结果中
     *
     * @param productIds 商品ID集合
     * @return 每个商品至多一条生效活动信息
     */
    List<ProductActivityVO> queryProductActivities(Collection<Long> productIds);

    /** 活动优惠试算（shop-service 下单时调用） */
    ActivityDiscountDTO queryActivityDiscount(ActivityDiscountQueryDTO query);

    /** 活动状态自动流转（定时任务调用）：已发布到点转进行中，进行中到点转已结束 */
    void transferActivityStatus();

    /**
     * 扫描即将开始的秒杀活动并预热 Redis（定时任务调用）
     * <p>
     * 预热属于活动生命周期的准备动作，放在活动域而不是秒杀域：
     * 秒杀域只负责交易（预扣、落单），若由它反向驱动活动状态就会形成循环依赖
     */
    void preheatSeckillActivities();

    /** 校验活动当前可下单并返回活动实体（内部调用，不满足时间窗则抛业务异常） */
    Activity requireSellableActivity(Long activityId);
}
