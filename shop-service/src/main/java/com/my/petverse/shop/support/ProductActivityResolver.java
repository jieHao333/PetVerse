package com.my.petverse.shop.support;

import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.shop.feign.PromotionFeignClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 商品活动信息解析器：向 promotion-service 批量查询商品当前生效的活动。
 * <p>
 * 活动库由 promotion-service 独占写入（守住「每服务独立库」约定），商品侧不能跨库直连
 * activity_item，只能经内部接口获取；活动服务不可用时降级为「无活动」，
 * 商品列表与购物车依旧按原价正常展示与结算
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductActivityResolver {

    private final PromotionFeignClient promotionFeignClient;

    /**
     * 批量解析商品当前生效的活动
     *
     * @param productIds 商品ID集合
     * @return 商品ID -> 活动信息；无活动或活动不在售的商品不在结果中
     */
    public Map<Long, ProductActivityVO> resolve(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        Set<Long> distinct = productIds.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (distinct.isEmpty()) {
            return Map.of();
        }
        try {
            Result<List<ProductActivityVO>> result =
                    promotionFeignClient.listProductActivities(List.copyOf(distinct));
            List<ProductActivityVO> data = result == null ? null : result.getData();
            if (data == null || data.isEmpty()) {
                return Map.of();
            }
            return data.stream().collect(Collectors.toMap(
                    ProductActivityVO::getProductId, Function.identity(), (a, b) -> a));
        } catch (Exception e) {
            // 活动服务抖动不能拖垮商品浏览与购物车：按无活动降级，页面价格退化为商品售价
            log.warn("查询商品活动信息失败，商品数={}，按无活动降级展示", distinct.size(), e);
            return Map.of();
        }
    }
}
