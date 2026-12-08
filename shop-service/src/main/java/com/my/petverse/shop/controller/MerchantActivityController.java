package com.my.petverse.shop.controller;

import com.my.petverse.common.context.UserContext;
import com.my.petverse.common.dto.promotion.MerchantActivityItemDTO;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;
import com.my.petverse.shop.service.MerchantActivityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商家活动报名接口（商家端，需 MERCHANT 或 ADMIN 角色，由网关校验）
 * <p>
 * 平台在 promotion-service 创建活动，商家自助报名本店商品并设置活动价与活动库存，
 * 报名后商品在商城列表直接带活动标签与活动价展示；秒杀活动报名即写入 Redis 活动库存
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/shop/merchant/activities")
public class MerchantActivityController {

    private final MerchantActivityService merchantActivityService;

    /** 可报名的活动列表（含本店已报名数量） */
    @GetMapping("/available")
    public Result<List<MerchantActivityVO>> listAvailable() {
        return Result.success(merchantActivityService.listAvailableActivities(UserContext.getUserId()));
    }

    /** 本店已报名的活动商品（可按活动筛选） */
    @GetMapping("/items")
    public Result<List<MerchantActivityItemVO>> listMyItems(
            @RequestParam(value = "activityId", required = false) Long activityId) {
        return Result.success(merchantActivityService.listMyActivityItems(
                UserContext.getUserId(), activityId));
    }

    /** 报名活动商品 */
    @PostMapping("/{activityId}/items")
    public Result<MerchantActivityItemVO> join(@PathVariable("activityId") Long activityId,
                                               @RequestBody @Valid MerchantActivityItemDTO dto) {
        return Result.success(merchantActivityService.joinActivity(
                UserContext.getUserId(), activityId, dto));
    }

    /** 修改已报名的活动商品（活动价 / 库存 / 限购） */
    @PutMapping("/items/{itemId}")
    public Result<MerchantActivityItemVO> update(@PathVariable("itemId") Long itemId,
                                                 @RequestBody @Valid MerchantActivityItemDTO dto) {
        return Result.success(merchantActivityService.updateActivityItem(
                UserContext.getUserId(), itemId, dto));
    }

    /** 退出活动（已产生订单的商品不允许退出） */
    @DeleteMapping("/items/{itemId}")
    public Result<Void> quit(@PathVariable("itemId") Long itemId) {
        merchantActivityService.quitActivity(UserContext.getUserId(), itemId);
        return Result.success();
    }
}
