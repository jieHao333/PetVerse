package com.my.petverse.promotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.my.petverse.common.entity.promotion.ActivityOrderUnique;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 活动下单幂等记录 Mapper 接口
 */
public interface ActivityOrderUniqueMapper extends BaseMapper<ActivityOrderUnique> {

    /**
     * 按唯一键查询幂等记录（用于重复投递时取回已创建的订单 id）
     *
     * @param activityId 活动 id
     * @param userId     用户 id
     * @param productId  商品 id
     * @return 幂等记录，不存在返回 null
     */
    @Select("SELECT * FROM activity_order_unique WHERE activity_id = #{activityId} " +
            "AND user_id = #{userId} AND product_id = #{productId} AND deleted = 0 LIMIT 1")
    ActivityOrderUnique selectByUniqueKey(@Param("activityId") Long activityId,
                                          @Param("userId") Long userId,
                                          @Param("productId") Long productId);

    /**
     * 物理删除幂等记录（秒杀订单取消/超时后调用）
     * <p>
     * 必须物理删除：唯一索引 (activity_id, user_id, product_id) 不会因逻辑删除而释放槽位，
     * 留着已删行会让用户再也无法重新参与该活动商品的秒杀
     */
    @Delete("DELETE FROM activity_order_unique WHERE activity_id = #{activityId} " +
            "AND user_id = #{userId} AND product_id = #{productId}")
    int physicalDelete(@Param("activityId") Long activityId,
                       @Param("userId") Long userId,
                       @Param("productId") Long productId);
}
