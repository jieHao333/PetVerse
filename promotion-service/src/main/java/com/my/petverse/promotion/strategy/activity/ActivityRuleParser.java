package com.my.petverse.promotion.strategy.activity;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 活动规则解析器：解析 activity.rule_json 中的满减阶梯规则
 * <p>
 * 规则格式（金额单位为分）：
 * <pre>
 * {"tiers":[{"threshold":20000,"discount":3000},{"threshold":50000,"discount":8000}]}
 * </pre>
 * 表示「满 200 元减 30 元，满 500 元减 80 元」，取满足门槛的最高档
 */
@Slf4j
public final class ActivityRuleParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ActivityRuleParser() {
    }

    /** 满减阶梯 */
    @Data
    public static class Tier {
        /** 门槛金额（分） */
        private Integer threshold;
        /** 抵扣金额（分） */
        private Integer discount;
    }

    /** 规则体 */
    @Data
    public static class Rule {
        /** 满减阶梯列表 */
        private List<Tier> tiers;
    }

    /** 解析满减规则，解析失败返回 null */
    public static Rule parse(String ruleJson) {
        if (ruleJson == null || ruleJson.isBlank()) {
            return null;
        }
        try {
            Rule rule = MAPPER.readValue(ruleJson, new TypeReference<Rule>() {
            });
            if (rule == null || rule.getTiers() == null || rule.getTiers().isEmpty()) {
                return null;
            }
            // 过滤无效阶梯
            List<Tier> valid = new ArrayList<>(rule.getTiers().size());
            for (Tier tier : rule.getTiers()) {
                if (tier.getThreshold() != null && tier.getThreshold() > 0
                        && tier.getDiscount() != null && tier.getDiscount() > 0) {
                    valid.add(tier);
                }
            }
            if (valid.isEmpty()) {
                return null;
            }
            // 按门槛升序，便于取满足条件的最高档
            valid.sort(Comparator.comparingInt(Tier::getThreshold));
            rule.setTiers(valid);
            return rule;
        } catch (Exception e) {
            log.warn("解析满减规则失败，ruleJson={}", ruleJson, e);
            return null;
        }
    }

    /** 规则是否有效（至少一个有效阶梯） */
    public static boolean isValidFullReduction(String ruleJson) {
        return parse(ruleJson) != null;
    }

    /**
     * 计算满减优惠金额（分）：取满足门槛的最高档
     *
     * @param ruleJson    规则 JSON
     * @param totalAmount 订单总金额（分）
     * @return 优惠金额（分），不满足任何门槛返回 0
     */
    public static int calculateFullReduction(String ruleJson, int totalAmount) {
        Rule rule = parse(ruleJson);
        if (rule == null) {
            return 0;
        }
        int discount = 0;
        for (Tier tier : rule.getTiers()) {
            if (totalAmount >= tier.getThreshold()) {
                discount = tier.getDiscount();
            } else {
                break;
            }
        }
        // 优惠金额不能超过订单总金额
        return Math.min(discount, totalAmount);
    }

    /** 生成满减规则描述（展示用，如「满200元减30元，满500元减80元」） */
    public static String describeFullReduction(String ruleJson) {
        Rule rule = parse(ruleJson);
        if (rule == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Tier tier : rule.getTiers()) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("满").append(scaleToYuan(tier.getThreshold()))
                    .append("元减").append(scaleToYuan(tier.getDiscount())).append("元");
        }
        return sb.toString();
    }

    /** 分转元（整数分转两位小数字符串） */
    private static String scaleToYuan(int cent) {
        long integer = cent / 100;
        long fraction = Math.abs(cent) % 100;
        return String.format("%d.%02d", integer, fraction);
    }
}
