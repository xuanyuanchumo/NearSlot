package org.nearslot.arch.violation.frameworkmock;

import org.nearslot.shop.entity.Shop;

/**
 * BL-PROC-08.4 负向探针（合成违规类，绝不能挪出 test 目录、绝不能挪进生产包）。
 *
 * 包名 frameworkmock 由负向探针规则 "..frameworkmock.." 匹配（见
 * ArchitectureRulesTest#syntheticViolationMustBeCaught），故意避开
 * "..nearslot.framework.." 等正式规则，保证正式规则测试仍然全绿。
 *
 * 它 import 了 org.nearslot.shop.entity.Shop，构成一条 mock-framework -> shop
 * 的违规依赖。存在的唯一意义：证明架构规则真的会拦截违规代码——若规则失效
 * （包匹配写错、空跑），syntheticViolationMustBeCaught 会立刻红。
 */
public final class FakeFrameworkClass {

    private FakeFrameworkClass() {
    }

    /** 引用 shop 实体制造违规依赖（仅类型引用，无运行时行为）。 */
    public static String describe(Shop shop) {
        return String.valueOf(shop);
    }
}
