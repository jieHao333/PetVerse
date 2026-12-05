package com.my.petverse.promotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.my.petverse.common.entity.promotion.ActivityItem;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 活动商品 Mapper 接口
 */
public interface ActivityItemMapper extends BaseMapper<ActivityItem> {

    /**
     * 条件扣减活动库存并累加已售数量（DB 侧防超卖兜底）
     * <p>
     * 秒杀链路中 Redis 预扣挡掉绝大多数流量，此处是最终兜底：
     * stock &gt;= quantity 才更新，影响行数为 0 即判定售罄
     *
     * @return 影响行数，0 表示库存不足
     */
    @Update("UPDATE activity_item SET stock = stock - #{quantity}, sold_num = sold_num + #{quantity}, " +
            "update_time = NOW() WHERE id = #{id} AND stock >= #{quantity} AND deleted = 0")
    int deductStock(@Param("id") Long id, @Param("quantity") int quantity);

    /**
     * 回补活动库存并扣减已售数量（订单取消/超时/落单失败时调用）
     *
     * @return 影响行数
     */
    @Update("UPDATE activity_item SET stock = stock + #{quantity}, " +
            "sold_num = GREATEST(sold_num - #{quantity}, 0), update_time = NOW() " +
            "WHERE id = #{id} AND deleted = 0")
    int restoreStock(@Param("id") Long id, @Param("quantity") int quantity);
}
