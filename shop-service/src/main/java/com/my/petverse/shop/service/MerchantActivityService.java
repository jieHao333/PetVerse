package com.my.petverse.shop.service;

import com.my.petverse.common.dto.promotion.MerchantActivityItemDTO;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;

import java.util.List;

/**
 * 商家活动报名服务接口（商城侧）
 * <p>
 * 平台在 promotion-service 创建活动，商家在本服务报名本店商品：
 * 商家身份、商品归属与上架状态由本服务校验（商家表、商品表都在商城库），
 * 活动窗口、重复报名与活动库存由 promotion-service 校验，两边各自守自己的库
 */
public interface MerchantActivityService {

    /** 可报名的活动列表（含本店已报名数量） */
    List<MerchantActivityVO> listAvailableActivities(Long userId);

    /** 本店报名的活动商品（可按活动筛选） */
    List<MerchantActivityItemVO> listMyActivityItems(Long userId, Long activityId);

    /** 报名活动商品：校验归属与价格后转活动域落库，秒杀活动立即预热 Redis */
    MerchantActivityItemVO joinActivity(Long userId, Long activityId, MerchantActivityItemDTO dto);

    /** 修改已报名的活动商品（活动价 / 库存 / 限购） */
    MerchantActivityItemVO updateActivityItem(Long userId, Long itemId, MerchantActivityItemDTO dto);

    /** 退出活动（已产生订单的商品不允许退出） */
    void quitActivity(Long userId, Long itemId);
}
