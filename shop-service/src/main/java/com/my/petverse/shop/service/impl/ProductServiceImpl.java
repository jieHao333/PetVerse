package com.my.petverse.shop.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.my.petverse.common.dto.shop.ProductPageQueryDTO;
import com.my.petverse.common.dto.shop.ProductSaveDTO;
import com.my.petverse.common.dto.shop.ProductUpdateDTO;
import com.my.petverse.common.entity.shop.Merchant;
import com.my.petverse.common.entity.shop.Product;
import com.my.petverse.common.enums.ActivityType;
import com.my.petverse.common.enums.ProductCategory;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.mq.MqEventPublisher;
import com.my.petverse.common.mq.MqTopics;
import com.my.petverse.common.mq.message.ProductIndexMessage;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.shop.ProductVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.shop.mapper.MerchantMapper;
import com.my.petverse.shop.mapper.ProductMapper;
import com.my.petverse.shop.search.ProductSearchService;
import com.my.petverse.shop.service.MerchantService;
import com.my.petverse.shop.service.ProductService;
import com.my.petverse.shop.support.ProductActivityResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 商品服务实现类
 */
@Service
@RequiredArgsConstructor
public class ProductServiceImpl extends ServiceImpl<ProductMapper, Product> implements ProductService {

    private final MerchantService merchantService;

    private final MerchantMapper merchantMapper;

    private final ProductSearchService productSearchService;

    private final MqEventPublisher mqEventPublisher;

    /** 商品活动信息解析器：列表展示活动价时批量查询 promotion-service */
    private final ProductActivityResolver activityResolver;

    @Override
    public ProductVO saveProduct(Long userId, ProductSaveDTO dto) {
        Merchant merchant = merchantService.getEditableMerchant(userId);
        if (ProductCategory.of(dto.getCategory()) == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品类型不合法");
        }
        Product product = new Product();
        BeanUtils.copyProperties(dto, product);
        product.setMerchantId(merchant.getId());
        // 新增商品默认下架，商家确认信息后手动上架
        product.setStatus(0);
        save(product);
        // 事务提交后发事件，由索引消费者异步双写检索索引，失败由 MQ 消费重试兼容，不影响商品保存
        mqEventPublisher.publishAfterCommit(MqTopics.PRODUCT_INDEX, MqTopics.TAG_PRODUCT_UPSERT,
                new ProductIndexMessage(product.getId(), merchant.getId()),
                "product-index:" + product.getId());
        return toVO(product, merchant);
    }

