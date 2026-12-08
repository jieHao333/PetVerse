package com.my.petverse.promotion.controller;

import com.my.petverse.common.dto.promotion.MerchantActivityJoinDTO;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;
import com.my.petverse.promotion.service.MerchantActivityService;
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
 * 商家活动报名内部接口：供 shop-service 的商家中心调用。
 * <p>
 * 商家身份与商品归属由 shop-service 校验（商家表、商品表都在它那边），
 * 活动窗口、重复报名、库存与已售校验在活动域完成；网关会拦截外部对 /internal/ 路径的访问
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/promotion/internal/merchant-activities")
public class InternalMerchantActivityController {

    private final MerchantActivityService merchantActivityService;

    /** 可报名的活动列表（已发布/进行中且未结束），附本店已报名数量 */
    @GetMapping("/available")
    public Result<List<MerchantActivityVO>> listAvailable(@RequestParam("merchantId") Long merchantId) {
        return Result.success(merchantActivityService.listAvailableActivities(merchantId));
    }

    /** 本店报名的活动商品（可按活动筛选），商品名称/主图由调用方回填 */
    @GetMapping("/items")
    public Result<List<MerchantActivityItemVO>> listItems(@RequestParam("merchantId") Long merchantId,
                                                          @RequestParam(value = "activityId", required = false)
                                                          Long activityId) {
        return Result.success(merchantActivityService.listMyActivityItems(merchantId, activityId));
    }

    /** 报名活动商品：写库后立即预热秒杀活动库存 */
    @PostMapping("/items")
    public Result<MerchantActivityItemVO> join(@RequestBody MerchantActivityJoinDTO dto) {
        return Result.success(merchantActivityService.joinActivity(dto));
    }

    /** 修改已报名的活动商品：秒杀活动同步 Redis 库存 */
    @PutMapping("/items/{itemId}")
    public Result<MerchantActivityItemVO> update(@PathVariable("itemId") Long itemId,
                                                 @RequestBody MerchantActivityJoinDTO dto) {
        dto.setItemId(itemId);
        return Result.success(merchantActivityService.updateActivityItem(dto));
    }

    /** 退出活动：删除报名记录并清理 Redis 活动库存 */
    @DeleteMapping("/items/{itemId}")
    public Result<Void> quit(@PathVariable("itemId") Long itemId,
                             @RequestParam("merchantId") Long merchantId) {
        merchantActivityService.quitActivity(merchantId, itemId);
        return Result.success();
    }
}
