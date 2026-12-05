package com.my.petverse.promotion.controller;

import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.ActivityVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.promotion.service.ActivityService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 营销活动浏览接口（用户端，游客可访问；网关白名单放行）
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/promotion/activities")
public class ActivityBrowseController {

    private final ActivityService activityService;

    /** 查询当前可见活动列表（已发布与进行中） */
    @GetMapping("/current")
    public Result<List<ActivityVO>> queryCurrentActivities() {
        return Result.success(activityService.queryCurrentActivities());
    }

    /** 查询活动详情（含活动商品） */
    @GetMapping("/{id}")
    public Result<ActivityVO> queryActivityDetail(@PathVariable("id") Long id) {
        return Result.success(activityService.queryActivityDetail(id));
    }

    /** 查询商品当前生效的活动（商品详情页展示活动价与划线价，无活动返回 null） */
    @GetMapping("/product/{productId}")
    public Result<ProductActivityVO> queryProductActivity(@PathVariable("productId") Long productId) {
        return Result.success(activityService.queryProductActivity(productId));
    }
}
