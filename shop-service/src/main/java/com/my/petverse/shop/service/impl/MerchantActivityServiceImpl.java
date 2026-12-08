package com.my.petverse.shop.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.my.petverse.common.dto.promotion.MerchantActivityItemDTO;
import com.my.petverse.common.dto.promotion.MerchantActivityJoinDTO;
import com.my.petverse.common.entity.shop.Merchant;
import com.my.petverse.common.entity.shop.Product;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;
import com.my.petverse.shop.feign.PromotionFeignClient;
import com.my.petverse.shop.mapper.ProductMapper;
import com.my.petverse.shop.service.MerchantActivityService;
import com.my.petverse.shop.service.MerchantService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 商家活动报名服务实现类
 * <p>
 * 职责边界：商家与商品的校验在本地完成，活动的合法性由 promotion-service 判定，
 * 因此这里不直接写 activity_item，也不直接改 Redis —— 避免活动域出现第二个写入方
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MerchantActivityServiceImpl implements MerchantActivityService {

    private final MerchantService merchantService;

    private final ProductMapper productMapper;

    private final PromotionFeignClient promotionFeignClient;

    @Override
    public List<MerchantActivityVO> listAvailableActivities(Long userId) {
        Merchant merchant = merchantService.getManageMerchant(userId);
        List<MerchantActivityVO> activities = callPromotion(
                () -> promotionFeignClient.listMerchantAvailableActivities(merchant.getId()), "查询可报名活动");
        return activities == null ? List.of() : activities;
    }

    @Override
    public List<MerchantActivityItemVO> listMyActivityItems(Long userId, Long activityId) {
        Merchant merchant = merchantService.getManageMerchant(userId);
        List<MerchantActivityItemVO> items = callPromotion(
                () -> promotionFeignClient.listMerchantActivityItems(merchant.getId(), activityId), "查询本店活动商品");
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        fillProductInfo(items);
        return items;
    }

    @Override
    public MerchantActivityItemVO joinActivity(Long userId, Long activityId, MerchantActivityItemDTO dto) {
        // 打烊/封禁/撤销冷静期内不允许新增经营内容
        Merchant merchant = merchantService.getEditableMerchant(userId);
        Product product = requireOwnOnSaleProduct(merchant, dto.getProductId());
        MerchantActivityJoinDTO join = buildJoinDTO(merchant, activityId, product, dto);
        MerchantActivityItemVO vo = callPromotion(
                () -> promotionFeignClient.joinMerchantActivity(join), "报名活动");
        if (vo != null) {
            fillProductInfo(List.of(vo));
        }
        return vo;
    }

    @Override
    public MerchantActivityItemVO updateActivityItem(Long userId, Long itemId, MerchantActivityItemDTO dto) {
        Merchant merchant = merchantService.getEditableMerchant(userId);
        // 修改不要求商品仍在架：商品临时下架时商家仍应能调小库存或退出活动
        Product product = requireOwnProduct(merchant, dto.getProductId());
        MerchantActivityJoinDTO update = buildJoinDTO(merchant, null, product, dto).setItemId(itemId);
        MerchantActivityItemVO vo = callPromotion(
                () -> promotionFeignClient.updateMerchantActivityItem(itemId, update), "修改活动商品");
        if (vo != null) {
            fillProductInfo(List.of(vo));
        }
        return vo;
    }

    @Override
    public void quitActivity(Long userId, Long itemId) {
        Merchant merchant = merchantService.getEditableMerchant(userId);
        callPromotion(() -> promotionFeignClient.quitMerchantActivity(itemId, merchant.getId()), "退出活动");
    }

    // ---------- 内部方法 ----------

    /**
     * 组装内部契约：带上已校验的商家 id 与商品原价
     * <p>
     * 活动价必须低于商品原价（防止商家借活动涨价）；满减不改商品单价，不校验活动价
     */
    private MerchantActivityJoinDTO buildJoinDTO(Merchant merchant, Long activityId,
                                                 Product product, MerchantActivityItemDTO dto) {
        if (dto.getActivityPrice() != null && dto.getActivityPrice().compareTo(product.getPrice()) >= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "活动价必须低于商品原价 ¥" + product.getPrice());
        }
        return new MerchantActivityJoinDTO()
                .setMerchantId(merchant.getId())
                .setActivityId(activityId)
                .setProductId(product.getId())
                .setActivityPrice(dto.getActivityPrice())
                .setOriginPrice(product.getPrice())
                .setStock(dto.getStock())
                .setLimitPerUser(dto.getLimitPerUser());
    }

    /** 校验商品属于本店且已上架（报名入口用：下架商品不能新报名） */
    private Product requireOwnOnSaleProduct(Merchant merchant, Long productId) {
        Product product = requireOwnProduct(merchant, productId);
        if (product.getStatus() == null || product.getStatus() != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品未上架，无法报名活动");
        }
        return product;
    }

    /** 校验商品属于本店（修改已有报名记录用：商品临时下架也应允许调库存/退出） */
    private Product requireOwnProduct(Merchant merchant, Long productId) {
        Product product = productId == null ? null : productMapper.selectById(productId);
        if (product == null || !Objects.equals(product.getMerchantId(), merchant.getId())) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品不存在或不属于本店");
        }
        return product;
    }

    /** 回填商品名称、主图与当前原价（商品库在本服务，活动库只有价格快照） */
    private void fillProductInfo(List<MerchantActivityItemVO> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Set<Long> productIds = items.stream().map(MerchantActivityItemVO::getProductId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (productIds.isEmpty()) {
            return;
        }
        Map<Long, Product> productMap = productMapper.selectList(new LambdaQueryWrapper<Product>()
                        .in(Product::getId, productIds))
                .stream().collect(Collectors.toMap(Product::getId, p -> p, (a, b) -> a));
        for (MerchantActivityItemVO vo : items) {
            Product product = productMap.get(vo.getProductId());
            if (product != null) {
                vo.setProductName(product.getName());
                vo.setProductImage(product.getImageUrl());
                vo.setOriginPrice(product.getPrice());
            }
        }
    }

    /**
     * 调用活动域内部接口：网络异常统一转成「活动服务不可用」，
     * 业务失败则透传活动域的提示（活动已结束 / 重复报名 / 库存小于已售等），前端可直接展示
     */
    private <T> T callPromotion(Supplier<Result<T>> supplier, String action) {
        Result<T> result;
        try {
            result = supplier.get();
        } catch (Exception e) {
            log.error("调用 promotion-service 内部接口失败，action={}", action, e);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动服务不可用，请稍后重试");
        }
        if (result == null) {
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动服务返回异常，请稍后重试");
        }
        if (result.getCode() != ResultCode.SUCCESS.getCode()) {
            throw new BusinessException(result.getCode(), result.getMsg());
        }
        return result.getData();
    }
}
