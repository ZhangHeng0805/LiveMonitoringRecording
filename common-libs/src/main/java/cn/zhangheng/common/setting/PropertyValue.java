package cn.zhangheng.common.setting;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/03 星期二 01:09
 * @version: 1.0
 * @description: 配置属性注解
 */

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.regex.Pattern;

@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface PropertyValue {
    /**
     * 映射配置文件中的key
     *
     * @return
     */
    String value();
    /**
     * 正则表达式验证规则
     */
    String regex() default "";
    String regexMessage() default "";


    /**
     * 是否必须（配置不存在时抛出异常）
     */
    boolean required() default false;

    /**
     * 配置值是否允许为空，默认 true。
     * 设为 false 时，配置项存在但值为空白（如 {@code record.saveDir=}）会直接抛出异常，
     * 不会静默跳过而落回字段默认值，便于在保存配置阶段就发现空值问题。
     * 配置项整个不存在时仍按默认值处理，只有显式写了空值才校验。
     */
    boolean allowEmpty() default true;
}