    @Override
    public ProductVO updateProduct(Long userId, ProductUpdateDTO dto) {
        Merchant merchant = merchantService.getEditableMerchant(userId);
        Product product = getOwnProduct(merchant, dto.getId());
        // 仅更新传入的非空字段
        if (StringUtils.hasText(dto.getName())) {
            product.setName(dto.getName());
        }
        if (dto.getCategory() != null) {
            if (ProductCategory.of(dto.getCategory()) == null) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "商品类型不合法");
            }
            product.setCategory(dto.getCategory());
        }
        if (dto.getPrice() != null) {
            product.setPrice(dto.getPrice());
        }
        if (dto.getStock() != null) {
            product.setStock(dto.getStock());
        }
        if (StringUtils.hasText(dto.getImageUrl())) {
            product.setImageUrl(dto.getImageUrl());
        }
        if (dto.getDescription() != null) {
            product.setDescription(dto.getDescription());
        }
        if (dto.getStatus() != null) {
            product.setStatus(dto.getStatus());
        }
        updateById(product);
        // 事务提交后发事件，由索引消费者异步刷新检索索引（回表读取最新数据）
        mqEventPublisher.publishAfterCommit(MqTopics.PRODUCT_INDEX, MqTopics.TAG_PRODUCT_UPSERT,
                new ProductIndexMessage(product.getId(), merchant.getId()),
                "product-index:" + product.getId());
        return toVO(product, merchant);
    }

    @Override
    public boolean deleteProduct(Long userId, Long productId) {
        Merchant merchant = merchantService.getEditableMerchant(userId);
        Product product = getOwnProduct(merchant, productId);
        boolean removed = removeById(product.getId());
        // 事务提交后发事件，由索引消费者异步删除检索索引（重复删除幂等）
        mqEventPublisher.publishAfterCommit(MqTopics.PRODUCT_INDEX, MqTopics.TAG_PRODUCT_REMOVE,
                new ProductIndexMessage(product.getId(), merchant.getId()),
                "product-index:" + product.getId());
        return removed;
    }

    @Override
    public PageResult<ProductVO> pageMine(Long userId, ProductPageQueryDTO dto) {
        Merchant merchant = merchantService.getManageMerchant(userId);
        String keyword = resolveKeyword(dto);
        if (StringUtils.hasText(keyword)) {
            // 商家管理列表只搜自己店铺的商品，不限制上下架状态
            PageResult<Long> idPage = searchIdsQuietly(dto, keyword, null, merchant.getId());
            if (idPage != null) {
                List<ProductVO> vos = loadInOrder(idPage.getRecords(),
                        product -> toVO(product, merchant));
                return PageResult.of(idPage.getTotal(), dto.getPageNum(), dto.getPageSize(), vos);
            }
        }
        Page<Product> page = page(new Page<>(dto.getPageNum(), dto.getPageSize()),
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getMerchantId, merchant.getId())
                        .eq(dto.getCategory() != null, Product::getCategory, dto.getCategory())
                        .and(StringUtils.hasText(keyword), w -> w.like(Product::getName, keyword)
                                .or().like(Product::getDescription, keyword))
                        .orderByDesc(Product::getCreateTime));
        List<ProductVO> vos = page.getRecords().stream()
                .map(product -> toVO(product, merchant))
                .collect(Collectors.toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), vos);
    }

    @Override
    public PageResult<ProductVO> pageOnSale(ProductPageQueryDTO dto) {
        String keyword = resolveKeyword(dto);
        if (StringUtils.hasText(keyword)) {
            // 买家商城只搜上架商品
            PageResult<Long> idPage = searchIdsQuietly(dto, keyword, 1, dto.getMerchantId());
            if (idPage != null) {
                List<Product> products = loadInOrder(idPage.getRecords());
                Map<Long, Merchant> shops = loadShops(products);
                // 兜底：若索引仍有余留的不可售店铺文档（如历史遗留索引），当前页降级走数据库查询
                boolean allSellable = products.stream().allMatch(product -> {
                    Merchant merchant = shops.get(product.getMerchantId());
                    return merchant != null && merchant.isSelling();
                });
                if (allSellable) {
                    List<ProductVO> vos = products.stream()
                            .map(product -> toVO(product, shops.get(product.getMerchantId())))
                            .collect(Collectors.toList());
                    fillActivityInfo(vos);
                    return PageResult.of(idPage.getTotal(), dto.getPageNum(), dto.getPageSize(), vos);
                }
            }
        }
        Page<Product> page = page(new Page<>(dto.getPageNum(), dto.getPageSize()),
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        // 只展示营业中且不在撤销冷静期店铺的商品
                        .inSql(Product::getMerchantId,
                                "SELECT id FROM merchant WHERE deleted = 0 AND status = 1 "
                                        + "AND (withdraw_status = 0 OR withdraw_status IS NULL)")
                        .eq(dto.getCategory() != null, Product::getCategory, dto.getCategory())
                        .eq(dto.getMerchantId() != null, Product::getMerchantId, dto.getMerchantId())
                        .and(StringUtils.hasText(keyword), w -> w.like(Product::getName, keyword)
                                .or().like(Product::getDescription, keyword))
                        .orderByDesc(Product::getCreateTime));
        Map<Long, Merchant> shops = loadShops(page.getRecords());
        List<ProductVO> vos = page.getRecords().stream()
                .map(product -> toVO(product, shops.get(product.getMerchantId())))
                .collect(Collectors.toList());
        fillActivityInfo(vos);
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), vos);
    }

    /**
     * 回填商品当前生效的活动信息（活动价 / 活动库存 / 秒杀标识）
     * <p>
     * 商城列表直接带出活动价，用户不必进入活动页即可看到优惠；
     * 活动服务不可用时由解析器降级为空，商品仍按原价正常展示
     */
    private void fillActivityInfo(List<ProductVO> vos) {
        if (vos == null || vos.isEmpty()) {
            return;
        }
        Map<Long, ProductActivityVO> activities = activityResolver.resolve(
                vos.stream().map(ProductVO::getId).collect(Collectors.toList()));
        if (activities.isEmpty()) {
            return;
        }
        for (ProductVO vo : vos) {
            ProductActivityVO activity = activities.get(vo.getId());
            if (activity == null) {
                continue;
            }
            vo.setActivityId(activity.getActivityId());
            vo.setActivityName(activity.getActivityName());
            vo.setActivityType(activity.getActivityType());
            vo.setActivityStock(activity.getStock());
            vo.setSeckill(activity.getSeckill());
            // 满减活动的优惠在结算时按阶梯计算，商品列表不展示折后单价（与单体版口径一致）
            if (ActivityType.of(activity.getActivityType()) != ActivityType.FULL_REDUCTION) {
                vo.setActivityPrice(activity.getActivityPrice());
            }
        }
    }

    /** keyword 为新的全文检索入口，name 保留兼容旧调用 */
    private String resolveKeyword(ProductPageQueryDTO dto) {
        return StringUtils.hasText(dto.getKeyword()) ? dto.getKeyword() : dto.getName();
    }

    /** ES 不可用或检索失败时返回 null，由调用方降级为数据库模糊查询 */
    private PageResult<Long> searchIdsQuietly(ProductPageQueryDTO dto, String keyword,
                                              Integer status, Long merchantId) {
        if (!productSearchService.isAvailable()) {
            return null;
        }
        return productSearchService.searchIds(dto, keyword, status, merchantId);
    }

    /** 按 ES 返回的顺序回表，保证相关度排序不被打乱 */
    private List<Product> loadInOrder(List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, Product> productMap = listByIds(ids).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
        return ids.stream()
                .map(productMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /** 按 ES 返回的顺序回表并转为 VO */
    private List<ProductVO> loadInOrder(List<Long> ids, Function<Product, ProductVO> converter) {
        return loadInOrder(ids).stream().map(converter).collect(Collectors.toList());
    }

    @Override
    public ProductVO getDetail(Long productId) {
        Product product = getById(productId);
        if (product == null || product.getStatus() == null || product.getStatus() != 1) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品不存在或已下架");
        }
        Merchant merchant = merchantMapper.selectById(product.getMerchantId());
        if (merchant == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品所属店铺不存在");
        }
        // 店铺打烊/封禁/撤销中仍返回详情，由前端展示对应状态并禁用购买入口
        return toVO(product, merchant);
    }

    /** 查询商品并校验归属，防止越权操作他人店铺的商品 */
    private Product getOwnProduct(Merchant merchant, Long productId) {
        Product product = getById(productId);
        if (product == null || !Objects.equals(product.getMerchantId(), merchant.getId())) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品不存在");
        }
        return product;
    }

    /** 批量查询商品所属店铺 */
    private Map<Long, Merchant> loadShops(List<Product> products) {
        Set<Long> merchantIds = products.stream()
                .map(Product::getMerchantId)
                .collect(Collectors.toSet());
        if (merchantIds.isEmpty()) {
            return Map.of();
        }
        return merchantMapper.selectBatchIds(merchantIds).stream()
                .collect(Collectors.toMap(Merchant::getId, Function.identity()));
    }

    /** DO 转 VO，附加店铺名称/状态与类型名称 */
    private ProductVO toVO(Product product, Merchant merchant) {
        ProductVO vo = new ProductVO();
        BeanUtils.copyProperties(product, vo);
        if (merchant != null) {
            vo.setShopName(merchant.getShopName());
            vo.setShopStatus(merchant.getStatus());
            vo.setShopWithdrawStatus(merchant.getWithdrawStatus());
            vo.setShopSelling(merchant.isSelling());
        }
        ProductCategory category = ProductCategory.of(product.getCategory());
        vo.setCategoryName(category == null ? null : category.getDesc());
        return vo;
    }
}
