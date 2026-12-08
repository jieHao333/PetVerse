package com.my.petverse.promotion.service;

import com.my.petverse.common.dto.promotion.MerchantActivityJoinDTO;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;

import java.util.List;

/**
 * 商家活动报名服务接口（活动域）
 * <p>
 * 活动数据由 promotion-service 独占，商家侧接口在 shop-service（负责校验商家与商品归属），
 * 通过内部接口调用本服务完成报名、修改与退出。
 * 秒杀活动的报名/改库存/退出必须同时维护 Redis 活动库存，
 * 否则活动进行中新增的商品会因为「未预热」被 Lua 直接拒绝
 */
public interface MerchantActivityService {

    /** 可报名的活动列表（已发布/进行中且未结束），附带本店已报名数量 */
    List<MerchantActivityVO> listAvailableActivities(Long merchantId);

    /** 本店报名的活动商品明细（活动字段由本服务填，商品字段由 shop-service 回填） */
    List<MerchantActivityItemVO> listMyActivityItems(Long merchantId, Long activityId);

    /** 报名活动商品：写库后立即预热 Redis（秒杀活动） */
    MerchantActivityItemVO joinActivity(MerchantActivityJoinDTO dto);

    /** 修改已报名的活动商品：库存变更后同步 Redis */
    MerchantActivityItemVO updateActivityItem(MerchantActivityJoinDTO dto);

    /** 退出活动：删除报名记录并清理 Redis 活动库存 */
    void quitActivity(Long merchantId, Long itemId);
}
