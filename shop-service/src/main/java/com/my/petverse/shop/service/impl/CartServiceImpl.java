package com.my.petverse.shop.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.my.petverse.common.dto.shop.CartAddDTO;
import com.my.petverse.common.dto.shop.CartUpdateDTO;
import com.my.petverse.common.entity.shop.CartItem;
import com.my.petverse.common.entity.shop.Merchant;
import com.my.petverse.common.entity.shop.Product;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.shop.CartItemVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.shop.mapper.CartItemMapper;
import com.my.petverse.shop.mapper.MerchantMapper;
import com.my.petverse.shop.mapper.ProductMapper;
import com.my.petverse.shop.service.CartService;
import com.my.petverse.shop.support.ProductActivityResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 购物车服务实现类
 */
@Service
@RequiredArgsConstructor
public class CartServiceImpl extends ServiceImpl<CartItemMapper, CartItem> implements CartService {

    private final ProductMapper productMapper;

    private final MerchantMapper merchantMapper;

    /** 商品活动信息解析器：购物车按活动价展示与结算 */
    private final ProductActivityResolver activityResolver;

    /** 单个商品加购数量上限 */
    private static final int MAX_QUANTITY = 999;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CartItemVO addItem(Long userId, CartAddDTO dto) {
        Product product = productMapper.selectById(dto.getProductId());
        if (product == null || product.getStatus() == null || product.getStatus() != 1) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品不存在或已下架");
        }
        // 店铺封禁/打烊/撤销冷静期内不允许加购，避免结算时才被拦截
        Merchant merchant = requireSellableMerchant(product.getMerchantId());
        // 原子累加数量：并发加购同一商品由唯一索引与条件更新兜底，不会产生重复条目或数量覆盖
        if (baseMapper.accumulateQuantity(userId, dto.getProductId(), dto.getQuantity(), MAX_QUANTITY) == 0) {
            // 累加未生效：条目已存在说明到达数量上限，不存在则新增
            if (getOne(itemQuery(userId, dto.getProductId())) != null) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "单个商品加购数量不能超过" + MAX_QUANTITY);
            }
            CartItem item = new CartItem();
            item.setUserId(userId);
            item.setProductId(dto.getProductId());
            item.setQuantity(dto.getQuantity());
            try {
                save(item);
            } catch (DuplicateKeyException e) {
                // 并发请求已插入同一商品，回退为累加；累加仍失败即到达上限
                if (baseMapper.accumulateQuantity(userId, dto.getProductId(), dto.getQuantity(), MAX_QUANTITY) == 0) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "单个商品加购数量不能超过" + MAX_QUANTITY);
                }
            }
        }
        // 回读库内累加结果：返回给前端的数量与实际存储一致，并做库存预校验（最终以结算时的原子扣减为准）
        CartItem item = getOne(itemQuery(userId, dto.getProductId()));
        if (product.getStock() != null && item.getQuantity() > product.getStock()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "加购数量超过库存，当前库存 " + product.getStock());
        }
        CartItemVO vo = toVO(item, product, merchant);
        // 加购响应即带出活动价与限购，前端不必再单独请求活动接口
        ProductActivityVO activity = activityResolver.resolve(List.of(product.getId())).get(product.getId());
        String activityError = activityQuantityError(activity, item.getQuantity());
        if (activityError != null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, activityError);
        }
        applyActivity(vo, activity);
        return vo;
    }

    @Override
    public List<CartItemVO> listMine(Long userId) {
        List<CartItem> items = list(new LambdaQueryWrapper<CartItem>()
                .eq(CartItem::getUserId, userId)
                .orderByDesc(CartItem::getCreateTime));
        if (items.isEmpty()) {
            return List.of();
        }
        // 批量查询商品与店铺，避免循环查库
        Set<Long> productIds = items.stream().map(CartItem::getProductId).collect(Collectors.toSet());
        Map<Long, Product> products = productMapper.selectBatchIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
        Set<Long> merchantIds = products.values().stream()
                .map(Product::getMerchantId)
                .collect(Collectors.toSet());
        Map<Long, Merchant> merchants = merchantIds.isEmpty() ? Map.of()
                : merchantMapper.selectBatchIds(merchantIds).stream()
                        .collect(Collectors.toMap(Merchant::getId, Function.identity()));
        List<CartItemVO> vos = items.stream()
                .map(item -> {
                    Product product = products.get(item.getProductId());
                    Merchant merchant = product == null ? null : merchants.get(product.getMerchantId());
                    return toVO(item, product, merchant);
                })
                .collect(Collectors.toList());
        // 批量回填活动价：购物车同样按活动价展示与结算
        fillActivityInfo(vos);
        return vos;
    }

    @Override
    public boolean updateQuantity(Long userId, CartUpdateDTO dto) {
        CartItem item = getOwnItem(userId, dto.getId());
        Product product = productMapper.selectById(item.getProductId());
        if (product == null || product.getStatus() == null || product.getStatus() != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品已失效，请删除后重新选购");
        }
        // 店铺暂停营业后购物车条目不可继续修改数量，需等待店铺恢复或删除条目
        requireSellableMerchant(product.getMerchantId());
        if (product.getStock() != null && dto.getQuantity() > product.getStock()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "购买数量超过库存，当前库存 " + product.getStock());
        }
        // 活动商品还需满足活动库存与每人限购，提前拦截避免结算时才失败
        String activityError = activityQuantityError(
                activityResolver.resolve(List.of(item.getProductId())).get(item.getProductId()),
                dto.getQuantity());
        if (activityError != null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, activityError);
        }
        item.setQuantity(dto.getQuantity());
        return updateById(item);
    }

    @Override
    public boolean removeItem(Long userId, Long itemId) {
        getOwnItem(userId, itemId);
        // 物理删除：移除后的条目不再占用 (user_id, product_id) 唯一索引，可直接重新加购
        return baseMapper.physicalDelete(itemId, userId) > 0;
    }

    /** 校验店铺当前可售，返回店铺实体供返回结果复用 */
    private Merchant requireSellableMerchant(Long merchantId) {
        Merchant merchant = merchantMapper.selectById(merchantId);
        if (merchant == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "店铺不存在");
        }
        if (merchant.isBanned()) {
            throw new BusinessException(ResultCode.FORBIDDEN, "该商家已被封禁，无法购买");
        }
        if (merchant.isWithdrawing()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺已停止营业，无法购买");
        }
        if (merchant.getStatus() == null || merchant.getStatus() != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺已打烊，暂不营业");
        }
        return merchant;
    }

    /** 定位同一用户同一商品的购物车条目 */
    private LambdaQueryWrapper<CartItem> itemQuery(Long userId, Long productId) {
        return new LambdaQueryWrapper<CartItem>()
                .eq(CartItem::getUserId, userId)
                .eq(CartItem::getProductId, productId);
    }

    /** 查询购物车条目并校验归属，防止越权操作他人购物车 */
    private CartItem getOwnItem(Long userId, Long itemId) {
        CartItem item = getById(itemId);
        if (item == null || !Objects.equals(item.getUserId(), userId)) {
            throw new BusinessException(ResultCode.NOT_FOUND, "购物车条目不存在");
        }
        return item;
    }

    /**
     * 回填条目当前生效的活动信息（活动价 / 活动库存 / 限购 / 秒杀标识）
     * <p>
     * 购物车按活动价展示与小计，结算时前端再按活动归集提交 activityId；
     * 活动服务不可用时降级为无活动，条目按商品售价展示
     */
    private void fillActivityInfo(List<CartItemVO> vos) {
        if (vos == null || vos.isEmpty()) {
            return;
        }
        Map<Long, ProductActivityVO> activities = activityResolver.resolve(
                vos.stream().map(CartItemVO::getProductId).collect(Collectors.toList()));
        if (activities.isEmpty()) {
            return;
        }
        for (CartItemVO vo : vos) {
            applyActivity(vo, activities.get(vo.getProductId()));
        }
    }

    /** 把活动信息写入购物车条目，activity 为空时保持无活动 */
    private void applyActivity(CartItemVO vo, ProductActivityVO activity) {
        if (activity == null) {
            return;
        }
        vo.setActivityId(activity.getActivityId());
        vo.setActivityType(activity.getActivityType());
        vo.setActivityPrice(activity.getActivityPrice());
        vo.setActivityStock(activity.getStock());
        vo.setLimitPerUser(activity.getLimitPerUser());
        vo.setSeckill(activity.getSeckill());
    }

    /**
     * 校验购买数量是否超出活动库存与每人限购
     *
     * @return 超限时返回给买家的提示，未超限返回 null
     */
    private String activityQuantityError(ProductActivityVO activity, int quantity) {
        if (activity == null) {
            return null;
        }
        Integer limit = null;
        String reason = null;
        if (activity.getStock() != null && (limit == null || activity.getStock() < limit)) {
            limit = activity.getStock();
            reason = "活动商品仅剩 " + limit + " 件";
        }
        Integer perUser = activity.getLimitPerUser();
        if (perUser != null && perUser > 0 && (limit == null || perUser < limit)) {
            limit = perUser;
            reason = "活动商品每人限购 " + limit + " 件";
        }
        return limit != null && quantity > limit ? reason : null;
    }

    /** DO 转 VO，附加商品与店铺信息（商品失效或店铺不可售时标记失效及原因） */
    private CartItemVO toVO(CartItem item, Product product, Merchant merchant) {
        CartItemVO vo = new CartItemVO();
        vo.setId(item.getId());
        vo.setProductId(item.getProductId());
        vo.setQuantity(item.getQuantity());
        if (product != null) {
            vo.setMerchantId(product.getMerchantId());
            vo.setCategory(product.getCategory());
            vo.setProductName(product.getName());
            vo.setProductImage(product.getImageUrl());
            vo.setPrice(product.getPrice());
            vo.setStock(product.getStock());
        }
        if (merchant != null) {
            vo.setShopName(merchant.getShopName());
            vo.setShopStatus(merchant.getStatus());
            vo.setShopWithdrawStatus(merchant.getWithdrawStatus());
            vo.setShopSelling(merchant.isSelling());
        }
        String invalidReason = resolveInvalidReason(product, merchant);
        vo.setValid(invalidReason == null);
        vo.setInvalidReason(invalidReason);
        return vo;
    }

    /** 计算购物车条目失效原因，null 表示可正常结算 */
    private String resolveInvalidReason(Product product, Merchant merchant) {
        if (product == null) {
            return "商品已失效（下架或售罄）";
        }
        if (product.getStatus() == null || product.getStatus() != 1) {
            return "商品已下架";
        }
        if (merchant == null) {
            return "店铺不存在";
        }
        if (merchant.isBanned()) {
            return "商家已被封禁";
        }
        if (merchant.isWithdrawing()) {
            return "店铺已停止营业";
        }
        if (merchant.getStatus() == null || merchant.getStatus() != 1) {
            return "店铺休息中";
        }
        return null;
    }
}
