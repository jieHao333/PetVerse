package com.my.petverse.promotion.controller;

import com.my.petverse.common.dto.promotion.ActivityFormDTO;
import com.my.petverse.common.dto.promotion.ActivityPageQueryDTO;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.ActivityVO;
import com.my.petverse.promotion.service.ActivityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 营销活动管理接口控制器（管理端，网关校验 /api/promotion/admin 的 ADMIN 角色）
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/promotion/admin/activities")
public class ActivityController {

    private final ActivityService activityService;

    /** 新增活动（含活动商品） */
    @PostMapping
    public Result<Long> saveActivity(@RequestBody @Valid ActivityFormDTO dto) {
        return Result.success(activityService.saveActivity(dto));
    }

    /** 修改草稿状态的活动 */
    @PutMapping("/{id}")
    public Result<Void> updateActivity(@PathVariable("id") Long id, @RequestBody @Valid ActivityFormDTO dto) {
        dto.setId(id);
        activityService.updateActivity(dto);
        return Result.success();
    }

    /** 发布活动（草稿 → 已发布） */
    @PutMapping("/{id}/publish")
    public Result<Void> publishActivity(@PathVariable("id") Long id) {
        activityService.publishActivity(id);
        return Result.success();
    }

    /** 紧急下线活动（清理 Redis 预热数据） */
    @PutMapping("/{id}/offline")
    public Result<Void> offlineActivity(@PathVariable("id") Long id) {
        activityService.offlineActivity(id);
        return Result.success();
    }

    /** 删除草稿状态的活动 */
    @DeleteMapping("/{id}")
    public Result<Void> deleteActivity(@PathVariable("id") Long id) {
        activityService.deleteActivity(id);
        return Result.success();
    }

    /** 管理端分页查询活动 */
    @GetMapping("/page")
    public Result<PageResult<ActivityVO>> queryActivityPage(@Valid ActivityPageQueryDTO query) {
        return Result.success(activityService.queryActivityPage(query));
    }

    /** 查询活动详情（含活动商品） */
    @GetMapping("/{id}")
    public Result<ActivityVO> queryActivityDetail(@PathVariable("id") Long id) {
        return Result.success(activityService.queryActivityDetail(id));
    }
}
