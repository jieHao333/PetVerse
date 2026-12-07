package com.my.petverse.common.dto.promotion;

import lombok.Data;

import java.io.Serializable;

/**
 * 商品简要信息（shop-service 内部接口返回，供 promotion-service 展示优惠券限定范围的商品名称）
 */
@Data
public class ProductSimpleInfoDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 商品 id */
    private Long id;

    /** 商品名称 */
    private String name;

    /** 商品主图（活动页展示用） */
    private String imageUrl;

    /** 商家 ID（商家报名活动时校验商品归属） */
    private Long merchantId;

    /** 售价(元)（校验活动价必须低于原价） */
    private java.math.BigDecimal price;

    /** 上架状态：0-下架 1-上架（只有上架商品可报名活动） */
    private Integer status;

    /** 商品分类：1-宠物用品 2-宠物食品 3-活体宠物 */
    private Integer category;
}
