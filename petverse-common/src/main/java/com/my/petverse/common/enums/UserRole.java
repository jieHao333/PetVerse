package com.my.petverse.common.enums;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 用户角色枚举
 * <p>
 * 一个用户可以同时拥有多个角色，数据库 user.role 字段以英文逗号分隔存储，
 * 例如 {@code "USER,MERCHANT"}、{@code "USER,ADMIN"}。
 * 单角色用户存单个值（如 {@code "USER"}），与旧数据完全兼容。
 * <p>
 * 角色之间不做继承推导，只做显式包含判断；
 * 例外是 USER：任何拥有角色的用户都视为普通用户（USER 是所有人的基础身份），
 * 这样旧数据里只有 {@code "MERCHANT"} 的用户也不会被判定为"不是用户"。
 */
@Getter
public enum UserRole {

    /** 普通用户 */
    USER("普通用户"),
    /** 商家 */
    MERCHANT("商家"),
    /** 管理员 */
    ADMIN("管理员");

    /** 多角色分隔符 */
    public static final String SEPARATOR = ",";

    /** 角色名称 */
    private final String desc;

    UserRole(String desc) {
        this.desc = desc;
    }

    /**
     * 根据单个角色编码获取枚举，未知编码默认返回普通用户。
     * <p>
     * 注意：本方法只接受单个角色名，多角色字符串请用 {@link #parse(String)}
     */
    public static UserRole of(String name) {
        for (UserRole role : values()) {
            if (role.name().equals(name)) {
                return role;
            }
        }
        return USER;
    }

    /**
     * 解析多角色字符串为角色集合
     *
     * @param roles 逗号分隔的角色串，如 "USER,ADMIN"
     * @return 角色集合（保持声明顺序，去重）；为空或无法识别时返回空集合
     */
    public static Set<UserRole> parse(String roles) {
        Set<UserRole> result = new LinkedHashSet<>();
        if (roles == null || roles.isBlank()) {
            return result;
        }
        for (String part : roles.split(SEPARATOR)) {
            String name = part.trim();
            if (name.isEmpty()) {
                continue;
            }
            for (UserRole role : values()) {
                if (role.name().equals(name)) {
                    result.add(role);
                    break;
                }
            }
        }
        return result;
    }

    /**
     * 判断角色串中是否包含指定角色
     *
     * @param roles  逗号分隔的角色串
     * @param target 目标角色
     * @return 是否包含。target 为 USER 时，只要拥有任意角色即返回 true（USER 是基础身份）
     */
    public static boolean hasRole(String roles, UserRole target) {
        if (target == USER) {
            // 基础身份：拥有任意角色都视为普通用户，兼容旧数据只有 MERCHANT/ADMIN 的情况
            return true;
        }
        return parse(roles).contains(target);
    }

    /**
     * 判断角色串中是否包含指定角色（按角色名，方便调用方不必显式引用枚举）
     *
     * @param roles      逗号分隔的角色串
     * @param targetName 目标角色名，如 "ADMIN"
     */
    public static boolean hasRole(String roles, String targetName) {
        return hasRole(roles, of(targetName));
    }

    /**
     * 追加角色（已存在则不重复添加）
     *
     * @param roles 现有角色串，可为空
     * @param add   待追加角色
     * @return 追加后的角色串，如 "USER,MERCHANT"
     */
    public static String add(String roles, UserRole add) {
        Set<UserRole> owned = parse(roles);
        owned.add(add);
        return join(owned);
    }

    /**
     * 移除角色
     *
     * @param roles  现有角色串
     * @param remove 待移除角色
     * @return 移除后的角色串；移除后为空时回落为 USER（用户至少是普通用户）
     */
    public static String remove(String roles, UserRole remove) {
        Set<UserRole> owned = parse(roles);
        owned.remove(remove);
        // 至少保留基础身份，避免出现"无任何角色"的用户
        if (owned.isEmpty()) {
            owned.add(USER);
        }
        return join(owned);
    }

    /** 角色集合拼接为逗号分隔串 */
    public static String join(Collection<UserRole> roles) {
        if (roles == null || roles.isEmpty()) {
            return USER.name();
        }
        List<String> names = new ArrayList<>(roles.size());
        for (UserRole role : roles) {
            names.add(role.name());
        }
        return String.join(SEPARATOR, names);
    }

    /** 解析角色串为角色名列表，供接口返回给前端 */
    public static List<String> names(String roles) {
        List<String> names = new ArrayList<>();
        for (UserRole role : parse(roles)) {
            names.add(role.name());
        }
        return names;
    }
}
