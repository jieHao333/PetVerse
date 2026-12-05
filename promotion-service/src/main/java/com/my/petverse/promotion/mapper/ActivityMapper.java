package com.my.petverse.promotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.my.petverse.common.entity.promotion.Activity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 营销活动 Mapper 接口
 */
public interface ActivityMapper extends BaseMapper<Activity> {

    /**
     * 条件流转活动状态（仅指定原状态可变更，并发下只有一个调用者成功）
     *
     * @param id           活动 id
     * @param fromStatus   原状态
     * @param toStatus     目标状态
     * @param expectBefore 仅当活动开始时间不晚于该时间时才流转（用于到点自动开始）
     * @return 影响行数，0 表示状态已被其他路径处理
     */
    @Update("UPDATE activity SET status = #{toStatus}, update_time = NOW() " +
            "WHERE id = #{id} AND status = #{fromStatus} AND deleted = 0 " +
            "AND (#{expectBefore} IS NULL OR begin_time <= #{expectBefore})")
    int transferStatus(@Param("id") Long id,
                       @Param("fromStatus") Integer fromStatus,
                       @Param("toStatus") Integer toStatus,
                       @Param("expectBefore") LocalDateTime expectBefore);
}
